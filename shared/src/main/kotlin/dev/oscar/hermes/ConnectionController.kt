package dev.oscar.hermes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** Where a confirmed scan candidate goes. */
sealed class CandidateTarget {
    /** A new host. [key] null or blank = the key of the host whose scan found the relay. */
    data class NewHost(val name: String, val key: String? = null) : CandidateTarget()
    /** Another address of an existing host (its key is kept). */
    data class ExistingHost(val hostId: String) : CandidateTarget()
}

/**
 * Facade over the hosts. [registry] owns the hosts; [connections] holds one [HostConnection] per host, and they all run
 * in parallel. Members without a host id act on the active host ([active]), so single-host callers keep working.
 */
class ConnectionController(val hub: ChatController) {
    val store get() = hub.store
    val scope get() = hub.scope
    val platform get() = hub.platform
    val main get() = hub.main
    fun s(key: String, vararg a: Any): String = hub.s(key, *a)

    /** The hosts: the single source of truth for addresses and keys. */
    val registry = HostRegistry(store)
    /** One live connection per host, keyed by host id (observable). */
    val connections = mutableStateMapOf<String, HostConnection>()
    /** Stands in while no host exists; never registered. */
    private val none = HostConnection(this, "")
    /** The last LAN sweep of any host (see [claimLanScan]). */
    private val lanScanLock = Any()
    private var lastLanScan = 0L
    /** Hosts that asked for the keep-alive service while they retry in the background (see [keepAliveStart]). */
    private val keepAliveHosts = HashSet<String>()

    /** Makes [connections] match the registry; a removed host's connection is stopped. */
    fun syncHosts() {
        val ids = registry.hosts().map { it.id }.toSet()
        connections.keys.filter { it !in ids }.forEach { connections.remove(it)?.stop() }
        ids.forEach { id -> if (id !in connections.keys) connections[id] = HostConnection(this, id).also { it.start() } }
    }

    /** The connection of [hostId], or null when the host is unknown. */
    fun connection(hostId: String): HostConnection? = connections[hostId]

    /**
     * The host a chat belongs to. A chat with no host id (older chats) is stamped once, with the active host as it is
     * first resolved (at start-up for the open chats), so it never moves when the selected host changes later.
     */
    fun hostOfChat(c: Chat): String {
        if (c.hostId.isEmpty()) registry.activeHostId?.let { c.hostId = it }
        return c.hostId
    }
    /** The profile to use with host [hid]: the one the chat last opened on that host, else the host's first profile. */
    fun ownProfileOf(hid: String): String =
        hub.lastOpened()?.takeIf { it.first == hid }?.second ?: hub.profilesOf(hid).firstOrNull() ?: "default"
    /** The open chats of [hostId]. */
    fun chatsOf(hostId: String): List<Chat> = hub.chats.filter { hostOfChat(it) == hostId }

    /** True when a LAN sweep may start now (one per minute across all hosts); a true result starts that minute. */
    fun claimLanScan(): Boolean = synchronized(lanScanLock) {
        if (System.currentTimeMillis() - lastLanScan < 60_000) return@synchronized false
        lastLanScan = System.currentTimeMillis()
        true
    }
    fun resetLanScan() = synchronized(lanScanLock) { lastLanScan = 0L }

    /** Keeps the app alive while [hostId] retries in the background. */
    fun keepAliveStart(hostId: String) { synchronized(keepAliveHosts) { keepAliveHosts.add(hostId) }; platform.keepAliveStart() }
    /** [hostId] no longer needs it; the service stops once no host does. */
    fun keepAliveStop(hostId: String) {
        val idle = synchronized(keepAliveHosts) { keepAliveHosts.remove(hostId); keepAliveHosts.isEmpty() }
        if (idle) platform.keepAliveStop()
    }

    /** Connection of the selected host (the first host when none is selected). */
    val active: HostConnection get() = registry.activeHostId?.let { connections[it] } ?: none

