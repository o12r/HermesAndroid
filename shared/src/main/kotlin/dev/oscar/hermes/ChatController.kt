package dev.oscar.hermes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Everything goes through the PC relay: lists/history/rename/delete via the gateway's native HTTP API;
 * chat turns, streaming, approvals, models and real slash commands via the desktop protocol (so desktop-created sessions work too).
 */
class ChatController(val store: Store, val platform: Platform, val scope: CoroutineScope, val main: CoroutineDispatcher) {
    /** What is on screen is the active tab: a page tab (sessions / pc / settings) or, when [activePage] is null, the chat [cur]. */
    val screen: Screen get() = when (activePage?.page) { null -> Screen.Chat; "sessions" -> Screen.Sessions; "settings" -> Screen.Settings; "assets" -> Screen.Assets; else -> Screen.Feature }
    /** Last opened host+profile+project (hostId, profile, projectId). Persisted through Store.lastOpenedRaw. */
    private var lastOpenedState: Triple<String, String, String?>? = store.lastOpenedRaw()?.split('\t')
        ?.let { p -> if (p.size >= 2 && p[0].isNotBlank() && p[1].isNotBlank()) Triple(p[0], p[1], p.getOrNull(2)?.ifBlank { null }) else null }
    /** The chat-level host+profile+project most recently opened, or null if none is known (or its host was removed). */
    fun lastOpened(): Triple<String, String, String?>? = lastOpenedState?.takeIf { conn.registry.host(it.first) != null }
    /** Records the chat that was just opened or created as the new-chat target. */
    fun setLastOpened(hostId: String, prof: String, projectId: String?) {
        lastOpenedState = Triple(hostId, prof, projectId)
        store.setLastOpenedRaw(listOf(hostId, prof, projectId.orEmpty()).joinToString("\t"))
    }
    /** Profile a chat of [hostId] starts in when none is given: the last opened chat's on that host, else its first profile. */
    fun defaultProfileOf(hostId: String): String =
        lastOpened()?.takeIf { it.first == hostId }?.second ?: profilesOf(hostId).firstOrNull() ?: "default"
    /** True when [hostId]/[prof] is the chat on screen: only that pair drives the shown UI state (banners, shown lists). */
    fun isOnScreen(hostId: String, prof: String): Boolean = hostId == cur.hostId && prof == cur.profile
    /** Every host+profile pair a new chat can be created on. */
    fun newChatTargets(): List<Pair<String, String>> = conn.registry.hosts().flatMap { h -> profilesOf(h.id).map { h.id to it } }
    /** True when a new chat has no unambiguous target (none opened yet and not exactly one host+profile): show a picker, then [newChatAt]. */
    val needsNewChatPicker: Boolean get() = lastOpened() == null && newChatTargets().size != 1
    /** New chat on an explicit host+profile (and project, if given). */
    fun newChatAt(hostId: String, prof: String, projectId: String? = null) = msg.newChat(hostId, prof, projectId)
    /** All open chats (any profile); [cur] is the one on screen. */
    val chats = mutableListOf<Chat>()
    var cur by mutableStateOf(Chat("default", null, null, store.activeHostId.orEmpty()).apply { model = store.modelFor(store.activeHostId.orEmpty()); effort = store.effortFor(store.activeHostId.orEmpty()) })
    var currentId: String? get() = cur.id; set(v) { cur.id = v }
    var currentTitle: String? get() = cur.title; set(v) { cur.title = v }
    val messages get() = cur.messages
    var streaming: Boolean get() = cur.streaming; set(v) { cur.streaming = v }
    var status: String? get() = cur.status; set(v) { cur.status = v }
    var approval: Approval? get() = cur.approval; set(v) { cur.approval = v }
    var clarify: Clarify? get() = cur.clarify; set(v) { cur.clarify = v }
    /** Proxy to the shown chat's attachments (each chat keeps its own list). */
    val attachments get() = cur.attachments
    /** Chats shown next to [cur] (split view); the UI adds/removes them. */
    val visible = mutableStateListOf<Chat>()
    /** True when the user can see [c]: it is [cur] or shown in a split pane. */
    fun isVisible(c: Chat): Boolean = c === cur || visible.any { it === c }
    var error by mutableStateOf<String?>(null)
    var offline by mutableStateOf(false)
    var loading by mutableStateOf(false)
    /** Open chats shown as tabs at the top of the chat screen (any profile). */
    val tabs = mutableStateListOf<Chat>()
    /** Scroll state of the tab row, shared by every screen so switching pages does not rebuild it (and re-scroll from the start). */
    fun addTab(c: Chat) { if (tabs.none { it === c }) tabs.add(c) }
    /** The page tab being shown (null = the chat [cur] is shown). */
    var activePage by mutableStateOf<Chat?>(null)

