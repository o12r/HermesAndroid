package dev.oscar.hermes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** Connection state of one host. */
enum class HostStatus { ONLINE, OFFLINE, CONNECTING }

/**
 * The live connection to ONE host: the race over its addresses, one gateway per profile, its reconnect loop,
 * profile list, session list and link probes. [ConnectionController] keeps one per host and runs them in parallel.
 * Addresses are only ever chosen from this host's own list, and nothing here adds addresses (scans only offer candidates).
 */
class HostConnection(private val ctl: ConnectionController, val hostId: String) {
    private val hub get() = ctl.hub
    private val store get() = ctl.store
    private val scope get() = ctl.scope
    private val platform get() = ctl.platform
    private val main get() = ctl.main

    /** The host as the registry holds it now (null once it is removed). */
    val host: Host? get() = ctl.registry.host(hostId)

    var status by mutableStateOf(HostStatus.OFFLINE)
    /** The address that answered last (null = none yet). */
    var activeAddress by mutableStateOf<String?>(ctl.registry.activeAddress(hostId))
    var profiles by mutableStateOf(store.profileCache(hostId).ifEmpty { listOf("default" to "") })
    var profileOrder by mutableStateOf(store.profileOrder(hostId))
    var sessions by mutableStateOf<List<Session>>(emptyList())
    /** Stored session ids open in some client, per profile (see [ConnectionController.liveKeys]). */
    var liveKeys by mutableStateOf<Map<String, Set<String>>>(emptyMap())
    /** url -> reachable, for this host's addresses (drives the status dot of each row). */
    val pathOk = mutableStateMapOf<String, Boolean>()
    var probes by mutableStateOf<List<ConnectionController.Probe>>(emptyList())
    var probing by mutableStateOf(false)

    /** This host's gateways, one per profile. */
    val gws = mutableMapOf<String, GatewayWs>()
    val gwLock = Mutex()
    val reconnectJobs = mutableMapOf<String, Job>()
    /** Profiles whose background reconnect gave up after 3 tries; resumed when the app comes to the foreground. */
    val gaveUp = mutableSetOf<String>()
    private var lastScan = 0L
    private var lanLearnedFor: String? = null
    /** Failed race rounds in a row. The host shows OFFLINE only after [OFFLINE_AFTER] of them, never on one timeout. */
    private var failStreak = 0
    /** Serialises races: a startup race and a refresh race for the same host queue instead of interleaving. */
    private val raceLock = Mutex()
    private var monitorJob: Job? = null

    private companion object {
        /** Budget for one health probe. Tailscale paths can be slow on the first packet. */
        const val PROBE_MS = 6000L
        const val OFFLINE_AFTER = 2
    }

    fun isActive(): Boolean = ctl.registry.activeHostId == hostId
    fun apiKey(): String = host?.apiKey.orEmpty()
    fun addressUrls(): List<String> = host?.addresses?.map { it.url }.orEmpty()
    /** Base URL of this host: its active address, else its first one. */
    fun baseUrl(): String = ctl.registry.relayBase(hostId)

    /** API client for this host (its active address, its own key). */
    fun api(prof: String = hub.profile): ApiClient {
        val key = apiKey().ifBlank { throw ApiException(ctl.s(Str.err_set_key)) }
        return ApiClient(baseUrl(), prof, key)
    }

    // ---------- profiles ----------
    fun profileNames() = profiles.map { it.first }
    val orderedProfiles: List<Pair<String, String>> get() = profiles.sortedWith(
        compareBy<Pair<String, String>> { p -> profileOrder.indexOf(p.first).let { if (it < 0) Int.MAX_VALUE else it } }.thenBy { it.first.lowercase() })
    fun saveProfileOrder(names: List<String>) { profileOrder = names; store.setProfileOrder(hostId, names) }