    /** Starts every host's address race in parallel. */
    fun startAll() { connections.values.toList().forEach { it.start() } }
    /** Stops every host: cancels reconnects and closes its gateways. */
    fun stopAll() { connections.values.toList().forEach { it.stop() } }

    // ---------- profiles (active host) ----------
    var sessions: List<Session>
        get() = active.sessions
        set(v) { active.sessions = v }
    /** Profiles found on the PC (name to description); cached so the menu works offline. */
    var profiles: List<Pair<String, String>>
        get() = active.profiles
        set(v) { active.profiles = v }
    fun profileNames() = profiles.map { it.first }
    /** Fixed profile order: the user's saved order, then alphabetical; never by recent use. */
    var profileOrder: List<String>
        get() = active.profileOrder
        set(v) { active.profileOrder = v }
    val orderedProfiles: List<Pair<String, String>> get() = active.orderedProfiles
    fun saveProfileOrder(names: List<String>) = active.saveProfileOrder(names)
    /** Scan the active host's Hermes profiles (profiles.list over the relay). */
    fun scanProfiles() = active.scanProfiles()

    // desktop-protocol state: the active host's gateways, one per profile
    val gws: MutableMap<String, GatewayWs> get() = active.gws
    val gwLock get() = active.gwLock
    val gw get() = gws[hub.lastProfile()]

    /** Banner Cancel: stop waiting on the current request, drop reconnect attempts on every host, and clear the banner. */
    fun cancelRequest() {
        connections.values.forEach { it.cancelReconnects() }
        if (hub.cur.streaming) hub.msg.stop()
        hub.error = null; hub.offline = false; hub.status = null
    }

    fun fail(e: Throwable) {
        hub.offline = (e as? ApiException)?.unreachable == true
        val m = e.message ?: e.toString()
        if (registry.hosts().all { it.addresses.isEmpty() }) { hub.error = s(Str.srv_none); return }   // no address to blame: say what to do
        // The gateway answers storage_unavailable when a session's stored creation receipt is missing (e.g. after an orphan reap).
        hub.error = if (m.contains("storage_unavailable")) s(Str.err_session_corrupt) + " (storage_unavailable)" else m
    }

    /** The phone's own Wi-Fi IPv4 address, or null when it isn't on Wi-Fi. */
    fun wifiIp(): String? = localNet()?.first
    fun localNet(): Pair<String, String?>? = platform.localNet()
    fun sameSubnet(a: String?, b: String?) = a != null && b != null && a.substringBeforeLast('.') == b.substringBeforeLast('.')

    /** Races the active host's addresses and keeps the fastest that answers (see [HostConnection.pickAddress]). Nothing discovered is used. */
    suspend fun pickRelay(): Boolean = active.pickAddress()

    /** Connected through [via]: ask the PC for its LAN addresses; the one on our Wi-Fi subnet is offered as a candidate, never added. */
    suspend fun learnLan(via: String, key: String, me: String) = active.learnLan(via, key, me)

    /** The relay's /health object when [url] is a Hermes phone relay, else null. */
    suspend fun probeRelay(url: String, key: String, ms: Long): JSONObject? =
        runCatching { withTimeout(ms) { ApiClient(url, hub.lastProfile(), key).healthInfo() } }.getOrNull()?.takeIf { it.optString("relay") == "hermes-phone-relay" }

    // ---------- scan candidates (never added without confirmation) ----------
    /** A relay found by scanning: its address, the PC's name (empty when the relay is too old to send one) and the id of the host whose key found it. */
    data class Candidate(val url: String, val host: String, val foundBy: String? = null)
    /** Relays found by scanning, listed in Settings. Nothing here is saved until the user confirms it. */
    var candidates by mutableStateOf<List<Candidate>>(emptyList())
    var scanning by mutableStateOf(false)

    /** Offers a scanned relay. Addresses a host already has, and duplicates, are ignored. */
    fun offer(url: String, host: String, foundBy: String? = null) {
        val u = normalizeUrl(url)
        if (registry.hostOfAddress(u) != null || candidates.any { it.url == u }) return
        candidates = candidates + Candidate(u, host.trim(), foundBy)
    }
    fun dismissCandidate(url: String) { candidates = candidates.filterNot { it.url == url } }