    /** Switch to an open tab (switches profile too if the tab belongs to another one). */
    fun switchTo(c: Chat) {
        if (c.page != null) { activePage = c; pageEntered(c.page!!, true); return }
        cur = c; c.unread = false; activePage = null; seen()
        msg.showCached(c)
        if (c.id != null) scope.launch {
            // Attach first: the gateway snapshot sets c.streaming (a stale flag clears), then the transcript is reloaded
            // whenever a tab is opened. A turn that finished elsewhere never delivered message.complete to a background
            // tab, so its MEDIA: lines would only be copied to the outbox here. sendMedia() is deduped per session+path.
            runCatching { conn.ensureLive(conn.gatewayFor(c.hostId, c.profile), c) }
            reloadOnOpen(c, "switch")
            loadChatCtx(c)
            if (c === cur) msg.kickProcPoll(c)
        }
    }

    /**
     * Reloads the stored transcript when a chat is opened. Skipped only while a turn is really running here
     * (streaming and already loaded), so live text is kept. Call after ensureLive, which settles c.streaming.
     */
    suspend fun reloadOnOpen(c: Chat, why: String) {
        val keep = c.streaming && c.loaded && c.liveId != null     // live connection up; else the transcript is reloaded
        platform.log("chatSync", "open($why) hostId=${c.hostId} session=${c.id} profile=${c.profile} streaming=${c.streaming} loaded=${c.loaded} own=${c.ownTurnLive()} -> ${if (keep) "keep live transcript" else "reload"}")
        if (!keep) msg.loadMessagesInto(c)
    }

    /** Context used/max of a chat from the PC (session.stats), on first entry and on refresh. */
    suspend fun loadChatCtx(c: Chat) {
        val sid = c.liveId ?: return
        runCatching { withTimeout(8000) { val g = conn.gatewayFor(c.hostId, c.profile)
            val r = g.call("session.stats", JSONObject().put("session_id", sid))
            conn.applyUsage(c, r)
            // A new chat has no session id yet, and an agent not built yet reports no context; the
            // resume snapshot can still carry stored figures if the stats path came up empty.
            if (c.ctxMax <= 0 && c.id != null) {
                val rr = g.call("session.resume", JSONObject().put("session_id", c.id).put("omit_messages", true))
                (rr.optJSONObject("usage") ?: rr).let { conn.applyUsage(c, it) }
            }
        } }
    }

    /** Entering a page tab: PC refreshes its screens, the session list reloads. */
    fun pageEntered(kind: String, refresh: Boolean) {
        if (!refresh) return
        if (kind == "sessions") conn.refreshSessions() else enabledFeatures.forEach { it.pageEntered(kind) }
    }
    /** Open (or switch to) a page tab - "sessions" (the start page), "pc" or "settings" - in the same row as the chats. */
    fun openPage(kind: String, refresh: Boolean = true) {
        val t = tabs.firstOrNull { it.page == kind } ?: Chat(defaultProfileOf(activeHostId()), null, null, activeHostId()).also {
            it.page = kind; it.readOnly = true; it.loaded = true
            it.title = s(enabledFeatures.firstNotNullOfOrNull { f -> f.pageTitleKey(kind) } ?: when (kind) { "sessions" -> Str.sessions; "assets" -> Str.assets; else -> Str.settings }); tabs.add(it) }
        activePage = t
        pageEntered(kind, refresh)
    }
    /** Back from Settings / PC: the chat that was open, else the session list. */
    fun leavePage() {
        if (tabs.any { it === cur }) { activePage = null; seen() } else openPage("sessions")
    }
    /** Close a tab; a running turn keeps going on the PC. Closing the shown tab moves to its neighbour; closing the last one opens the session list (start page). */
    fun closeTab(c: Chat) {
        val i = tabs.indexOfFirst { it === c }; if (i < 0) return
        tabs.removeAt(i)
        if (c.page == null && !c.streaming) engine.forgetChat(c)
        val shown = if (c.page != null) activePage === c else activePage == null && c === cur
        if (c.page == null && c === cur && !shown) { cur = newBlankChat(cur.hostId); return }
        if (!shown) return
        val next = tabs.getOrNull(i) ?: tabs.getOrNull(i - 1)
        if (c.page == null && (next == null || next.page != null)) cur = newBlankChat(activeHostId())
        if (next != null) switchTo(next) else openPage("sessions")
    }

    /** The open chat is on screen: its notifications are read. */
    fun seen() { if (screen == Screen.Chat && platform.visible) platform.clearAlerts(cur.id) }

    /** Settings group to open when Settings shows (e.g. "chat" = context, "model" = model defaults); read & cleared by SettingsScreen. */
    var settingsTarget by mutableStateOf<String?>(null)
    /** Open Settings from a chat, targeting a group. */
    fun openSettingsSection(target: String?) { settingsTarget = target; openPage("settings") }

