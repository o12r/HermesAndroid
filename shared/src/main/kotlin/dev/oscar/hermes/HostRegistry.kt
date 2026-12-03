package dev.oscar.hermes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * The hosts the app talks to. Observable (Compose state) and persisted through [Store] on every change.
 * Transient per-host state (the address that answered, the relay's /health name) lives in [Store] / here, never on disk for the health name.
 */
class HostRegistry(private val store: Store) {
    private val list = mutableStateListOf<Host>()
    private var selected by mutableStateOf<String?>(null)
    private val healthNames = HashMap<String, String>()

    init {
        list.addAll(Host.listFromJson(store.hostsJson).orEmpty())
        selected = store.activeHostId
    }

    fun hosts(): List<Host> = synchronized(this) { list.toList() }
    fun host(id: String): Host? = synchronized(this) { list.firstOrNull { it.id == id } }

    private val removedListeners = ArrayList<(String) -> Unit>()
    /** Called after a host is removed; the owner drops that host's chats, tabs and cached lists. */
    fun onHostRemoved(f: (String) -> Unit) { synchronized(this) { removedListeners.add(f) } }

    /** Selected host for the per-host screens (PC, admin, skills, files, stats, virtual display); unknown or unset = first host. */
    val activeHostId: String?
        get() = synchronized(this) { (list.firstOrNull { it.id == selected } ?: list.firstOrNull())?.id }
    fun activeHost(): Host? = activeHostId?.let { host(it) }
    fun selectHost(id: String) {
        if (host(id) == null) return
        selected = id
        store.activeHostId = id
    }

    fun addHost(name: String, key: String, addresses: List<Address> = emptyList(), pcHostId: String = ""): Host {
        synchronized(this) {
            val h = Host(newHostId(), name.trim(), key.trim(), normalizeAddresses(addresses), pcHostId.trim())
            commit(list.toList() + h)
            if (selected == null) selectHost(h.id)
            return h
        }
    }

    /** Removes the host and its per-host caches and pins. */
    fun removeHost(id: String) {
        val listeners = synchronized(this) {
            if (host(id) == null) return
            commit(list.filter { it.id != id })
            synchronized(healthNames) { healthNames.remove(id) }
            // The selection moves to the first remaining host (or nothing when none is left).
            if (selected == id) { selected = list.firstOrNull()?.id; selected?.let { store.activeHostId = it } }
            store.forgetHost(id)
            removedListeners.toList()
        }
        listeners.forEach { it(id) }
    }

    fun renameHost(id: String, name: String) = edit(id) { it.copy(name = name.trim()) }

    /** A new key (a device token from a pair, or a typed key) also clears a revoked mark: the host can talk again. */
    fun setHostKey(id: String, key: String) = edit(id) { it.copy(apiKey = key.trim(), revoked = false) }

    fun setPcHostId(id: String, pcHostId: String) = edit(id) { it.copy(pcHostId = pcHostId.trim()) }

    fun setRevoked(id: String, revoked: Boolean) = edit(id) { it.copy(revoked = revoked) }

    /** Adds an address at the end of the host's list. False if it is blank, already there, or the host is unknown. */
    fun addAddress(hostId: String, url: String, note: String? = null): Boolean {
        synchronized(this) {     // read-check-commit under one lock: concurrent edits cannot drop each other
            val u = normalizeUrl(url)
            val h = host(hostId) ?: return false
            if (u.isEmpty() || h.addresses.any { it.url == u }) return false
            edit(hostId) { it.copy(addresses = normalizeAddresses(it.addresses + Address(u, note))) }
            return true
        }
    }

    fun removeAddress(hostId: String, url: String) {
        val u = normalizeUrl(url)
        edit(hostId) { h -> h.copy(addresses = h.addresses.filter { it.url != u }) }
        if (activeAddress(hostId) == u) setActiveAddress(hostId, null)
    }

    /** Reorders the host's addresses to [order] (urls); addresses missing from [order] keep their relative order at the end. */
    fun moveAddress(hostId: String, order: List<String>) = edit(hostId) { h ->
        val wanted = order.map { normalizeUrl(it) }
        val byUrl = h.addresses.associateBy { it.url }
        h.copy(addresses = wanted.mapNotNull { byUrl[it] } + h.addresses.filter { it.url !in wanted })
    }

    fun setAddressNote(hostId: String, url: String, note: String?) {
        val u = normalizeUrl(url)
        edit(hostId) { h -> h.copy(addresses = h.addresses.map { if (it.url == u) it.copy(note = note?.trim()?.takeIf { n -> n.isNotEmpty() }) else it }) }
    }

    /** The host that owns this address, or null. */
    fun hostOfAddress(url: String): Host? {
        val u = normalizeUrl(url)
        return synchronized(this) { list.firstOrNull { h -> h.addresses.any { it.url == u } } }
    }

    /** The address of [hostId] that answered last (transient; null = none yet). */
    fun activeAddress(hostId: String): String? = store.activeAddress(hostId)

    /** Records the address that answered for [hostId]; null clears it. Called by the connection layer. */
    fun setActiveAddress(hostId: String, url: String?) = store.setActiveAddress(hostId, url?.let { normalizeUrl(it) }?.takeIf { it.isNotEmpty() })

    /** Base URL to talk to [hostId]: its active address, else its first address, else "". */
    fun relayBase(hostId: String): String =
        activeAddress(hostId) ?: (host(hostId)?.addresses?.firstOrNull()?.url ?: "")

    /** Name from the relay's /health, used when the host has no name of its own (transient). */
    fun setHealthName(hostId: String, name: String?) {
        val n = name?.trim()?.takeIf { it.isNotEmpty() }
        synchronized(healthNames) { if (n == null) healthNames.remove(hostId) else healthNames[hostId] = n }
    }

    fun displayName(host: Host): String = host.displayName(synchronized(healthNames) { healthNames[host.id] })

    private fun edit(id: String, f: (Host) -> Host) {
        synchronized(this) {     // the whole read-compute-commit is one step
            val cur = host(id) ?: return
            commit(list.map { if (it.id == cur.id) f(it) else it })
        }
    }

    private fun commit(newList: List<Host>) = synchronized(this) {
        list.clear()
        list.addAll(newList)
        store.hostsJson = Host.listToJson(newList)
    }
}