    /** Scans the subnet with the active host's key, at most once a minute. Lists candidates only. */
    suspend fun scanLan(key: String, me: String?) = active.scanLan(key, me)

    /** Settings "Scan network": look again now, ignoring the one-minute limit. Lists candidates only. */
    fun scanNow() = scope.launch {
        if (active.apiKey().isBlank()) { hub.status = s(Str.err_set_key); return@launch }
        scanning = true
        try { active.scanNowLan() } finally { scanning = false }
    }

    fun normUrl(u: String) = normalizeUrl(u)

    /** Saves a name for an address (blank removes it). The address must belong to a host. */
    fun setServerNote(url: String, note: String) {
        val h = registry.hostOfAddress(url) ?: return
        registry.setAddressNote(h.id, url, note.takeIf { it.isNotBlank() })
    }

    /**
     * The user confirmed a candidate: it becomes a new host or another address of [target]. [alsoActive] puts it first
     * in that host's list, selects the host and reconnects through it. Returns the host id, or null when the target is gone.
     */
    fun confirmCandidate(candidate: Candidate, target: CandidateTarget, alsoActive: Boolean, note: String? = null): String? {
        val u = normalizeUrl(candidate.url)
        candidates = candidates.filterNot { it.url == u || it.url == candidate.url }
        val known = registry.hostOfAddress(u)
        val hid: String = if (known != null) {
            known.id
        } else if (target is CandidateTarget.NewHost) {
            val inherited = candidate.foundBy?.let { registry.host(it)?.apiKey }.orEmpty()
            val key = target.key?.takeIf { it.isNotBlank() } ?: inherited
            registry.addHost(target.name, key, listOf(Address(u))).id
        } else {
            val t = (target as CandidateTarget.ExistingHost).hostId
            if (registry.host(t) == null) return null
            registry.addAddress(t, u)
            t
        }
        note?.takeIf { it.isNotBlank() }?.let { registry.setAddressNote(hid, u, it) }
        if (alsoActive) {
            val others = registry.host(hid)?.addresses?.map { it.url }?.filter { it != u }.orEmpty()
            registry.moveAddress(hid, listOf(u) + others)
            registry.selectHost(hid)
        }
        syncHosts()
        if (alsoActive) { connections[hid]?.closeGateways(); reconnect() }
        return hid
    }

    /** Single-host form: adds the candidate to the active host (or, with no host yet, as a new host named [name]). */
    fun confirmCandidate(url: String, name: String, makeActive: Boolean) {
        val u = normalizeUrl(url)
        val c = candidates.firstOrNull { it.url == u } ?: Candidate(u, "")
        val target = registry.activeHostId?.let { CandidateTarget.ExistingHost(it) } ?: CandidateTarget.NewHost(name)
        confirmCandidate(c, target, makeActive, name)
    }

    // ---------- pairing ----------
    /** A hermes://pair link waiting for the user. [target] is the host whose key it would replace. */
    data class PairRequest(val url: String, val lan: String, val key: String, val target: String? = null)
    var pendingPair by mutableStateOf<PairRequest?>(null)
    /** One-off UI notice as a string key (e.g. host_pair_auto_merged); the UI shows it and clears it. */
    var notice by mutableStateOf<String?>(null)

    /**
     * A pair link whose key is a known host's joins that host as addresses; with no host yet it creates one. Any other
     * key is asked first (new host / replace the key of the target host / cancel). True = applied now.
     */
    fun requestPair(url: String, lan: String, key: String): Boolean {
        val u = normUrl(url); val l = normUrl(lan)
        val urls = listOf(u, l).filter { it.isNotBlank() }
        val k = key.trim()
        val same = registry.hosts().firstOrNull { it.apiKey.isNotBlank() && it.apiKey == k }
        if (same != null) { attachAddresses(same.id, urls); relinked(same.id); notice = "host_pair_auto_merged"; return true }
        if (registry.hosts().isEmpty()) { relinked(registry.addHost("", k, urls.map { Address(it) }).id); return true }
        val target = registry.hostOfAddress(u)?.id ?: registry.hostOfAddress(l)?.id ?: registry.activeHostId
        pendingPair = PairRequest(u, l, k, target)
        return false
    }

