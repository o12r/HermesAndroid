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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/**
 * runCatching that rethrows the caller's cancellation (a cancelled reconnect must not look like a failed one).
 * A timeout of the call's own withTimeout budget still counts as a plain failure.
 */
private inline fun <T> catchingUnlessCancelled(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: TimeoutCancellationException) {
    Result.failure(e)
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}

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
    val gws = java.util.concurrent.ConcurrentHashMap<String, GatewayWs>()
    /** Guards the [gws] map only. Connects are serialised per profile (see [connectLock]), never across profiles. */
    val gwLock = Mutex()
    private val connectLocks = HashMap<String, Mutex>()
    private fun connectLock(prof: String): Mutex = synchronized(connectLocks) { connectLocks.getOrPut(prof) { Mutex() } }
    val reconnectJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    /** Profiles whose background reconnect gave up after 3 tries; resumed when the app comes to the foreground. */
    val gaveUp = mutableSetOf<String>()
    /** This host's drop notice was shown and not yet cleared by a successful reconnect (per host). */
    var notifiedDrop = false
    private var lanLearnedFor: String? = null
    /** Failed race rounds in a row. The host shows OFFLINE only after [OFFLINE_AFTER] of them, never on one timeout. */
    private var failStreak = 0
    /** Serialises races: a startup race and a refresh race for the same host queue instead of interleaving. */
    private val raceLock = Mutex()
    private var monitorJob: Job? = null
    /** Race and reconnect jobs started for this host (see [track]); [stop] cancels them. */
    private val trackedJobs = java.util.concurrent.ConcurrentHashMap.newKeySet<Job>()
    /** Guards [closeEpoch] and the [gws] insert/clear pair; never held across a suspension. */
    private val gwMonitor = Any()
    /** Bumped by every [closeGateways]; a connect that started before a bump drops its socket instead of keeping it. */
    private var closeEpoch = 0

    private companion object {
        /** Budget for one health probe. Tailscale paths can be slow on the first packet. */
        const val PROBE_MS = 6000L
        const val OFFLINE_AFTER = 2
        /** Budget for connecting one profile's gateway (socket + handshake). Short: loadLive and reconnects wait on it. */
        const val CONNECT_MS = 30000L
        /** Budget for loading one profile's live ids: one connect plus its active_list call. */
        const val LIVE_MS = CONNECT_MS + 5000L
    }

    fun isActive(): Boolean = ctl.registry.activeHostId == hostId
    fun apiKey(): String = host?.apiKey.orEmpty()
    fun addressUrls(): List<String> = host?.addresses?.map { it.url }.orEmpty()
    /** Base URL of this host: its active address, else its first one. */
    fun baseUrl(): String = ctl.registry.relayBase(hostId)

    /** API client for this host (its active address, its own key). */
    fun api(prof: String = ownProfile()): ApiClient {
        val key = apiKey().ifBlank { throw ApiException(ctl.s(Str.err_set_key)) }
        return ApiClient(baseUrl(), prof, key, onRefused = { ctl.keyRefused(hostId) })
    }

    // ---------- profiles ----------
    fun profileNames() = profiles.map { it.first }
    /** This host's own profile for its probes and health calls: its first known profile (cache, else "default"). */
    fun ownProfile(): String = profiles.firstOrNull()?.first?.takeIf { it.isNotBlank() } ?: "default"
    val orderedProfiles: List<Pair<String, String>> get() = profiles.sortedWith(
        compareBy<Pair<String, String>> { p -> profileOrder.indexOf(p.first).let { if (it < 0) Int.MAX_VALUE else it } }.thenBy { it.first.lowercase() })
    fun saveProfileOrder(names: List<String>) { profileOrder = names; store.setProfileOrder(hostId, names) }

    /** Scans this host's profiles (profiles.list) and caches them for offline use. */
    suspend fun scanProfilesNow() {
        catchingUnlessCancelled {
            val p = profiles.firstOrNull()?.first ?: "default"     // a profile this host has (cache, else default)
            val r = gatewayFor(p).call("profiles.list", JSONObject())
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
                if (catchingUnlessCancelled { withTimeout(PROBE_MS) { ApiClient(u, ownProfile(), key).health() } }.isSuccess) u to (System.nanoTime() - t0) / 1_000_000 else null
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
        val ip = catchingUnlessCancelled { withTimeout(5000) { ApiClient(via, ownProfile(), key).lanIps() } }.getOrNull()
            ?.firstOrNull { ctl.sameSubnet(it, me) } ?: return
        lanLearnedFor = me
        val url = "http://$ip:8643"
        if (ctl.registry.hostOfAddress(url) == null) ctl.probeRelay(url, key, 3000)?.let { ctl.offer(url, it.optString("host"), hostId) }
    }

    /** Scans our /24 and the gateway for relays, at most once a minute. Found relays become candidates only. */
    suspend fun scanLan(key: String, me: String?) {
        if (me == null || !ctl.claimLanScan()) return     // one sweep per minute shared by all hosts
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
        ctl.resetLanScan()
        val key = apiKey()
        if (key.isBlank()) return
        scanLan(key, ctl.wifiIp())
    }

    // ---------- gateways ----------
    /**
     * Closes this host's gateways and clears the live ids of the chats that used them. It never suspends (callers are
     * synchronous), so it takes [gwMonitor] instead of the connect Mutex; a connect still running then drops its socket.
     */
    fun closeGateways() {
        val (profs, open) = synchronized(gwMonitor) {
            closeEpoch++
            val p = gws.keys.toSet()
            val o = gws.values.toList()
            gws.clear()     // first, so onClosed of these sockets sees they were closed on purpose
            p to o
        }
        open.forEach { it.close() }
        ctl.chatsOf(hostId).filter { it.profile in profs }.forEach { it.liveId = null }
    }

    fun cancelReconnects() { reconnectJobs.values.forEach { it.cancel() }; reconnectJobs.clear() }
    /** Stops this host: cancels its reconnects and closes its gateways. */
    fun stop() {
        cancelReconnects()
        trackedJobs.toList().forEach { it.cancel() }; trackedJobs.clear()     // a removed host is not raced or reconnected again
        closeGateways(); monitorJob?.cancel(); monitorJob = null; status = HostStatus.OFFLINE
    }
    /** Races this host's addresses in the background. */
    fun start(): Job { ensureMonitor(); return track(scope.launch { pickAddress() }) }
    /** Keeps [job] (a race or reconnect of this host) so [stop] can cancel it. Returns it. */
    fun track(job: Job): Job { trackedJobs.add(job); job.invokeOnCompletion { trackedJobs.remove(job) }; return job }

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
                val ok = catchingUnlessCancelled { if (status == HostStatus.ONLINE) probeActive() else pickAddress() }.getOrDefault(false)
                if (ok) n = 0
                delay(if (ok) 30_000L else backoff[minOf(n++, backoff.size - 1)])
            }
        }
    }

    /** Health of the active address only; a failure falls back to the full race (which applies the offline hysteresis). */
    private suspend fun probeActive(): Boolean {
        val u = ctl.registry.activeAddress(hostId) ?: return pickAddress()
        val key = apiKey()
        val ok = catchingUnlessCancelled { withTimeout(PROBE_MS) { ApiClient(u, ownProfile(), key).health() } }.isSuccess
        if (ok) { failStreak = 0; pathOk[u] = true; return true }
        return pickAddress()
    }

    /** This host's gateway for [prof]; connects it when it is not open. */
    suspend fun gatewayFor(prof: String): GatewayWs {
        return connectLock(prof).withLock {
            gwLock.withLock { gws[prof]?.takeIf { it.open } }?.let { return it }
            val h = host ?: throw ApiException(ctl.s(Str.srv_none))
            if (h.addresses.isEmpty()) throw ApiException(ctl.s(Str.srv_none))
            val key = h.apiKey.ifBlank { throw ApiException(ctl.s(Str.no_key_set)) }
            if (h.revoked) throw ApiException(ctl.s(Str.host_revoked))
            gwLock.withLock { gws.remove(prof) }?.close()
            ctl.chatsOf(hostId).filter { it.profile == prof }.forEach { it.liveId = null }
            val epoch0 = synchronized(gwMonitor) { closeEpoch }
            lateinit var g: GatewayWs
            g = GatewayWs(baseUrl(), prof, key, onRefused = { ctl.keyRefused(hostId) },
                onEvent = { t, sid, p -> scope.launch(main) { hub.engine.onEvent(hostId, prof, t, sid, p) } },
                onServerRequest = { id, m, p -> scope.launch(main) { hub.msg.onServerRequest(g, id, m, p) } },
                onClosed = { why -> scope.launch(main) {
                    if (gws[prof] !== g) return@launch      // replaced or closed on purpose
                    gws.remove(prof)
                    for (c in ctl.chatsOf(hostId).filter { it.profile == prof }) {
                        c.liveId = null
                        if (c.streaming) { c.dropped = true; c.status = ctl.s(Str.reconnecting) }
                    }
                    if (hub.isOnScreen(hostId, prof) && isActive() && hub.cur.streaming) why?.let { hub.error = it; hub.offline = true }
                    if (ctl.registry.host(hostId)?.revoked != true) scheduleReconnect(prof)   // revoked: no reconnect loop
                } }, logger = { tag, msg -> platform.log(tag, msg) })
            try { withTimeout(CONNECT_MS) { withContext(Dispatchers.IO) { g.connect() } } }
            catch (e: Throwable) { g.close(); throw e }     // never leave a half-open socket behind
            val kept = gwLock.withLock { synchronized(gwMonitor) { if (closeEpoch == epoch0) { gws[prof] = g; true } else false } }
            // An address switch closed the gateways while this one connected: drop the socket; the caller retries.
            if (!kept) { g.close(); throw ApiException(ctl.s(Str.reconnecting)) }
            status = HostStatus.ONLINE
            if (hub.isOnScreen(hostId, prof) && isActive() && hub.proj.serverCommands.isEmpty()) scope.launch { hub.proj.loadCatalog() }
            g
        }
    }

    /** Background reconnect for [prof] with backoff; after 3 failed tries in the background it gives up until the app is foregrounded. */
    fun scheduleReconnect(prof: String) {
        if (apiKey().isBlank() || reconnectJobs[prof]?.isActive == true) return
        if (ctl.chatsOf(hostId).none { it.profile == prof && it.id != null } && !hub.isOnScreen(hostId, prof)) return
        reconnectJobs[prof] = scope.launch {
            var delayMs = 1500L
            var bgFails = 0
            while (true) {
                delay(delayMs)
                if (catchingUnlessCancelled { pickAddress(); gatewayFor(prof); resync(prof) }.isSuccess) {
                    if (hub.isOnScreen(hostId, prof) && isActive()) { hub.offline = false; hub.error = null }
                    notifiedDrop = false; ctl.keepAliveStop(hostId); return@launch
                }
                if (!notifiedDrop) {      // notify at the first failed retry (whether or not the app is open)
                    notifiedDrop = true; platform.alert(ctl.s(Str.n_disconnected), ctl.s(Str.n_disconnected_text))
                }
                if (!platform.visible && ++bgFails >= 3) {
                    gaveUp.add(prof)
                    if (!notifiedDrop) { notifiedDrop = true; platform.alert(ctl.s(Str.n_disconnected), ctl.s(Str.n_disconnected_text)) }
                    ctl.keepAliveStop(hostId); return@launch
                }
                delayMs = (delayMs * 2).coerceAtMost(60_000L)
            }
        }
    }

    /** After a (re)connect: re-attach every open chat of [prof] on this host's gateway; a turn that finished meanwhile is reloaded. */
    suspend fun resync(prof: String) {
        val g = gatewayFor(prof)
        for (c in ctl.chatsOf(hostId).filter { it.profile == prof && it.id != null && (it === hub.cur || it.dropped || it.streaming) }) {
            catchingUnlessCancelled {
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
                    val r = catchingUnlessCancelled { withTimeout(5000) { ApiClient(u, ownProfile(), key).health() } }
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
            p to catchingUnlessCancelled { withTimeout(LIVE_MS) {
                val a = gatewayFor(p).call("session.active_list", JSONObject()).optJSONArray("sessions") ?: JSONArray()
                (0 until a.length()).mapNotNull { a.optJSONObject(it)?.takeIf { o -> o.optString("status") != "idle" }?.optString("session_key")?.ifBlank { null } }.toSet()  // idle = merely kept alive, not in use
            } }.getOrNull()
        } }.awaitAll() }
        val gw = res.mapNotNull { (p, s) -> s?.let { p to it } }.toMap()
        liveKeys = (gw.keys + extra.keys).associateWith { p -> gw[p].orEmpty() + extra[p].orEmpty() }
    }
}