    /** Queue [text] in the current chat: sent when the running turn ends. */
    fun queueMsg(text: String) { val t = text.trim(); if (t.isNotEmpty()) cur.queue.add(t) }
    fun drainQueue(c: Chat) { if (!c.streaming && c.queue.isNotEmpty()) msg.sendMessage(c.queue.removeAt(0), emptyList(), c) }

    /** The host selected for the per-host screens. */
    fun activeHostId(): String = conn.registry.activeHostId.orEmpty()

    /** Chats with a turn running on [hostId] for [profile]. */
    fun busyIds(hostId: String, profile: String): Set<String> =
        chats.filter { it.streaming && it.hostId == hostId && it.profile == profile }.mapNotNull { it.id }.toSet()

    /** Chat for (hostId, profile, id); id null always creates a new chat. Same profile name + session id on two hosts = two chats. */
    fun chatFor(hostId: String, profile: String, id: String?, title: String? = null): Chat =
        (if (id != null) chats.find { it.hostId == hostId && it.profile == profile && it.id == id } else null)
            ?: Chat(profile, id, title, hostId).initModel().also { chats.add(it); if (chats.size > 30) evictChats(it) }

    /** Keeps the chat list near 30: drops the oldest idle chats. Never [newest], the shown [cur], a streaming chat or one open as a tab. */
    private fun evictChats(newest: Chat) {
        val victims = chats.filter { c -> c !== newest && !isVisible(c) && !c.streaming && tabs.none { it === c } && chats.indexOf(c) < 10 }
        if (victims.isEmpty()) return
        chats.removeAll { c -> victims.any { it === c } }
        victims.forEach { engine.forgetChat(it) }
    }

    // Model and effort belong to the current chat. The last choice per profile is the default for new chats.
    var model: String get() = cur.model; set(v) { cur.model = v }
    var effort: String get() = cur.effort; set(v) { cur.effort = v }
    /** An empty new chat on [hostId], in that host's default profile. */
    private fun newBlankChat(hostId: String): Chat = Chat(defaultProfileOf(hostId), null, null, hostId).initModel()
    /** Give a chat its model: the one saved for that session, else the last one picked on its host. */
    fun Chat.initModel(): Chat = apply {
        model = id?.let { store.sessionModel(it) } ?: store.modelFor(hostId)
        effort = id?.let { store.sessionEffort(it) } ?: store.effortFor(hostId)
    }
    var modelMenuOpen by mutableStateOf(false)
    // ---- localisation / appearance / updates ----
    val engine: ChatEngine by lazy { ChatEngine(object : EngineHost {
        override val chats get() = this@ChatController.chats
        override val cur get() = this@ChatController.cur
        override fun isVisible(c: Chat) = this@ChatController.isVisible(c)
        override val screen get() = this@ChatController.screen
        override var error: String? get() = this@ChatController.error; set(v) { this@ChatController.error = v }
        override val platform get() = this@ChatController.platform
        override val paired get() = store.paired
        override fun s(key: String, vararg a: Any) = this@ChatController.s(key, *a)
        override fun alert(title: String, text: String, force: Boolean, profile: String?, session: String?, kind: String) =
            platform.alert(title, text, force = force, profile = profile, session = session, kind = kind)
        override suspend fun refreshIds(c: Chat) = this@ChatController.msg.refreshIds(c)
        override fun refreshSessions() { this@ChatController.conn.refreshSessions() }
        override fun noteTurnSession(hostId: String, prof: String, sid: String) = this@ChatController.noteTurnSession(hostId, prof, sid)
        override fun drainQueue(c: Chat) = this@ChatController.drainQueue(c)
        override fun reloadTranscript(c: Chat) { scope.launch { msg.loadMessagesInto(c) } }
        override fun sendMedia(c: Chat, rawText: String) = this@ChatController.msg.sendMedia(c, rawText)
        override fun adoptServerModel(c: Chat, info: JSONObject) = this@ChatController.conn.adoptServerModel(c, info)
        override suspend fun gatewayOf(c: Chat) = conn.gatewayFor(c.hostId, c.profile)
        override suspend fun gatewayCallOf(c: Chat, method: String, params: JSONObject) = conn.gatewayFor(c.hostId, c.profile).call(method, params)
        override fun relayFor(hostId: String): RelayClient = this@ChatController.relayFor(hostId)
        override suspend fun ensureLive(g: GatewayWs, c: Chat) = this@ChatController.conn.ensureLive(g, c)
        override fun fail(e: Throwable) = this@ChatController.conn.fail(e)
        override fun noteSent(text: String, atts: List<Attachment>) { msg.lastSent = text to atts }
        override fun saveReplyStat(sid: String, text: String, v: List<Float?>) { store.setReplyStat(sid, text, v); msg.pushReplyStats(sid) }
        override suspend fun uploadFile(path: String, hostId: String): Attachment? = withContext(Dispatchers.IO) {
            if (!this@ChatController.hotfix.attachments) throw ApiException(s(Str.attachments_disabled))
            val src = platform.openFile(path) ?: return@withContext null
            // The file goes to the relay of the chat's own host (with that host's key), not the active host.
            this@ChatController.pc.uploader.read(src, { this@ChatController.relayBaseOf(hostId) }, { this@ChatController.relayKeyOf(hostId) })
        }
    }, scope) }
    fun s(key: String, vararg a: Any): String = platform.string(key, *a)
    var theme by mutableStateOf(store.theme)
    val updates: Updater get() = platform.updater
    var update by mutableStateOf<UpdateInfo?>(null)
    var updateStatus by mutableStateOf<String?>(null)
    var updateProgress by mutableStateOf<Int?>(null)
    var hotfix by mutableStateOf(Hotfix.NONE)
    val forceUpdate get() = hotfix.minVersionCode > updates.currentCode