    /** The pair dialog's choice: [replace] gives the target host this key (its addresses join it); otherwise the pair becomes a new host. */
    fun resolvePair(replace: Boolean) {
        val p = pendingPair ?: return
        pendingPair = null
        val urls = listOf(p.url, p.lan).filter { it.isNotBlank() }
        val target = p.target
        if (replace && target != null && registry.host(target) != null) {
            if (p.key.isNotBlank()) registry.setHostKey(target, p.key)     // a blank key never overwrites a host's key
            attachAddresses(target, urls)
            relinked(target)
        } else {
            relinked(registry.addHost("", p.key, urls.map { Address(it) }).id)
        }
    }

    /** The pair dialog's Cancel. */
    fun cancelPair() { pendingPair = null }

    /** Adds [urls] to [hostId] and puts them first, in order; each url is taken away from any other host first. */
    private fun attachAddresses(hostId: String, urls: List<String>) {
        for (h in registry.hosts()) if (h.id != hostId) urls.forEach { u -> if (h.addresses.any { it.url == u }) registry.removeAddress(h.id, u) }
        urls.forEach { registry.addAddress(hostId, it) }
        val rest = registry.host(hostId)?.addresses?.map { it.url }?.filter { it !in urls }.orEmpty()
        registry.moveAddress(hostId, urls + rest)
        refreshActiveAddresses()
    }

    /** After the hosts changed: sync the connections, close the host's gateways so they reconnect via its new order, reconnect. */
    private fun relinked(hostId: String) {
        syncHosts()
        connections[hostId]?.closeGateways()
        reconnect()
    }

    // ---------- host management (connection page) ----------
    fun setHostName(hostId: String, name: String) = registry.renameHost(hostId, name)

    /** Reorders the host's addresses (the first is preferred; the others are fallbacks). */
    fun moveAddress(hostId: String, order: List<String>) = registry.moveAddress(hostId, order)

    fun removeAddress(hostId: String, url: String) {
        registry.removeAddress(hostId, url)
        refreshActiveAddresses()
        connections[hostId]?.closeGateways()
    }

    /** Copies every host's active address from the registry into its connection (the UI reads that state). */
    private fun refreshActiveAddresses() { for (h in connections.values.toList()) h.activeAddress = registry.activeAddress(h.hostId) }

    /**
     * Moves every address of [fromId] to [toId] (after its own, with their notes), keeps [toId]'s key, then removes [fromId]
     * with its caches and pins. Nothing is asked.
     */
    fun mergeHosts(fromId: String, toId: String) {
        if (fromId == toId) return
        val from = registry.host(fromId) ?: return
        val to = registry.host(toId) ?: return
        val toOrder = to.addresses.map { it.url }
        from.addresses.forEach { a -> registry.addAddress(toId, a.url, a.note) }
        registry.moveAddress(toId, toOrder + from.addresses.map { it.url })
        if (registry.activeHostId == fromId) registry.selectHost(toId)
        registry.removeHost(fromId)
        syncHosts(); refreshActiveAddresses()
        connections[toId]?.closeGateways()
    }

    /**
     * Takes [url] out of [hostId] into a new host [newName] with [newKey] (blank = the same key). Returns the new host id,
     * or null when [url] is not one of the host's addresses or it is the host's only address.
     */
    fun splitAddress(hostId: String, url: String, newName: String, newKey: String?): String? {
        val src = registry.host(hostId) ?: return null
        val u = normUrl(url)
        val a = src.addresses.firstOrNull { it.url == u } ?: return null
        if (src.addresses.size <= 1) return null
        val key = newKey?.takeIf { it.isNotBlank() } ?: src.apiKey
        registry.removeAddress(hostId, u)
        val h = registry.addHost(newName, key, listOf(a))
        syncHosts(); refreshActiveAddresses()
        connections[hostId]?.closeGateways()
        return h.id
    }