    /** Scans this host's profiles (profiles.list) and caches them for offline use. */
    suspend fun scanProfilesNow() {
        runCatching {
            val r = gatewayFor(hub.profile).call("profiles.list", JSONObject())
            val a = r.optJSONArray("profiles") ?: JSONArray()
            val found = (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { o ->
                o.optString("name") to o.str("display_name").ifBlank { o.str("description") }
            }.filter { it.first.isNotBlank() }
            if (found.isNotEmpty()) { profiles = found; store.setProfileCache(hostId, found) }
        }.onFailure { platform.log("HermesRpc", "profiles.list: $it") }
    }
    fun scanProfiles(): Job = scope.launch { scanProfilesNow() }

    // ---------- address race ----------
    /**
     * Races this host's addresses. The fastest that answers wins, but the list order wins among those within 40 ms of
     * it, so similar paths don't flap. Switching the address closes only this host's gateways. Never adds addresses.
     */
    suspend fun pickAddress(): Boolean = raceLock.withLock { raceOnce() }

    private suspend fun raceOnce(): Boolean {
        val h = host ?: return false
        if (h.apiKey.isBlank()) return false
        val key = h.apiKey
        val me = ctl.wifiIp()
        val order = h.addresses.map { it.url }.distinct()
        if (order.isEmpty()) { status = HostStatus.OFFLINE; scanLan(key, me); return false }
        // A host that is already ONLINE, or already failing (failStreak > 0), keeps its status while the round runs.
        if (status == HostStatus.OFFLINE && failStreak == 0) status = HostStatus.CONNECTING
        val ms: Map<String, Long> = coroutineScope {
            order.map { u -> async {
                val t0 = System.nanoTime()
                if (runCatching { withTimeout(PROBE_MS) { ApiClient(u, hub.profile, key).health() } }.isSuccess) u to (System.nanoTime() - t0) / 1_000_000 else null
            } }.awaitAll().filterNotNull().toMap()
        }
        val fastest = ms.minByOrNull { it.value }
        if (fastest != null) {
            failStreak = 0
            order.forEach { pathOk[it] = ms.containsKey(it) }
            val u = order.first { ms[it] != null && ms[it]!! <= fastest.value + 40 }
            if (status != HostStatus.ONLINE) platform.log("conn", "$hostId: online via $u (${ms[u]} ms)")
            if (ctl.registry.activeAddress(hostId) != u) {
                platform.log("conn", "$hostId: address -> $u")
                ctl.registry.setActiveAddress(hostId, u); closeGateways()
            }
            activeAddress = u
            status = HostStatus.ONLINE
            if (me != null) scope.launch { learnLan(u, key, me) }
            return true
        }
        failStreak++
        if (failStreak >= OFFLINE_AFTER && status != HostStatus.OFFLINE) {
            platform.log("conn", "$hostId: offline after $failStreak failed rounds (${order.size} address(es))")
            status = HostStatus.OFFLINE
        } else if (failStreak < OFFLINE_AFTER) {
            platform.log("conn", "$hostId: probe round $failStreak failed; keeping status ${status}")
        }
        scanLan(key, me)     // only lists candidates; the user confirms them in Settings
        return false
    }

    /** Connected through [via]: asks that relay for its LAN addresses; the one on our Wi-Fi subnet is offered as a candidate. */
    suspend fun learnLan(via: String, key: String, me: String) {
        if (lanLearnedFor == me) return
        val ip = runCatching { withTimeout(5000) { ApiClient(via, hub.profile, key).lanIps() } }.getOrNull()
            ?.firstOrNull { ctl.sameSubnet(it, me) } ?: return
        lanLearnedFor = me
        val url = "http://$ip:8643"
        if (ctl.registry.hostOfAddress(url) == null) ctl.probeRelay(url, key, 3000)?.let { ctl.offer(url, it.optString("host"), hostId) }
    }

    /** Scans our /24 and the gateway for relays, at most once a minute. Found relays become candidates only. */
    suspend fun scanLan(key: String, me: String?) {
        if (me == null || System.currentTimeMillis() - lastScan < 60_000) return
        lastScan = System.currentTimeMillis()
        val base = me.substringBeforeLast('.')
        val ips = ((1..254).map { "$base.$it" } + listOfNotNull(ctl.localNet()?.second)).filter { it != me }.distinct()
        val found: List<Pair<String, JSONObject>> = withContext(Dispatchers.IO) {
            val sem = Semaphore(48)
            coroutineScope {
                ips.map { ip -> async { sem.withPermit {
                    val url = "http://$ip:8643"
                    ctl.probeRelay(url, key, 900)?.let { url to it }
                } } }.awaitAll().filterNotNull()
            }
        }
        found.forEach { (url, h) -> ctl.offer(url, h.optString("host"), hostId) }
    }

    /** Settings "Scan network" for this host: looks again now, ignoring the one-minute limit. Candidates only. */
    suspend fun scanNowLan() {
        lastScan = 0L
        val key = apiKey()
        if (key.isBlank()) return
        scanLan(key, ctl.wifiIp())
    }

    // ---------- gateways ----------
    /** Closes this host's gateways and clears the live ids of the chats that used them. */
    fun closeGateways() {
        val profs = gws.keys.toSet()
        gws.values.forEach { it.close() }
        gws.clear()
        hub.chats.filter { it.profile in profs }.forEach { it.liveId = null }
    }

    fun cancelReconnects() { reconnectJobs.values.forEach { it.cancel() }; reconnectJobs.clear() }
    /** Stops this host: cancels its reconnects and closes its gateways. */
    fun stop() { cancelReconnects(); closeGateways(); monitorJob?.cancel(); monitorJob = null; status = HostStatus.OFFLINE }
    /** Races this host's addresses in the background. */
    fun start(): Job { ensureMonitor(); return scope.launch { pickAddress() } }

    /**
     * Background health loop for this host: while ONLINE it re-checks the active address every 30 s (no switching unless
     * it fails); otherwise it re-races with backoff 2 s, 5 s, 10 s, 30 s (cap). A successful probe brings the host back online.
     */
    private fun ensureMonitor() {
        if (monitorJob?.isActive == true) return
        monitorJob = scope.launch {
            val backoff = longArrayOf(2_000L, 5_000L, 10_000L, 30_000L)
            var n = 0
            while (true) {
                if (apiKey().isBlank() || addressUrls().isEmpty()) { delay(30_000L); continue }
                val ok = runCatching { if (status == HostStatus.ONLINE) probeActive() else pickAddress() }.getOrDefault(false)
                if (ok) n = 0
                delay(if (ok) 30_000L else backoff[minOf(n++, backoff.size - 1)])
            }
        }
    }

    /** Health of the active address only; a failure falls back to the full race (which applies the offline hysteresis). */
    private suspend fun probeActive(): Boolean {
        val u = ctl.registry.activeAddress(hostId) ?: return pickAddress()
        val key = apiKey()
        val ok = runCatching { withTimeout(PROBE_MS) { ApiClient(u, hub.profile, key).health() } }.isSuccess
        if (ok) { failStreak = 0; pathOk[u] = true; return true }
        return pickAddress()
    }

    /** This host's gateway for [prof]; connects it when it is not open. */
    suspend fun gatewayFor(prof: String): GatewayWs {
        return gwLock.withLock {
            gws[prof]?.takeIf { it.open }?.let { return it }
            val h = host ?: throw ApiException(ctl.s(Str.srv_none))
            if (h.addresses.isEmpty()) throw ApiException(ctl.s(Str.srv_none))
            val key = h.apiKey.ifBlank { throw ApiException("Set the API key in Settings") }
            gws.remove(prof)?.close()
            hub.chats.filter { it.profile == prof }.forEach { it.liveId = null }
            lateinit var g: GatewayWs
            g = GatewayWs(baseUrl(), prof, key,
                onEvent = { t, sid, p -> scope.launch(main) { hub.engine.onEvent(hostId, prof, t, sid, p) } },
                onServerRequest = { id, m, p -> scope.launch(main) { hub.msg.onServerRequest(g, id, m, p) } },
                onClosed = { why -> scope.launch(main) {
                    if (gws[prof] !== g) return@launch      // replaced or closed on purpose
                    gws.remove(prof)
                    for (c in hub.chats.filter { it.profile == prof }) {
                        c.liveId = null
                        if (c.streaming) { c.dropped = true; c.status = ctl.s(Str.reconnecting) }
                    }
                    if (prof == hub.profile && isActive() && hub.cur.streaming) why?.let { hub.error = it; hub.offline = true }
                    scheduleReconnect(prof)
                } }, logger = { tag, msg -> platform.log(tag, msg) })
            withContext(Dispatchers.IO) { g.connect() }
            gws[prof] = g
            status = HostStatus.ONLINE
            if (prof == hub.profile && isActive() && hub.proj.serverCommands.isEmpty()) scope.launch { hub.proj.loadCatalog() }
            g
        }
    }

    /** Background reconnect for [prof] with backoff; after 3 failed tries in the background it gives up until the app is foregrounded. */
    fun scheduleReconnect(prof: String) {
        if (apiKey().isBlank() || reconnectJobs[prof]?.isActive == true) return
        if (hub.chats.none { it.profile == prof && it.id != null } && prof != hub.profile) return
        reconnectJobs[prof] = scope.launch {
            var delayMs = 1500L
            var bgFails = 0
            while (true) {
                delay(delayMs)
                if (runCatching { pickAddress(); gatewayFor(prof); resync(prof) }.isSuccess) {
                    if (prof == hub.profile && isActive()) { hub.offline = false; hub.error = null }
                    ctl.notifiedDrop = false; return@launch
                }
                if (!ctl.notifiedDrop) {      // notify at the first failed retry (whether or not the app is open)
                    ctl.notifiedDrop = true; platform.alert(ctl.s(Str.n_disconnected), ctl.s(Str.n_disconnected_text))
                }
                if (!platform.visible && ++bgFails >= 3) {
                    gaveUp.add(prof)
                    if (!ctl.notifiedDrop) { ctl.notifiedDrop = true; platform.alert(ctl.s(Str.n_disconnected), ctl.s(Str.n_disconnected_text)) }
                    platform.keepAliveStop(); return@launch
                }
                delayMs = (delayMs * 2).coerceAtMost(60_000L)
            }
        }
    }

    /** After a (re)connect: re-attach every open chat of [prof] on this host's gateway; a turn that finished meanwhile is reloaded. */
    suspend fun resync(prof: String) {
        val g = gatewayFor(prof)
        for (c in hub.chats.filter { it.profile == prof && it.id != null && (it === hub.cur || it.dropped || it.streaming) }) {
            runCatching {
                val running = ctl.attach(g, c)
                if (!running && (c.dropped || c.streaming)) { c.streaming = false; c.status = null; hub.msg.loadMessagesInto(c) }
                else if (running) { c.streaming = true; c.status = ctl.s(Str.reconnected_running) }
                c.dropped = false
            }
        }
    }

    // ---------- probing and live marks ----------
    /** Probes [urls] (plus the gateway found on our subnet) and fills [probes]/[pathOk]. Suspends until done. */
    suspend fun probeNow(urls: List<String>) {
        val key = apiKey()
        if (key.isBlank()) { hub.status = ctl.s(Str.err_set_key); return }
        probing = true; probes = emptyList()
        try {
            val gwUrl = ctl.localNet()?.second?.let { "http://$it:8643" }
            val list = (urls.map { normalizeUrl(it) } + listOfNotNull(gwUrl)).filter { it.isNotBlank() }.distinct()
            list.forEach { pathOk.remove(it) }
            val active = ctl.registry.activeAddress(hostId)
            probes = coroutineScope {
                list.map { u -> async(Dispatchers.IO) {
                    val t0 = platform.elapsedMs()
                    val r = runCatching { withTimeout(5000) { ApiClient(u, hub.profile, key).health() } }
                    ConnectionController.Probe(ctl.pathLabel(u), u, r.isSuccess, platform.elapsedMs() - t0, r.isSuccess && u == (active ?: list.first()),
                        r.exceptionOrNull()?.let { if (it is kotlinx.coroutines.TimeoutCancellationException) "timeout" else it.message.orEmpty() }.orEmpty())
                } }.awaitAll()
            }
            probes.forEach { pathOk[it.url] = it.ok }
        } finally { probing = false }
    }
    fun probe(urls: List<String>): Job = scope.launch { probeNow(urls) }

    /** Live ids for this host: its own gateways' active lists merged with [extra] (remote and local tabs). */
    suspend fun loadLive(profs: List<String>, extra: Map<String, Set<String>>) {
        val res = coroutineScope { profs.map { p -> async {
            p to runCatching { withTimeout(8000) {
                val a = gatewayFor(p).call("session.active_list", JSONObject()).optJSONArray("sessions") ?: JSONArray()
                (0 until a.length()).mapNotNull { a.optJSONObject(it)?.takeIf { o -> o.optString("status") != "idle" }?.optString("session_key")?.ifBlank { null } }.toSet()  // idle = merely kept alive, not in use
            } }.getOrNull()
        } }.awaitAll() }
        val gw = res.mapNotNull { (p, s) -> s?.let { p to it } }.toMap()
        liveKeys = (gw.keys + extra.keys).associateWith { p -> gw[p].orEmpty() + extra[p].orEmpty() }
    }
}