    var liveId: String? get() = cur.liveId; set(v) { cur.liveId = v }
    var generation: Int get() = cur.generation; set(v) { cur.generation = v }
    var revision: Int get() = cur.revision; set(v) { cur.revision = v }


    var clock by mutableStateOf(store.clock.also { Formats.clock = it; Formats.is24h = { platform.is24h() } })
    fun chooseClock(v: String) { clock = v; store.clock = v; Formats.clock = v }
    fun chooseTheme(t: String) { theme = t; store.theme = t }
    var powerMode by mutableStateOf(store.powerMode.also { GatewayWs.pingSec = if (platform.isSaver()) 60L else 30L })
    fun choosePower(m: String) {
        powerMode = m; store.powerMode = m; GatewayWs.pingSec = if (platform.isSaver()) 60L else 30L
        platform.keepAliveStart()      // re-applies the wake lock policy
    }

    var fontScale by mutableStateOf(store.fontScale)
    fun chooseFontScale(f: Float) { fontScale = f; store.fontScale = f }

    /** Hotfix config every launch/resume; update check at most every 6 h unless [manual]. */
    fun checkUpdates(manual: Boolean) = scope.launch {
        runCatching { updates.hotfix() }.getOrNull()?.let { h ->
            hotfix = h
        }
        if (!manual && !forceUpdate && System.currentTimeMillis() - store.lastUpdateCheck < 6 * 3600_000L) return@launch
        if (manual) updateStatus = s(Str.checking)
        val u = runCatching { updates.check() }.getOrElse { if (manual) updateStatus = s(Str.update_failed, it.message ?: "?"); return@launch }
        store.lastUpdateCheck = System.currentTimeMillis()
        update = u
        if (manual) updateStatus = if (u == null) s(Str.up_to_date) else null
    }