    // ---------- reconnect ----------
    /** Keep the relay connection up (also in the background): per host, reconnect with backoff, then re-sync every open chat. */
    val reconnectJobs get() = active.reconnectJobs
    /** Profiles of the active host whose background reconnect gave up after 3 tries (see [HostConnection.gaveUp]). */
    val gaveUp get() = active.gaveUp
    fun onForeground() {
        hub.msg.kickProcPoll()
        for (h in connections.values.toList()) {
            if (h.gaveUp.isEmpty()) continue
            keepAliveStart(h.hostId)
            h.gaveUp.toList().forEach { h.gaveUp.remove(it); h.scheduleReconnect(it) }
        }
    }
    fun scheduleReconnect(prof: String) = active.scheduleReconnect(prof)

    /** After a (re)connect: re-attach every open chat of [prof] on the active host. */
    suspend fun resync(prof: String) = active.resync(prof)

    // ---------- gateway connection ----------
    suspend fun gateway(): GatewayWs = gatewayFor(hub.lastProfile())

    /** The active host's gateway for [prof]. */
    suspend fun gatewayFor(prof: String): GatewayWs = active.gatewayFor(prof)

    /** The gateway of host [hostId] for [prof]. */
    suspend fun gatewayFor(hostId: String, prof: String): GatewayWs =
        (connections[hostId] ?: throw ApiException(s(Str.srv_none))).gatewayFor(prof)