    var updateFileBytes by mutableStateOf(updates.downloadedSize())
    var installJob: kotlinx.coroutines.Job? = null
    fun installUpdate() {
        val u = update ?: return
        installJob = scope.launch {
            updateProgress = 0; updateStatus = null
            // The guard runs on main: a progress post queued before cancelUpdate() must not revive the bar.
            runCatching { updates.install(u) { p -> scope.launch(main) { if (installJob?.isActive == true) updateProgress = p } } }
                .onFailure { if (it !is kotlinx.coroutines.CancellationException) updateStatus = s(Str.update_failed, it.message ?: "?") }
            updateProgress = null; updateFileBytes = updates.downloadedSize()
        }
    }
    /** Stop the running download; the partial file is kept so a later install resumes it. */
    fun cancelUpdate() {
        installJob?.cancel(); installJob = null
        updateProgress = null; updateStatus = s(Str.update_cancelled)
        scope.launch(Dispatchers.IO) { kotlinx.coroutines.delay(300); withContext(main) { updateFileBytes = updates.downloadedSize() } }
    }
    fun deleteUpdateFile() {
        installJob?.cancel(); installJob = null; updateProgress = null
        scope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(300); updates.deleteFiles()
            withContext(main) { updateFileBytes = updates.downloadedSize(); updateStatus = s(Str.update_file_deleted) }
        }
    }
    fun close() {
        platform.unwatchNetwork()
        conn.gws.values.forEach { it.close() }
        features.forEach { it.close() }
    }

    val deviceId: String by lazy { platform.deviceId }



    /** Relay client for one host (its active address and its own key). */
    private val relayCache = HashMap<String, RelayClient>()
    fun relayFor(hostId: String): RelayClient = synchronized(relayCache) { relayCache.getOrPut(hostId) { RelayClient({ conn.registry.relayBase(hostId) }, { conn.registry.host(hostId)?.apiKey?.ifBlank { null } }, { s(Str.err_set_key) }) } }
    /** Base URL and key of a host, for the few raw calls that are not on RelayClient. */
    fun relayBaseOf(hostId: String = activeHostId()): String = conn.registry.relayBase(hostId)
    fun relayKeyOf(hostId: String = activeHostId()): String? = conn.registry.host(hostId)?.apiKey?.ifBlank { null }

    /** REST client for [prof] on one host. */
    fun apiFor(hostId: String, prof: String): ApiClient = conn.connection(hostId)?.api(prof) ?: throw ApiException(s(Str.srv_none))


    val conn = ConnectionController(this)
    val proj = ProjectController(this)
    val skp = SkillPluginController(this)
    val clone = CloneController(this)
    val pc = PcController(this)
    val msg = MessageController(this)

    /** Optional features found on the classpath (see [ChatFeature]); absent modules just are not in the list. */
    val features: List<ChatFeature> = java.util.ServiceLoader.load(ChatFeature::class.java, ChatFeature::class.java.classLoader).toList()
    /** Feature ids the user switched off (Settings → modules); observable, so their entry points vanish at once. */
    val offFeatures = mutableStateListOf<String>().also { l -> features.forEach { if (!store.featureEnabled(it.id)) l.add(it.id) } }
    /** Features left switched on: pages, entry points, badges and background work of the others stay off. */
    val enabledFeatures: List<ChatFeature> get() = features.filter { it.id !in offFeatures }
    fun featureOn(id: String): Boolean = id !in offFeatures
    /** Turn a feature on/off at runtime (persisted); switching one off also closes its open page. */
    fun setFeatureOn(id: String, on: Boolean) {
        if (on) offFeatures.remove(id) else if (id !in offFeatures) offFeatures.add(id)
        store.setFeatureEnabled(id, on)
        if (!on) activePage?.page?.let { p -> if (features.any { it.id == id && it.pageTitleKey(p) != null }) leavePage() }
    }
    /** Settings groups / feature entries pinned to the top bar, in pin order (persisted; stale ids are ignored). */
    val pinned = mutableStateListOf<String>().also { it.addAll(store.pinnedTop()) }
    fun isPinned(id: String): Boolean = id in pinned
    fun setPinned(id: String, on: Boolean) {
        if (on) { if (id !in pinned) pinned.add(id) } else pinned.remove(id)
        store.setPinnedTop(pinned.toList())
    }
    inline fun <reified T : ChatFeature> feature(): T? = features.filterIsInstance<T>().firstOrNull()
    init { features.forEach { it.attach(this) } }

    /** Session pins ("profile<TAB>id"); a state list so the session list re-sorts at once. */
    val sessPins = mutableStateListOf<String>().also { l ->
        // Pins are "host<TAB>profile<TAB>id".
        l.addAll(store.pinnedSessions().map { it.hostId + Char(9) + it.profile + Char(9) + it.id })
    }
    /** A removed host: its chats, tabs and cached lists go. A chat on screen that belonged to it becomes a new chat of the selected host. */
    fun dropHost(hostId: String) {
        val wasCur = cur.hostId == hostId
        chats.removeAll { it.hostId == hostId }
        tabs.removeAll { it.hostId == hostId && it.page == null }
        hostSessions.keys.toList().filter { it.startsWith("$hostId|") }.forEach { hostSessions.remove(it) }
        hostProjects.keys.toList().filter { it.startsWith("$hostId|") }.forEach { hostProjects.remove(it) }
        openOverride.keys.toList().filter { it.substringAfter(':').substringBefore('|') == hostId }.forEach { openOverride.remove(it) }
        if (wasCur) cur = newBlankChat(activeHostId())
    }
    /** Sessions page expansion. Default per level from [expandLevel] (0 none, 1 hosts, 2 + profiles, 3 + projects);
     *  a manual toggle overrides one row until the level changes or the app restarts. Keys: "h:hid", "p:hid|prof", "j:hid|prof:pid". */
    var expandLevel by mutableStateOf(store.expandLevel().coerceIn(0, 3))
        private set
    fun chooseExpandLevel(v: Int) { expandLevel = v.coerceIn(0, 3); store.setExpandLevel(expandLevel); openOverride.clear() }
    val openOverride = mutableStateMapOf<String, Boolean>()
    fun hostOpen(hostId: String): Boolean = openOverride["h:" + hostId] ?: (expandLevel >= 1)
    fun profileOpen(hostId: String, profile: String): Boolean = openOverride["p:" + hostId + "|" + profile] ?: (expandLevel >= 2)
    fun projectOpen(hostId: String, profile: String, projectId: String): Boolean =
        openOverride["j:" + hostId + "|" + profile + ":" + projectId] ?: (expandLevel >= 3)
    fun toggleHost(hostId: String) { openOverride["h:" + hostId] = !hostOpen(hostId) }
    fun toggleProfile(hostId: String, profile: String) { openOverride["p:" + hostId + "|" + profile] = !profileOpen(hostId, profile) }
    fun toggleProject(hostId: String, profile: String, projectId: String) {
        openOverride["j:" + hostId + "|" + profile + ":" + projectId] = !projectOpen(hostId, profile, projectId)
    }
    /** Expanded profiles, keyed "hostId|profile" (their lists are loaded with the session refresh). */
    val expandedProfiles: Set<String> get() = conn.registry.hosts().flatMap { h -> profilesOf(h.id).filter { profileOpen(h.id, it) }.map { h.id + "|" + it } }.toSet()
    val expandedHosts: Set<String> get() = conn.registry.hosts().map { it.id }.filter { hostOpen(it) }.toSet()

    /** Sessions last loaded per "hostId|profile", for every host. */
    val hostSessions = mutableStateMapOf<String, List<Session>>()
    /** Projects last loaded per "hostId|profile", for every host and profile. */
    val hostProjects = mutableStateMapOf<String, List<Project>>()
    /** Projects of [profile] on [hostId]: the loaded tree, else the cached one (offline hosts). */
    fun projectsOf(hostId: String, profile: String): List<Project> =
        hostProjects["$hostId|$profile"] ?: proj.loadSnap(profile, hostId)?.second.orEmpty()
    /** Profiles of a host: from its live connection, else the cached list. */
    fun profilesOf(hostId: String): List<String> =
        (conn.connection(hostId)?.profiles?.map { it.first } ?: store.profileCache(hostId).map { it.first }).ifEmpty { listOf("default") }
    /** Sessions of every profile of [hostId]. Offline hosts keep the list loaded last. */
    fun sessionsOf(hostId: String): List<SessionItem> = profilesOf(hostId).flatMap { p ->
        val list = hostSessions["$hostId|$p"].orEmpty()
        list.map { SessionItem(hostId, p, it) }
    }
    /** Last [hostGroups] result, with the inputs it was built from. */
    private var hostGroupsMemo: Pair<List<Any?>, List<HostGroup>>? = null
    /** Derived view for the sessions page: host -> profile -> projects and sessions, with host status.
     *  Read on every recomposition, so it is memoised: the tree is rebuilt only when an input changed
     *  (host list, status, profile names, a profile's loaded sessions/projects, or its cached snapshot). */
    val hostGroups: List<HostGroup> get() {
        val rows = conn.registry.hosts().map { h -> h to profilesOf(h.id) }
        val inputs = ArrayList<Any?>()
        for ((h, profiles) in rows) {
            inputs.add(h); inputs.add(conn.connection(h.id)?.status ?: HostStatus.OFFLINE); inputs.add(profiles)
            for (p in profiles) {
                val k = "${h.id}|$p"
                inputs.add(hostSessions[k])
                val lp = hostProjects[k]
                inputs.add(lp)
                if (lp == null) inputs.add(proj.loadSnap(p, h.id))   // projectsOf falls back to the cached snapshot
            }
        }
        hostGroupsMemo?.let { (key, groups) -> if (key == inputs) return groups }
        val t0 = System.nanoTime()
        val groups = rows.map { (h, profiles) ->
            val status = conn.connection(h.id)?.status ?: HostStatus.OFFLINE
            HostGroup(h, status, profiles.map { p ->
                ProfileGroup(p, projectsOf(h.id, p), hostSessions["${h.id}|$p"].orEmpty().map { SessionItem(h.id, p, it) })
            }, status == HostStatus.OFFLINE)
        }
        hostGroupsMemo = inputs to groups
        platform.log("perf", "hostGroups rebuilt in ${(System.nanoTime() - t0) / 1_000_000.0} ms: ${rows.size} hosts, ${groups.sumOf { g -> g.profiles.sumOf { it.sessions.size } }} sessions")
        return groups
    }

    /** Shows a chat of (hostId, profile, id). The global profile is not changed. */
    fun openSession(hostId: String, profile: String, id: String?, title: String? = null): Chat {
        val c = chatFor(hostId, profile, id, title)
        if (title != null) c.title = title
        cur = c; addTab(c); activePage = null; seen()
        setLastOpened(hostId, profile, c.projectId)
        fillTabTitles(hostId)
        msg.showCached(c)
        if (id != null) scope.launch {
            runCatching { conn.ensureLive(conn.gatewayFor(hostId, profile), c) }
            reloadOnOpen(c, "openSession")
            loadChatCtx(c)
            if (c === cur) msg.kickProcPoll(c)
        }
        return c
    }

    private val refreshLock = Any()
    /** Hosts with a session reload running, and hosts that asked for another one meanwhile (see [refreshHost]). */
    private val hostRefreshing = HashSet<String>()
    private val hostRefreshAgain = HashSet<String>()
    /** Hosts with a debounced reload waiting (see [refreshHostSoon]). */
    private val hostSoon = HashMap<String, Job>()

    /** Reloads one host's sessions for each of its profiles, in parallel. An unreachable host is marked offline and keeps its last list.
     *  One reload per host at a time: a request during a reload is served by one more reload after it (requests merge, none is lost). */
    fun refreshHost(hostId: String): Job = scope.launch {
        synchronized(refreshLock) { if (hostId in hostRefreshing) { hostRefreshAgain.add(hostId); return@launch }; hostRefreshing.add(hostId) }
        var released = false
        try {
            do {
                synchronized(refreshLock) { hostRefreshAgain.remove(hostId) }
                loadHostOnce(hostId)
            } while (synchronized(refreshLock) {
                // Exit decision and release of the run flag in one block: a request arriving after this is a new run.
                val again = hostId in hostRefreshAgain
                if (!again) { hostRefreshing.remove(hostId); released = true }
                again
            })
        } finally { if (!released) synchronized(refreshLock) { hostRefreshing.remove(hostId); hostRefreshAgain.remove(hostId) } }
    }
    /** Puts the cached lists of every profile of [hostId] (the snapshot) in place, so they show before any network call. */
    private fun seedFromSnap(hostId: String) {
        for (p in profilesOf(hostId)) {
            val key = "$hostId|$p"
            val snap = proj.loadSnap(p, hostId) ?: continue
            if (key !in hostSessions) hostSessions[key] = snap.first
            if (key !in hostProjects) hostProjects[key] = snap.second
        }
    }
    /** [refreshHost] without the run guard: every profile of the host loads at once, and each renders when its own result arrives.
     *  Nothing waits for the address race, the profile scan or another profile: all of them run in parallel. */
    private suspend fun loadHostOnce(hostId: String) {
        val hc = conn.connection(hostId) ?: return
        seedFromSnap(hostId)
        coroutineScope {
            // Cached profiles start loading at once (they use the current address).
            // pickAddress owns ONLINE/CONNECTING/OFFLINE (OFFLINE only after repeated failed rounds, see HostConnection).
            // It is awaited before the live profile scan, which needs a reachable address; the live profile list then adds any profile not loaded yet.
            val started = HashSet<String>()
            fun start(p: String) { if (started.add(p)) launch { loadProfile(hostId, p) } }
            profilesOf(hostId).forEach { start(it) }
            runCatching { hc.pickAddress() }
            hc.scanProfilesNow()
            profilesOf(hostId).forEach { start(it) }
        }
        fillTabTitles(hostId)
    }
    /** One profile of [hostId]: its session list and its project tree, each stored as soon as it arrives. */
    private suspend fun loadProfile(hostId: String, p: String) = coroutineScope {
        val key = "$hostId|$p"
        val sl = async { runCatching { apiFor(hostId, p).sessions() }.onSuccess { hostSessions[key] = it; fillTabTitles(hostId) }.getOrNull() }
        // Projects come from the profile's own gateway; a failed load keeps the cached tree.
        val pj = async { runCatching { proj.fetchProjects(conn.gatewayFor(hostId, p)) }.onSuccess { (list, act) ->
            hostProjects[key] = list
            if (hostId == cur.hostId && p == cur.profile) { proj.projects = list; proj.activeProject = act }
        }.getOrNull() }
        val ss = sl.await(); val pr = pj.await()
        if (ss != null || pr != null) proj.saveSnap(p, hostSessions[key].orEmpty(), hostProjects[key].orEmpty(), pr?.second ?: proj.loadSnap(p, hostId)?.third, hostId)
    }
    /** Reloads [hostId]'s sessions 1 s after the last request; requests while one waits are merged into a single reload. */
    fun refreshHostSoon(hostId: String) {
        synchronized(refreshLock) {
            if (hostSoon[hostId]?.isActive == true) return
            hostSoon[hostId] = scope.launch { delay(1000); refreshHost(hostId) }
        }
    }
    /** True when neither the stored id nor the live id of an open chat is in the loaded lists of [hostId]/[prof]. */
    fun sessionListLacks(hostId: String, prof: String, sid: String): Boolean {
        val ids = hostSessions["$hostId|$prof"].orEmpty().map { it.id }.toSet()
        if (sid in ids) return false
        val stored = chats.firstOrNull { it.hostId == hostId && it.profile == prof && it.liveId == sid }?.id
        return stored == null || stored !in ids
    }
    /** A turn event for [sid]: when the lists lack that session, reload [hostId]'s sessions (debounced). */
    fun noteTurnSession(hostId: String, prof: String, sid: String) {
        if (sessionListLacks(hostId, prof, sid)) refreshHostSoon(hostId)
    }
    /** Gives open tabs of [hostId] that have no title the title of their session in the loaded session lists. */
    fun fillTabTitles(hostId: String) {
        tabs.toList().forEach { c ->
            val id = c.id ?: return@forEach
            if (c.page != null || c.hostId != hostId || !c.title.isNullOrBlank()) return@forEach
            val listed = hostSessions["$hostId|${c.profile}"]?.find { it.id == id }
            listed?.title?.takeIf { it.isNotBlank() }?.let { c.title = it }
        }
    }
    /** Reloads every host; the hosts run in parallel. */
    fun refreshAll() { conn.registry.hosts().forEach { refreshHost(it.id) } }
    fun isSessPinned(hostId: String, profile: String, id: String): Boolean = "$hostId\t$profile\t$id" in sessPins
    fun setSessPinned(hostId: String, profile: String, id: String, on: Boolean) {
        val k = "$hostId\t$profile\t$id"
        if (on) { if (k !in sessPins) sessPins.add(k) } else sessPins.remove(k)
        store.setPinnedSessions(sessPins.mapNotNull { k -> k.split(Char(9), limit = 3).takeIf { it.size == 3 }?.let { SessionRef(it[0], it[1], it[2]) } })
    }
    init { conn.registry.onHostRemoved { dropHost(it) } }
    /** Cold start: every host's cached lists go in before the first composition, so the sessions page paints from the snapshots while the network refresh runs. */
    init {
        val t0 = System.nanoTime()
        conn.registry.hosts().forEach { seedFromSnap(it.id) }
        platform.log("perf", "seedAllFromSnaps ${(System.nanoTime() - t0) / 1_000_000.0} ms")
    }
    init { openPage(if (store.paired) "sessions" else "settings", refresh = false); restoreTabs() }
    /** Chat tabs of the last run come back (not opened: the start page stays on screen); every change is saved. */
    private fun restoreTabs() {
        store.openTabsRaw().orEmpty().lineSequence().map { it.split('\t') }.filter { it.size >= 3 && it[2].isNotEmpty() }
            .filter { conn.registry.host(it[0]) != null }
            .forEach { addTab(chatFor(it[0], it[1], it[2], it.getOrNull(3)?.ifEmpty { null })) }
        scope.launch {
            snapshotFlow { tabs.filter { it.page == null && it.id != null }.joinToString("\n") { listOf(it.hostId, it.profile, it.id, it.title.orEmpty().replace('\t', ' ').replace('\n', ' ')).joinToString("\t") } }
                .collect { store.setOpenTabsRaw(it) }
        }
    }
    init {
        platform.watchNetwork({ scope.launch { if (store.paired) { delay(800); conn.syncHosts(); conn.startAll(); conn.pickRelay(); refreshAll() }; if (offline) conn.reconnect() } }, { scope.launch { status = s(Str.network_changed) } })
        scope.launch { pc.inboxWatch() }
        if (store.paired) scope.launch { conn.syncHosts(); conn.startAll(); refreshAll(); conn.pickRelay(); conn.refreshSessions(); proj.loadMeta() }
        checkUpdates(manual = false)
    }
}

/** Sessions page model: one session of a host's profile. */
data class SessionItem(val hostId: String, val profile: String, val session: Session)
/** Sessions page model: a profile of a host with its projects and sessions. */
data class ProfileGroup(val profile: String, val projects: List<Project>, val sessions: List<SessionItem>)
/** Sessions page model: a host with its status and profiles. [offline] = the host did not answer. */
data class HostGroup(val host: Host, val status: HostStatus, val profiles: List<ProfileGroup>, val offline: Boolean)

/** Phone-side commands: name to description string key. */
val SLASH_COMMANDS = listOf(
    "/new" to "cmd_new", "/model" to "cmd_model", "/think" to "cmd_think",
    "/retry" to "cmd_retry", "/stop" to "cmd_stop", "/profile" to "cmd_profile",
    "/sessions" to "cmd_sessions", "/delete" to "cmd_delete", "/help" to "cmd_help", "/reload-mcp" to "cmd_reload_mcp",
    "/undo" to "cmd_undo", "/save" to "cmd_save", "/reload-skills" to "cmd_reload_skills", "/steer" to "cmd_steer",
    "/queue" to "cmd_queue", "/bg" to "cmd_bg", "/btw" to "cmd_btw", "/resume" to "cmd_resume",
)