    /** Attach a chat to its live session (creates one for a new chat). Returns whether a turn is running. */
    suspend fun attach(g: GatewayWs, c: Chat): Boolean {
        // A project's remembered cwd may no longer exist on the PC; the gateway then refuses with invalid_params.
        // Fall back to the profile's default workspace instead of failing the new chat.
        fun createParams(withCwd: Boolean) = JSONObject().put("source", "gui").apply {
                    if (withCwd) c.newCwd?.let { put("cwd", it).put("cwd_explicit", true) }
                    // The pick made before the first message is the new session's own model (per-session override,
                    // like the desktop composer). prompt.submit's model_override only lasts one turn.
                    c.model.substringAfter('|', "").ifBlank { null }?.let { m -> put("model", m)
                        c.model.substringBefore('|', "").ifBlank { null }?.let { put("provider", it) } }
                    c.effort.ifBlank { null }?.let { put("reasoning", it) } }
        val snap = c.id?.let { g.call("session.resume", JSONObject().put("session_id", it).put("omit_messages", true)) }
            ?: (if (c.newCwd == null) g.call("session.create", createParams(false))
                else try { g.call("session.create", createParams(true)) }
                catch (e: ApiException) { if (e.unreachable) throw e; platform.log("HermesRpc", "session.create with cwd failed (${e.message}); retrying without cwd"); g.call("session.create", createParams(false)) }).also { r ->
                c.newCwd = null; c.createdHere = true
                c.id = r.optString("stored_session_id").ifBlank { r.getString("session_id") }
                c.id?.let { store.setSessionModel(it, c.model); store.setSessionEffort(it, c.effort) }
            }
        c.generation = snap.optInt("execution_generation", c.generation)
        c.revision = snap.optInt("revision", c.revision)
        snap.optJSONObject("usage")?.let { applyUsage(c, it) }
        snap.optJSONObject("info")?.let { adoptServerModel(c, it) }
        val live = snap.getString("session_id").also { c.liveId = it }
        snap.optJSONArray("prompts")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { pr ->
            scope.launch(main) { hub.engine.onEvent(hostOfChat(c), c.profile, pr.optString("kind") + ".request", live, pr) } } }
        val running = snap.optBoolean("running")
        // The gateway snapshot is authoritative: it clears a stale streaming flag (a turn that finished elsewhere) and sets it
        // for a turn running on the PC. A turn this client submitted itself stays streaming until its reply completes.
        val busy = running || c.ownTurnLive()
        val was = c.streaming
        withContext(main) { c.streaming = busy }
        platform.log("chatSync", "attach hostId=${hostOfChat(c)} session=${c.id} live=${c.liveId} running=$running own=${c.ownTurnLive()} streaming $was -> $busy")
        return running
    }

    /**
     * The PC session is the source of truth for its model: show what it runs (desktop picks included) so the phone
     * never switches it back by accident. A new chat keeps the phone's pick (it is sent with the first prompt).
     */
    fun adoptServerModel(c: Chat, info: JSONObject) {
        val m = info.optString("model").trim()
        if (m.isEmpty()) return
        val key = info.optString("provider").trim() + "|" + m
        val eff = info.optString("reasoning_effort").trim()
        c.serverModel = key; c.serverEffort = eff
        if (c.createdHere && c.model.isNotBlank()) return          // new chat: the phone's choice goes out with the first prompt
        c.model = key; c.effort = eff
        c.id?.let { store.setSessionModel(it, key); store.setSessionEffort(it, eff) }
    }

    /** Context bar + reply token baseline from a PC usage object. Returns (input, output) totals. */
    fun applyUsage(c: Chat, u: JSONObject): Pair<Long, Long>? = hub.engine.applyUsage(c, u)

    /** Live id for [c] on its profile's connection. */
    suspend fun ensureLive(g: GatewayWs, c: Chat = hub.cur): String { c.liveId?.let { return it }; attach(g, c); return c.liveId!! }

    // ---------- sessions ----------
    /** App resumed / network back: make sure every host answers and every profile with open chats is in sync. */
    fun reconnect() {
        if (registry.hosts().none { it.apiKey.isNotBlank() }) return
        for (h in connections.values.toList()) h.track(scope.launch { reconnectHost(h) })
    }

    /**
     * One host's refresh: race its addresses, reload its sessions, re-attach its open chats. Each host runs in its own
     * coroutine. A failure is shown only for the active host; any other host just keeps its status.
     */
    private suspend fun reconnectHost(h: HostConnection) {
        val isActive = h.hostId == registry.activeHostId
        if (!isActive && h.apiKey().isBlank()) return
        try {
            val ok = h.pickAddress()
            if (isActive) {
                withTimeout(5000) { hub.api().health() }     // throws when the active host cannot be reached
                hub.offline = false; hub.error = null
                refreshSessions(); if (hub.proj.modelOptions == null) hub.proj.loadMeta()
            } else {
                if (!ok) return
                hub.refreshHost(h.hostId).join()
            }
            val profs = chatsOf(h.hostId).map { it.profile } + (if (isActive) listOf(ownProfileOf(h.hostId)) else emptyList())
            for (prof in profs.distinct()) runCatching { h.resync(prof) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isActive) fail(e) else platform.log("conn", "${h.hostId}: reconnect failed: $e")
        }
    }

    /** Stored session ids that are open in some client (phone, desktop, CLI) per profile, from the gateway's session.active_list. */
    var liveKeys: Map<String, Set<String>>
        get() = active.liveKeys
        set(v) { active.liveKeys = v }

    /** Tell the PC relay which chats this phone has open as tabs (re-sent on every change and every minute), so other devices can mark them active. */
    val tabReporter = scope.launch {
        delay(1500)
        launch { while (true) { delay(60_000); reportTabs() } }
        androidx.compose.runtime.snapshotFlow { hub.tabs.map { it.profile to it.id } }.collect { reportTabs() }
    }
    suspend fun reportTabs() = withContext(Dispatchers.IO) {
        val tabs = hub.tabs.toList().filter { it.id != null }
        // All hosts post at once: a slow or dead relay must not hold back the others.
        coroutineScope {
            connections.values.toList().map { h -> async {      // each host's tabs go to that host's own relay
                val arr = JSONArray()
                tabs.filter { hostOfChat(it) == h.hostId }.forEach { c -> arr.put(JSONObject().put("profile", c.profile).put("id", c.id)) }
                runCatching { hub.relayFor(h.hostId).json("POST", "/tabs", JSONObject().put("device", hub.deviceId).put("tabs", arr).toString()) }
            } }.awaitAll()
        }
        Unit
    }

    /** Live ids: the gateways of every host plus the tabs of other devices (relay) and this phone's own tabs. */
    fun loadLive() = scope.launch {
        val tabs = hub.tabs.toList().filter { it.id != null }
        coroutineScope {
            connections.values.toList().map { h -> async {
                // Remote tabs come from this host's own relay; each host's live ids are keyed by its own profiles.
                val remote: Map<String, Set<String>> = withContext(Dispatchers.IO) {
                    runCatching {
                        val a = JSONArray(hub.relayFor(h.hostId).json("GET", "/tabs", null) ?: "[]")
                        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { it.optString("device") != hub.deviceId }
                            .groupBy({ it.optString("profile") }, { it.optString("id") }).mapValues { it.value.toSet() }
                    }.getOrDefault(emptyMap())
                }
                val mine = tabs.filter { hostOfChat(it) == h.hostId }.groupBy({ it.profile }, { it.id!! }).mapValues { it.value.toSet() }
                val extra = (remote.keys + mine.keys).associateWith { p -> remote[p].orEmpty() + mine[p].orEmpty() }
                val profs = (hub.proj.expandedProfiles.filter { it.startsWith(h.hostId + "|") }.map { it.removePrefix(h.hostId + "|") } +
                    listOfNotNull(hub.lastOpened()?.takeIf { it.first == h.hostId }?.second) + chatsOf(h.hostId).map { it.profile }).distinct()
                h.loadLive(profs, extra)
            } }.awaitAll()
        }
    }

    /** Reloads the active host's list. One reload runs at a time: a call during a run gets one queued reload after it (calls coalesce, none is lost). */
    fun refreshSessions(): Job {
        sessionsNext?.takeIf { it.isActive }?.let { return it }
        val running = sessionsRun?.takeIf { it.isActive } ?: return startSessionsLoad().also { sessionsRun = it }
        return scope.launch { running.join(); startSessionsLoad().also { sessionsRun = it }.join() }.also { sessionsNext = it }
    }
    private var sessionsRun: Job? = null
    private var sessionsNext: Job? = null
    private fun startSessionsLoad(): Job = scope.launch {
        hub.loading = true
        val hid = hub.activeHostId()
        val prof = ownProfileOf(hid)     // (hid, prof) is one host's own pair: its cache key and its gateway
        try {
            hub.proj.primeCtx(hid, prof)
            loadLive()
            hub.proj.expandedProfiles.filter { it != hid + "|" + prof }
                .forEach { k -> hub.proj.loadOther(k.substringBefore("|"), k.substringAfter("|")) }
            // Sessions and the project tree load in parallel and are applied together, so the list never
            // shows everything under Home first and re-sorts into projects a moment later.
            val (ss, pj) = coroutineScope {
                val a = async { hub.apiFor(hid, prof).sessions() }
                val b = async { runCatching { hub.proj.fetchProjects(gatewayFor(hid, prof)) }.onFailure { platform.log("HermesRpc", "loadProjects: $it") }.getOrNull() }
                a.await() to b.await()
            }
            // Every host+profile pair fills its own cache; only the pair on screen drives the shown list and banners.
            hub.hostSessions["$hid|$prof"] = ss
            if (pj != null) hub.proj.saveSnap(prof, ss, pj.first, pj.second, hid)
            if (hid == hub.activeHostId() && hub.isOnScreen(hid, prof)) {
                sessions = ss; hub.offline = false; hub.error = null
                if (pj != null) { hub.proj.projects = pj.first; hub.proj.activeProject = pj.second }
                hub.currentId?.let { id -> sessions.find { it.id == id }?.title?.let { hub.currentTitle = it } }
                hub.fillTabTitles(hid)
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { fail(e) } finally { hub.loading = false }
        hub.proj.loadSessionCtx(hid, prof)
    }

    /** Reload the current chat's transcript and the session list (top-bar refresh button). */
    var chatRefreshing by mutableStateOf(false)
    fun refreshChat() = scope.launch {
        chatRefreshing = true
        try {
            val c = hub.cur
            if (c.id != null && !c.streaming) hub.msg.loadMessagesInto(c)
            if (c.id != null) { runCatching { ensureLive(gatewayFor(hostOfChat(c), c.profile), c) }; hub.loadChatCtx(c) }
            // The chat's own host is reloaded (the shown list only when that host is the active one).
            val h = hostOfChat(c)
            if (h == hub.activeHostId()) refreshSessions().join() else hub.refreshHost(h).join()
        } finally { chatRefreshing = false }
    }

    // ---------- probing ----------
    /** One probed path to a host's relay (test-connection feedback). */
    data class Probe(val label: String, val url: String, val ok: Boolean, val ms: Long, val active: Boolean, val error: String)
    /** Probes of the active host (see [HostConnection.probes]). */
    var probes: List<Probe>
        get() = active.probes
        set(v) { active.probes = v }
    var probing: Boolean
        get() = active.probing
        set(v) { active.probing = v }
    /** url -> reachable for the active host's addresses (absent = untested); drives the status dot of each row. */
    val pathOk get() = active.pathOk
    fun pathLabel(url: String): String {
        val h = runCatching { java.net.URI(url).host }.getOrNull() ?: return s(Str.path_other)
        val p = h.split('.').mapNotNull { it.toIntOrNull() }
        return when {
            p.size == 4 && p[0] == 100 && p[1] in 64..127 -> "Tailscale"
            h.endsWith(".ts.net") -> "Tailscale"
            p.size == 4 && (p[0] == 10 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31)) -> s(Str.path_lan)
            else -> s(Str.path_other)
        }
    }

    /** Probes [servers] of the active host (plus the gateway found on our subnet). */
    fun testConnections(servers: List<String>) = scope.launch { active.probeNow(servers) }

    /** Probes every host's addresses in parallel; each host fills its own probes. */
    fun testConnections() = scope.launch {
        coroutineScope { connections.values.toList().map { h -> async { h.probeNow(h.addressUrls()) } }.awaitAll() }
    }

    /**
     * Settings save for the active host: [servers] become its addresses (in that order) and [key], when not blank, its key.
     * With no host yet, one is created.
     */
    fun saveSettings(servers: List<String>, key: String?) {
        val urls = servers.map { normUrl(it) }.filter { it.isNotEmpty() }.distinct()
        val hid = registry.activeHostId ?: registry.addHost("", key.orEmpty(), emptyList()).id
        if (!key.isNullOrBlank()) registry.setHostKey(hid, key)
        val current = registry.host(hid)?.addresses?.map { it.url }.orEmpty()
        current.filter { it !in urls }.forEach { registry.removeAddress(hid, it) }
        urls.filter { it !in current }.forEach { registry.addAddress(hid, it) }
        registry.moveAddress(hid, urls)
        registry.setActiveAddress(hid, null)
        syncHosts(); refreshActiveAddresses()
        connections[hid]?.closeGateways(); chatsOf(hid).forEach { it.liveId = null }
        scope.launch {
            try {
                pickRelay(); withTimeout(5000) { hub.api().health() }; hub.api().sessions()
                gateway(); hub.status = s(Str.connected_relay)
                hub.error = null; hub.offline = false; hub.openPage("sessions"); hub.proj.loadMeta()
            } catch (e: Exception) { fail(e) }
        }
    }

    // Runs after every property above is initialised (sessionsRun, sessionsNext, chatRefreshing, ...).
    init { syncHosts(); (hub.chats + hub.tabs + hub.cur).forEach { hostOfChat(it) } }
}
