package dev.oscar.hermes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
class ProjectController(val hub: ChatController) {
    val store get() = hub.store
    val scope get() = hub.scope
    val platform get() = hub.platform
    val main get() = hub.main
    fun s(key: String, vararg a: Any): String = hub.s(key, *a)

    /** Project groups from projects.tree (Home = sessions outside any project). */
    var projects by mutableStateOf<List<Project>>(emptyList())
    var activeProject by mutableStateOf<String?>(null)
    /** Parsed snapshots per "hostId|profile", with the stored JSON text they came from: a parse runs only when that text changed. */
    private val snapMemo = HashMap<String, Pair<String, Triple<List<Session>, List<Project>, String?>?>>()
    init {
        ApiClient.allowLanHttp = store.allowLan
        // The cached snapshot is read and parsed on IO; the lists are set on the main thread when it is ready.
        scope.launch(Dispatchers.IO) {
            val snap = loadSnap(hub.lastProfile()) ?: return@launch
            withContext(hub.main) { hub.conn.sessions = snap.first; projects = snap.second; activeProject = snap.third }
        }
    }
    /** Project the user last tapped on the session list; the "New chat" button uses it before the default project. */
    var lastProject by mutableStateOf<Project?>(null)
    val fabProject: Project? get() = lastProject?.let { l -> projects.find { it.id == l.id } ?: l } ?: projects.find { it.id == activeProject }
    /** Folder for the next new chat (project primary path), null = Hermes default. */
    var newChatCwd: String? = null
    var newChatNone = false
    var modelOptions by mutableStateOf<ModelOptions?>(null)
    var skills by mutableStateOf<List<Skill>>(emptyList())
    var serverCommands by mutableStateOf<List<Pair<String, String>>>(emptyList())
    suspend fun loadCatalog(chat: Chat = hub.cur) {
        runCatching {
            val g = hub.conn.gatewayFor(hub.conn.hostOfChat(chat), chat.profile); val sid = chat.liveId
            val r = g.call("commands.catalog", if (sid != null) JSONObject().put("session_id", sid) else JSONObject())
            val pairs = r.optJSONArray("pairs") ?: JSONArray()
            val desc = (0 until pairs.length()).mapNotNull { i -> pairs.optJSONArray(i)?.let { it.optString(0) to it.optString(1) } }.toMap()
            val sk = r.optJSONObject("skills")
            skills = sk?.keys()?.asSequence()?.map { Skill(it.removePrefix("/"), desc[it].orEmpty()) }?.toList().orEmpty()
            serverCommands = (0 until pairs.length()).mapNotNull { i -> pairs.optJSONArray(i)?.let { it.optString(0) to it.optString(1) } }
                .filter { (c, _) -> c.startsWith("/") && SLASH_COMMANDS.none { it.first == c } }
        }.onFailure { if (it is CancellationException) throw it }
    }

    // ---------- meta ----------
    fun loadMeta(hostId: String = hub.activeHostId(), prof: String = hub.lastProfile()) = scope.launch {
        // The reads run in parallel; a model.options failure is shown, not swallowed.
        val opts = async {
            try { ApiClient.parseModelOptions(hub.conn.gatewayFor(hostId, prof).call("model.options", JSONObject())) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { hub.error = "model options: " + (e.message ?: e.javaClass.simpleName); null }
        }
        val cat = async { loadCatalog() }
        hub.conn.scanProfiles()
        opts.await()?.let { modelOptions = it }
        cat.await()
    }
    fun modelLabel(): String = if (hub.model.isBlank()) "Default: " + (modelOptions?.currentModel?.ifBlank { null } ?: "server")
        else hub.model.substringAfter('|')
    /** True while a model/effort switch is in flight to the PC; the chips show the PC's state until it confirms. */
    var switching by mutableStateOf(false)

    /**
     * Model pick. A chat that already has a PC session switches it on the PC (config.set) and then re-reads the
     * session, so the chip only changes once the PC confirms. A not-yet-created chat keeps the pick locally; it goes
     * out with the first prompt.
     */
    fun chooseModel(key: String) {
        val c = hub.cur
        store.setModelFor(c.hostId.ifEmpty { hub.activeHostId() }, "", key)     // host-wide: no profile
        if (c.id == null || c.createdHere && c.serverModel == null) { hub.model = key; return }
        val m = key.substringAfter('|', "").ifBlank { null }
        val pr = key.substringBefore('|', "").ifBlank { null }
        val payload = JSONObject().put("model", m ?: "reset")
        if (m != null && pr != null) payload.put("provider", pr)
        switchOnPc(c, "model", payload)
    }
    fun chooseEffort(e: String) {
        val c = hub.cur
        store.setEffortFor(c.hostId.ifEmpty { hub.activeHostId() }, "", e)     // host-wide: no profile
        if (c.id == null || c.createdHere && c.serverModel == null) { hub.effort = e; return }
        switchOnPc(c, "reasoning", JSONObject().put("effort", e.ifBlank { JSONObject.NULL }))
    }

    /** A guarded model pick the PC wants confirmed: (message, payload to resend with its confirm token). */
    var modelConfirm by mutableStateOf<Pair<String, JSONObject>?>(null)
    /** Set when a model switch left the chat's context above the new window: the UI offers to compress. */
    var compressAsk by mutableStateOf<Chat?>(null)
    fun answerCompress(yes: Boolean) {
        val c = compressAsk ?: return; compressAsk = null
        if (yes && c === hub.cur) hub.msg.compressChat("")
    }
    fun confirmModel(yes: Boolean) {
        val p = modelConfirm ?: return; modelConfirm = null
        if (yes) switchOnPc(hub.cur, "model", p.second)
    }

    /** Model/effort pick as the PC's revision-fenced session.mutate (what the desktop does), then re-read the session. */
    fun switchOnPc(c: Chat, op: String, payload: JSONObject) = scope.launch {
        switching = true
        try {
            val g = hub.conn.gatewayFor(hub.conn.hostOfChat(c), c.profile); val sid = hub.conn.ensureLive(g, c)
            // mutate() runs on c's own gateway, revision and generation, so the switch lands on c whichever chat is open.
            val r = hub.msg.mutate(op, payload, c)
            if (r.optString("status") == "confirmation_required" || r.optBoolean("confirm_required")) {
                val token = r.optString("confirm")
                modelConfirm = r.optString("confirm_message").ifBlank { s(Str.confirm_model) } to
                    JSONObject(payload.toString()).put("confirm", token)
            } else (r.optString("note").ifBlank { r.optString("warning") }).ifBlank { null }?.let { c.messages.add(UiMsg("system", it)) }
            syncFromPc(g, c, sid)
            if (op == "model" && modelConfirm == null) runCatching {
                hub.conn.applyUsage(c, g.call("session.stats", JSONObject().put("session_id", sid)))
                if (c.ctxMax > 0 && c.ctxUsed > c.ctxMax) compressAsk = c
            }
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { hub.error = s(Str.switch_failed) + ": " + (e.message ?: e.javaClass.simpleName)
            runCatching { syncFromPc(hub.conn.gatewayFor(hub.conn.hostOfChat(c), c.profile), c, c.liveId ?: return@runCatching) }
        } finally { switching = false }
    }

    /** Re-read model/effort from the PC session (the only source of truth once it exists). */
    suspend fun syncFromPc(g: GatewayWs, c: Chat, sid: String) {
        val info = runCatching { g.call("session.info", JSONObject().put("session_id", sid)) }.getOrNull()
            ?: g.call("session.resume", JSONObject().put("session_id", c.id).put("omit_messages", true)).optJSONObject("info")
            ?: return
        c.createdHere = false
        hub.conn.adoptServerModel(c, info)
    }

    suspend fun loadProjects(hostId: String = hub.activeHostId(), prof: String = hub.lastProfile()) {
        val (list, active) = fetchProjects(hub.conn.gatewayFor(hostId, prof), activeProject to projects.filter { it.archived }.map { it.id }.toSet())
        activeProject = active; projects = list
    }

    /** Sessions + projects of every other expanded profile (cached; refreshed with the session list). */
    var otherData by mutableStateOf<Map<String, Triple<List<Session>, List<Project>, String?>>>(emptyMap())
    /** Last failed load per "hostId|profile" (absent = last load ok). The stale list stays shown; the UI can show a stale hint. */
    val otherFailed = mutableStateMapOf<String, String>()
    /** Profiles whose project tree is expanded on the session page, keyed "hostId|profile" (same set as ChatController's). */
    val expandedProfiles: Set<String> get() = hub.expandedProfiles

    fun toggleProfileExpanded(p: String, hostId: String = hub.activeHostId()) {
        hub.toggleProfile(hostId, p)
        val own = hostId == hub.activeHostId() && p == hub.lastProfile()
        if ((hostId + "|" + p) in expandedProfiles && !own) { cachedFor(hostId, p)?.let { otherData = otherData + ((hostId + "|" + p) to it) }; loadOther(hostId, p) }
    }

    fun cachedFor(p: String): Triple<List<Session>, List<Project>, String?>? = cachedFor(hub.activeHostId(), p)
    fun cachedFor(hostId: String, p: String): Triple<List<Session>, List<Project>, String?>? = otherData[hostId + "|" + p] ?: loadSnap(p, hostId)

    /** Caches a profile's sessions and projects; [hostId] null = the active host (legacy). */
    fun saveSnap(p: String, ss: List<Session>, pr: List<Project>, act: String?, hostId: String? = null) = runCatching {
        val o = JSONObject().put("active", act ?: "")
        o.put("sessions", JSONArray().also { a -> ss.forEach { s -> a.put(JSONObject().put("id", s.id).put("title", s.title ?: JSONObject.NULL)
            .put("preview", s.preview ?: JSONObject.NULL).put("la", s.lastActive ?: JSONObject.NULL).put("n", s.count).put("src", s.source ?: JSONObject.NULL)) } })
        o.put("projects", JSONArray().also { a -> pr.forEach { x -> a.put(JSONObject().put("id", x.id).put("name", x.name).put("path", x.path ?: JSONObject.NULL)
            .put("home", x.isHome).put("auto", x.isAuto).put("arch", x.archived).put("ids", JSONArray(x.sessionIds)).put("cwd", x.homeCwd ?: JSONObject.NULL)) } })
        if (hostId == null) store.setSnap(p, o.toString()) else store.setSnap(hostId, p, o.toString())
    }

    /** Cached sessions/projects/active of a profile. Memoised by the stored text (saveSnap rewrites it, which invalidates the entry). */
    fun loadSnap(p: String, hostId: String? = null): Triple<List<Session>, List<Project>, String?>? {
        val raw = (if (hostId == null) store.snap(p) else store.snap(hostId, p)) ?: return null
        val key = "$hostId|$p"
        synchronized(snapMemo) { snapMemo[key]?.let { (text, parsed) -> if (text == raw) return parsed } }
        val t0 = System.nanoTime()
        val parsed = parseSnap(raw)
        platform.log("perf", "loadSnap $key parsed in ${(System.nanoTime() - t0) / 1_000_000.0} ms (${raw.length} chars)")
        synchronized(snapMemo) { snapMemo[key] = raw to parsed }
        return parsed
    }
    private fun parseSnap(raw: String): Triple<List<Session>, List<Project>, String?>? = runCatching {
        val o = JSONObject(raw)
        fun JSONObject.s(k: String) = if (isNull(k)) null else optString(k)
        val sa = o.getJSONArray("sessions"); val pa = o.getJSONArray("projects")
        Triple((0 until sa.length()).map { sa.getJSONObject(it) }.map { Session(it.getString("id"), it.s("title"), it.s("preview"),
                if (it.isNull("la")) null else it.getDouble("la"), it.optInt("n"), it.s("src")) },
            (0 until pa.length()).map { pa.getJSONObject(it) }.map { x -> Project(x.getString("id"), x.getString("name"), x.s("path"), x.optBoolean("home"),
                x.optBoolean("auto"), x.optBoolean("arch"), x.getJSONArray("ids").let { a -> (0 until a.length()).map { a.getString(it) } }, x.s("cwd")) },
            o.optString("active").ifBlank { null })
    }.getOrNull()

    /** One host+profile's sessions and projects, cached under hostId|profile; that host's own API and gateway are used. */
    fun loadOther(hostId: String, p: String) = scope.launch {
        val k = hostId + "|" + p
        runCatching {
            val prev = otherData[k]
            val (ss, pj) = kotlinx.coroutines.coroutineScope {
                val api = hub.apiFor(hostId, p); val g = hub.conn.gatewayFor(hostId, p)
                val a = async { api.sessions() }
                val b = async { fetchProjects(g, prev?.let { it.third to it.second.filter { x -> x.archived }.map { x -> x.id }.toSet() }) }
                a.await() to b.await()
            }
            otherData = otherData + (k to Triple(ss, pj.first, pj.second)); saveSnap(p, ss, pj.first, pj.second, hostId)
            otherFailed.remove(k)
        }.onFailure { e ->
            platform.log("HermesRpc", "loadOther $hostId $p: $e")
            // The last loaded lists stay; the failure is kept per host+profile so the UI can mark them stale.
            val msg = e.message ?: e.javaClass.simpleName
            otherFailed[k] = msg; hub.error = "$hostId $p: $msg (showing the last loaded list)"
        }
    }

    /** Make [p] the current profile without leaving the session page; its cached lists show at once. */
    /** Legacy: opens a fresh chat on profile [p] of the active host. The global profile is not changed. */
    fun enterProfile(p: String, hostId: String = hub.activeHostId()) { hub.openSession(hostId, p, null) }

    /** [prev] = (active id, archived ids) kept when projects.list fails; null = nothing known yet. */
    suspend fun fetchProjects(g: GatewayWs, prev: Pair<String?, Set<String>>? = null): Pair<List<Project>, String?> {
        var active: String? = prev?.first
        val listCall = kotlinx.coroutines.coroutineScope {
            val l = async { runCatching { g.call("projects.list", JSONObject()) }.onFailure { platform.log("HermesRpc", "projects.list: $it") }.getOrNull() }
            val t = async { g.call("projects.tree", JSONObject().put("preview_limit", 1).put("session_limit", 2000)) }
            l.await() to t.await()
        }
        val archivedIds = listCall.first?.let { r ->
            active = r.str("active_id").ifBlank { null }
            val a = r.optJSONArray("projects") ?: JSONArray()
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { it.optBoolean("archived") }.map { it.optString("id") }.toSet()
        } ?: prev?.second ?: emptySet()
        val tree = listCall.second
        val nodes = tree.optJSONArray("projects") ?: JSONArray()
        // Auto projects (folder-derived groups, gone when their sessions leave) are off: their sessions show as unfiled.
        val list = (0 until nodes.length()).mapNotNull { nodes.optJSONObject(it) }.filter { !it.optBoolean("isAuto") }.map { n ->
            val ids = n.optJSONArray("sessionIds")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
            val home = n.optBoolean("isNoProject")
            val homeCwd = if (home) n.optJSONArray("previewSessions")?.optJSONObject(0)?.str("cwd")?.ifBlank { null } else null
            Project(n.optString("id"), n.optString("label"), n.str("path").ifBlank { null }, home, n.optBoolean("isAuto"),
                n.optString("id") in archivedIds, ids, homeCwd)
        }
        return list to active
    }

    /** New chat whose working folder is the project's folder (so it lands in that project). */
    fun newChatIn(p: Project?, hostId: String = hub.activeHostId(), prof: String = hub.lastProfile()) {
        // null = "uncategorised": the Home project (no project), never the current/default one.
        val t = p ?: hub.projectsOf(hostId, prof).find { it.isHome }
        newChatNone = p == null && t == null
        newChatCwd = t?.path ?: t?.homeCwd; hub.msg.newChat(hostId, prof, t?.id)
    }

    /** Reloads the host+profile an action touched; the shown list is reloaded too when it is that pair. */
    private fun refreshAffected(hostId: String, prof: String) {
        hub.refreshHost(hostId)
        if (hostId == hub.activeHostId() && prof == hub.lastProfile()) hub.conn.refreshSessions()
    }

    /** Re-home a stored session into a project by switching its working folder (what the desktop does). */
    fun moveToProject(s: Session, p: Project, hostId: String = hub.activeHostId(), prof: String = hub.lastProfile()) = scope.launch {
        val cwd = p.path ?: p.homeCwd ?: hub.pc.pcHomeOf(hostId)
        if (cwd == null) { hub.error = s(Str.move_no_folder); return@launch }
        try {
            if (!moveOne(s, cwd, hostId, prof)) { hub.error = s(Str.move_busy); return@launch }
            hub.status = s(Str.moved_to, p.name); refreshAffected(hostId, prof)
        } catch (e: Exception) { hub.conn.fail(e) }
    }

    /** Move several sessions of the current profile into [p] (busy ones are skipped). */
    fun moveManyToProject(list: List<Session>, p: Project, hostId: String = hub.activeHostId(), prof: String = hub.lastProfile()) = scope.launch {
        val cwd = p.path ?: p.homeCwd ?: hub.pc.pcHomeOf(hostId)
        if (cwd == null) { hub.error = s(Str.move_no_folder); return@launch }
        // Sessions move in parallel (at most 4 at once); each is busy-checked on its own.
        val sem = Semaphore(4); val errs = java.util.concurrent.ConcurrentLinkedQueue<Exception>()
        val moved = coroutineScope {
            list.map { x -> async { sem.withPermit { try { moveOne(x, cwd, hostId, prof) } catch (e: CancellationException) { throw e } catch (e: Exception) { errs.add(e); true } } } }.awaitAll()
        }
        val skipped = moved.count { !it }
        val err = errs.firstOrNull()
        if (err != null) hub.conn.fail(err) else if (skipped > 0) hub.error = s(Str.move_busy) else hub.status = s(Str.moved_to, p.name)
        refreshAffected(hostId, prof)
    }

    /** Deletes [ids] of one host+profile, at most 4 at a time over one ApiClient. Returns the failed ids with their error. */
    private suspend fun deleteIds(hostId: String, prof: String, ids: List<String>): Map<String, Exception> {
        val api = hub.apiFor(hostId, prof)
        val sem = Semaphore(4); val failed = java.util.concurrent.ConcurrentHashMap<String, Exception>()
        coroutineScope {
            ids.map { id -> async { sem.withPermit { try { api.delete(id) } catch (e: CancellationException) { throw e } catch (e: Exception) { failed[id] = e; Unit } } } }.awaitAll()
        }
        return failed
    }

    /** Drops the chats and tabs of [ids] that belong to this host+profile; starts a new chat if the open one went. */
    private fun dropLocal(hostId: String, prof: String, ids: Set<String>) {
        hub.chats.removeAll { it.profile == prof && it.hostId.ifEmpty { hub.activeHostId() } == hostId && it.id in ids }
        hub.tabs.removeAll { it.profile == prof && it.hostId.ifEmpty { hub.activeHostId() } == hostId && it.id in ids }
        val cur = hub.cur   // only the open chat of this host+profile counts
        if (cur.id in ids && cur.profile == prof && cur.hostId.ifEmpty { hub.activeHostId() } == hostId) hub.msg.newChat()
    }

    fun deleteMany(list: List<Session>, hostId: String = hub.activeHostId(), prof: String = hub.lastProfile()) = scope.launch {
        val ids = list.map { it.id }
        try {
            val failed = deleteIds(hostId, prof, ids)
            dropLocal(hostId, prof, ids.toSet() - failed.keys)
            if (failed.isNotEmpty()) { val e = failed.values.first(); hub.error = s(Str.delete_failed_n, failed.size, e.message ?: e.javaClass.simpleName) }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { hub.conn.fail(e) }
        refreshAffected(hostId, prof)
    }

    /** false = the session is busy and was not moved. */
    suspend fun moveOne(s: Session, cwd: String, hostId: String = hub.activeHostId(), prof: String = hub.lastProfile()): Boolean {
        run {
            val g = hub.conn.gatewayFor(hostId, prof)
            val snap = g.call("session.resume", JSONObject().put("session_id", s.id).put("omit_messages", true))
            fun params(rev: Int, gen: Int) = JSONObject().put("session_id", snap.getString("session_id")).put("request_id", UUID.randomUUID().toString())
                .put("expected_revision", rev).put("expected_generation", gen).put("operation", "workspace").put("payload", JSONObject().put("cwd", cwd))
            try { g.call("session.mutate", params(snap.optInt("revision"), snap.optInt("execution_generation"))) }
            catch (e: ApiException) {
                if (e.message == "session_busy") return false
                val again = g.call("session.resume", JSONObject().put("session_id", s.id).put("omit_messages", true))
                g.call("session.mutate", params(again.optInt("revision"), again.optInt("execution_generation")))
            }
            hub.chats.find { it.profile == prof && it.hostId.ifEmpty { hub.activeHostId() } == hostId && it.id == s.id }?.liveId = null
        }
        return true
    }

    /** New project whose folder doesn't exist on the PC yet: ask before creating it. Carries the host+profile that asked. */
    data class MissingFolder(val name: String, val path: String, val hostId: String, val prof: String)
    var missingFolder by mutableStateOf<MissingFolder?>(null)

    /** Context / compression settings shared by every profile; the phone shows only what the PC reports back. */
    var ctxSettings by mutableStateOf<JSONObject?>(null)
    var ctxBusy by mutableStateOf(false)
    var ctxError by mutableStateOf<String?>(null)
    fun loadCtxSettings(values: JSONObject? = null) = scope.launch {
        ctxBusy = true; ctxError = null
        try {
            val o = withContext(Dispatchers.IO) {
                val key = hub.relayKeyOf() ?: throw ApiException(s(Str.err_set_key))
                val b = okhttp3.Request.Builder().url(hub.relayBaseOf().trimEnd('/') + "/config/context").header("Authorization", "Bearer $key")
                if (values != null) b.post(values.toString().toRequestBody("application/json".toMediaType()))
                hub.relayHttp.newCall(b.build()).execute().use { r ->
                    val j = runCatching { JSONObject(r.body!!.string()) }.getOrDefault(JSONObject())
                    if (!r.isSuccessful) throw ApiException(j.optString("error").ifBlank { "HTTP ${r.code}" })
                    j
                }
            }
            ctxSettings = o.optJSONObject("settings") ?: JSONObject()
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { ctxError = e.message ?: e.javaClass.simpleName } finally { ctxBusy = false }
    }

    /** Model defaults shared by every profile (main / delegation / auxiliary.<task>); shows only what the PC reports. */
    var modelSettings by mutableStateOf<JSONObject?>(null)
    var modelBusy by mutableStateOf(false)
    var modelError by mutableStateOf<String?>(null)
    fun loadModelSettings(models: JSONObject? = null, profile: String = hub.lastProfile(), all: Boolean = false, hostId: String = hub.activeHostId()) = scope.launch {
        modelBusy = true; modelError = null
        try {
            val o = withContext(Dispatchers.IO) {
                val key = hub.relayKeyOf(hostId) ?: throw ApiException(s(Str.err_set_key))
                val b = RelayClient.authed(hub.relayBaseOf(hostId).trimEnd('/') + "/config/models?profile=" + java.net.URLEncoder.encode(profile.ifBlank { "default" }, "UTF-8"), key)
                if (models != null) b.post((if (all) JSONObject(models.toString()).put("all_profiles", true) else models).toString().toRequestBody("application/json".toMediaType()))
                hub.relayHttp.newCall(b.build()).execute().use { r ->
                    val j = runCatching { JSONObject(r.body!!.string()) }.getOrDefault(JSONObject())
                    if (!r.isSuccessful) throw ApiException(j.optString("error").ifBlank { "HTTP ${r.code}" })
                    j
                }
            }
            modelSettings = o.optJSONObject("settings") ?: JSONObject()
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { modelError = e.message ?: e.javaClass.simpleName } finally { modelBusy = false }
    }

    /** Advanced sub-agent settings (delegation.*), shared by every profile: GET/POST the relay's /config/delegation. */
    var delegSettings by mutableStateOf<JSONObject?>(null)
    var delegBusy by mutableStateOf(false)
    var delegError by mutableStateOf<String?>(null)
    fun loadDelegSettings(deleg: JSONObject? = null, hostId: String = hub.activeHostId()) = scope.launch {
        delegBusy = true; delegError = null
        try {
            val o = withContext(Dispatchers.IO) {
                val key = hub.relayKeyOf(hostId) ?: throw ApiException(s(Str.err_set_key))
                val b = RelayClient.authed(hub.relayBaseOf(hostId).trimEnd('/') + "/config/delegation", key)
                if (deleg != null) b.post(deleg.toString().toRequestBody("application/json".toMediaType()))
                hub.relayHttp.newCall(b.build()).execute().use { r ->
                    val j = runCatching { JSONObject(r.body!!.string()) }.getOrDefault(JSONObject())
                    if (!r.isSuccessful) throw ApiException(j.optString("error").ifBlank { "HTTP ${r.code}" })
                    j
                }
            }
            delegSettings = o.optJSONObject("settings") ?: JSONObject()
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { delegError = e.message ?: e.javaClass.simpleName } finally { delegBusy = false }
    }

    /** Advanced sub-agent routing (mode, model routes, profile routes) of one profile: GET/POST the relay's /config/delegation/advanced. */
    var advDeleg by mutableStateOf<JSONObject?>(null)
    var advBusy by mutableStateOf(false)
    var advError by mutableStateOf<String?>(null)
    fun loadAdvDeleg(profile: String, body: JSONObject? = null, hostId: String = hub.activeHostId()) = scope.launch {
        advBusy = true; advError = null
        try {
            val o = withContext(Dispatchers.IO) {
                val key = hub.relayKeyOf(hostId) ?: throw ApiException(s(Str.err_set_key))
                val url = hub.relayBaseOf(hostId).trimEnd('/') + "/config/delegation/advanced?profile=" + java.net.URLEncoder.encode(profile, "UTF-8")
                val b = RelayClient.authed(url, key)
                if (body != null) b.post(body.toString().toRequestBody("application/json".toMediaType()))
                hub.relayHttp.newCall(b.build()).execute().use { r ->
                    val j = runCatching { JSONObject(r.body!!.string()) }.getOrDefault(JSONObject())
                    if (!r.isSuccessful) throw ApiException(j.optString("error").ifBlank { "HTTP ${r.code}" })
                    j
                }
            }
            advDeleg = o
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { advError = e.message ?: e.javaClass.simpleName } finally { advBusy = false }
    }

    /** Phone push (ntfy) settings on the PC relay: GET/POST /config/push and POST /config/push/test. The phone store is the source; the relay gets a copy. */
    var pushCfg by mutableStateOf<JSONObject?>(null)
    var pushBusy by mutableStateOf(false)
    var pushError by mutableStateOf<String?>(null)
    /** HTTP status the ntfy server answered to the last test push. */
    var pushTestResult by mutableStateOf<Int?>(null)
    private val pushMutex = Mutex()

    /** What the relay should hold. The topic is sent blank while push is off, because the relay sends nothing without a topic. */
    fun pushBody(): JSONObject {
        val ev = JSONObject()
        Store.PUSH_KINDS.forEach { ev.put(it, store.pushKindOn(it)) }
        return JSONObject().put("ntfy_url", store.pushUrl)
            .put("ntfy_topic", if (store.pushEnabled) store.pushTopic else "")
            .put("events", ev)
    }

    private fun pushDiffers(cur: JSONObject, want: JSONObject): Boolean {
        if (cur.optString("ntfy_url") != want.optString("ntfy_url") || cur.optString("ntfy_topic") != want.optString("ntfy_topic")) return true
        val ce = cur.optJSONObject("events"); val we = want.optJSONObject("events")
        return Store.PUSH_KINDS.any { (ce?.optBoolean(it, true) ?: true) != (we?.optBoolean(it, true) ?: true) }
    }

    private fun pushHttp(path: String, body: JSONObject?): JSONObject {
        val key = hub.relayKeyOf() ?: throw ApiException(s(Str.err_set_key))
        val b = okhttp3.Request.Builder().url(hub.relayBaseOf().trimEnd('/') + path).header("Authorization", "Bearer $key")
        if (body != null) b.post(body.toString().toRequestBody("application/json".toMediaType()))
        return hub.relayHttp.newCall(b.build()).execute().use { r ->
            val j = runCatching { JSONObject(r.body!!.string()) }.getOrDefault(JSONObject())
            if (!r.isSuccessful) throw ApiException(j.optString("error").ifBlank { "HTTP ${r.code}" })
            j
        }
    }

    /** Reads the relay's push settings. While this phone has no topic yet it adopts the relay's; otherwise it writes the phone's settings when they differ. */
    fun loadPush() = scope.launch {
        pushBusy = true; pushError = null
        try {
            val o = withContext(Dispatchers.IO) {
                pushMutex.withLock {
                    val cur = pushHttp("/config/push", null)
                    if (store.pushTopic.isBlank() && cur.optString("ntfy_topic").isNotBlank()) {
                        store.pushUrl = cur.optString("ntfy_url", store.pushUrl)
                        store.pushTopic = cur.optString("ntfy_topic")
                        store.pushEnabled = true
                        cur.optJSONObject("events")?.let { ev -> Store.PUSH_KINDS.forEach { k -> if (ev.has(k)) store.setPushKindOn(k, ev.optBoolean(k, true)) } }
                    }
                    val want = pushBody()
                    if (pushDiffers(cur, want)) pushHttp("/config/push", want) else cur
                }
            }
            pushCfg = o
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { pushError = e.message ?: e.javaClass.simpleName } finally { pushBusy = false }
    }

    /** Writes the phone's push settings (already saved in the phone store) to the relay. The body is taken at call time. */
    fun savePush() {
        val body = pushBody()
        scope.launch {
            pushBusy = true; pushError = null
            try {
                val o = withContext(Dispatchers.IO) { pushMutex.withLock { pushHttp("/config/push", body) } }
                pushCfg = o
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { pushError = e.message ?: e.javaClass.simpleName } finally { pushBusy = false }
        }
    }

    /** Syncs the settings, then asks the relay to send one test message to the topic now. */
    fun testPush() {
        val body = pushBody()
        scope.launch {
            pushBusy = true; pushError = null; pushTestResult = null
            try {
                val (cfg, code) = withContext(Dispatchers.IO) {
                    pushMutex.withLock {
                        val c = pushHttp("/config/push", body)
                        c to pushHttp("/config/push/test", null).optInt("status")
                    }
                }
                pushCfg = cfg; pushTestResult = code
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { pushError = e.message ?: e.javaClass.simpleName } finally { pushBusy = false }
        }
    }

    /** Per-session context window (used to max tokens) from session.stats (older gateways: session.usage); only sessions with a known max are listed. */
    var sessionCtx by mutableStateOf<Map<String, Pair<Long, Long>>>(emptyMap())
    /** lastActive each session had when its context was last fetched: unchanged sessions are not asked again (a refresh used to fire ~100 RPCs). */
    var lastCtxKey = ""
    /** Context numbers cached on disk: the first refresh after the app starts shows them at once and only asks about sessions that changed. */
    fun primeCtx(hostId: String, prof: String) {
        val key = hostId + "|" + prof
        if (lastCtxKey == key) return
        lastCtxKey = key; ctxStamp.clear()
        val m = mutableMapOf<String, Pair<Long, Long>>()
        runCatching {
            val o = JSONObject(store.ctxCache(hostId, prof) ?: return@runCatching)
            o.keys().forEach { id -> val a = o.getJSONArray(id); ctxStamp[id] = a.getDouble(2)
                if (a.getLong(1) > 0) m[id] = a.getLong(0) to a.getLong(1) }
        }
        sessionCtx = m
    }
    fun saveCtx(prof: String) = saveCtx(hub.activeHostId(), prof)
    fun saveCtx(hostId: String, prof: String) = runCatching {
        val o = JSONObject()
        ctxStamp.forEach { (id, st) -> val c = sessionCtx[id]; o.put(id, JSONArray().put(c?.first ?: 0).put(c?.second ?: 0).put(st)) }
        store.setCtxCache(hostId, prof, o.toString())
    }
    val ctxStamp = java.util.concurrent.ConcurrentHashMap<String, Double>()
    /** Context for the active host+profile only (hub.conn.sessions is that list); other pairs are ignored. */
    fun loadSessionCtx(hostId: String, prof: String) = scope.launch {
        if (hostId != hub.activeHostId() || !hub.isOnScreen(hostId, prof)) return@launch
        val all = hub.hostSessions["$hostId|$prof"].orEmpty()
        val ids = all.map { it.id }
        if (ids.isEmpty()) { sessionCtx = emptyMap(); return@launch }
        // hub.conn.sessions is the list of the active host+profile; cache, busy set and chats use that same pair.
        val g = runCatching { hub.conn.gatewayFor(hostId, prof) }.getOrNull() ?: return@launch
        val out = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>()
        out.putAll(sessionCtx.filterKeys { it in ids })
        val sem = Semaphore(4)
        // Probing makes a stored session live on the PC. Only probe when the live list is known, so the probe can be closed again.
        val liveNow = runCatching { g.call("session.active_list", JSONObject()).optJSONArray("sessions") }.getOrNull()
            ?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("session_key") }.toSet() }
        val busyNow = hub.busyIds(hostId, prof)
        val stale = all.withIndex().filter { (_, x) -> x.id in busyNow || ctxStamp[x.id] != (x.lastActive ?: 0.0) }
        val jobs = stale.map { (idx, x) -> val id = x.id; launch {
            sem.withPermit {
                // session.stats only knows live sessions; for stored ones resume (no messages) returns the same figures.
                fun pick(r: JSONObject?): Boolean {
                    val u = r?.optJSONObject("usage") ?: r ?: return false
                    val max = u.optLong("context_max", 0).takeIf { it > 0 } ?: u.optLong("context_length", 0)
                    if (max <= 0) return false
                    val used = u.optLong("context_used", -1).takeIf { it >= 0 } ?: u.optLong("context_tokens", 0)
                    out[id] = used.coerceAtLeast(0) to max; return true
                }
                val ok = pick(runCatching { g.call("session.stats", JSONObject().put("session_id", id)) }.getOrNull())
                if (!ok && idx < 30 && liveNow != null) {
                    val rr = runCatching { g.call("session.resume", JSONObject().put("session_id", id).put("omit_messages", true)) }
                        .onFailure { platform.log("HermesRpc", "ctx $id: $it") }.getOrNull()
                    pick(rr)
                    // The probe made this session live on the PC; close it again (unless someone really has it open), or it would show as active.
                    val lid = rr?.optString("session_id")?.ifBlank { null }
                    if (lid != null && id !in liveNow && hub.chats.none { it.id == id && it.profile == prof && it.hostId.ifEmpty { hostId } == hostId }) runCatching { g.call("session.close", JSONObject().put("session_id", lid)) }
                }
                ctxStamp[id] = x.lastActive ?: 0.0
                sessionCtx = out.toMap()
                out[id]?.let { (u, m) -> hub.chats.filter { it.profile == prof && it.id == id && it.hostId.ifEmpty { hostId } == hostId }.forEach { c -> c.ctxUsed = u; c.ctxMax = m } }
            }
        } }
        jobs.forEach { it.join() }
        saveCtx(hostId, prof)
    }

    /** Move-to-project targets: always lists home (unfiled) first, even when the tree has no usable home node yet. */
    fun moveTargets(hostId: String = hub.activeHostId()): List<Project> = moveTargets(hostId, hub.lastProfile())

    /** Move targets of one host+profile: the shown list when that pair is open, otherwise its cached list. */
    fun moveTargets(hostId: String, prof: String): List<Project> {
        val all = if (hostId == hub.activeHostId() && prof == hub.lastProfile()) projects else cachedFor(hostId, prof)?.second.orEmpty()
        val l = all.filter { !it.archived }
        val h = l.find { it.isHome }
        val home = (h ?: Project("__home", "home", null, true, false, false, emptyList())).let { it.copy(homeCwd = it.homeCwd ?: hub.pc.pcHomeOf(hostId)) }
        return listOf(home) + l.filter { !it.isHome }
    }

    /** Point a project at another folder: attach it as the primary path and detach the old one. */
    fun changeProjectFolder(p: Project, folder: String, hostId: String = hub.activeHostId(), prof: String = hub.lastProfile()) = scope.launch {
        try {
            val f = folder.trim()
            hub.conn.gatewayFor(hostId, prof).call("projects.add_folder", JSONObject().put("id", p.id).put("path", f).put("is_primary", true))
            val old = p.path
            if (old != null && old != f) runCatching { hub.conn.gatewayFor(hostId, prof).call("projects.remove_folder", JSONObject().put("id", p.id).put("path", old)) }
            hub.status = s(Str.pf_folder_changed, p.name); refreshAffected(hostId, prof)
        } catch (e: Exception) { hub.conn.fail(e) }
    }

    fun createProject(name: String, folder: String, mkdir: Boolean = false, hostId: String = hub.activeHostId(), prof: String = hub.lastProfile()) = scope.launch {
        try {
            val f = folder.trim()
            if (mkdir) hub.pc.fsCall("mkdir", f, hostId = hostId)
            else {
                val st = runCatching { hub.pc.fsCall("stat", f, hostId = hostId) }.getOrNull()   // older relay without /fs: skip the check
                if (st != null && !st.optBoolean("exists")) { missingFolder = MissingFolder(name, f, hostId, prof); return@launch }
                if (st != null && !st.optBoolean("dir")) throw ApiException(s(Str.not_a_folder, f))
            }
            hub.conn.gatewayFor(hostId, prof).call("projects.create", JSONObject().put("name", name.trim()).put("folders", JSONArray().put(f)).put("primary_path", f))
            refreshAffected(hostId, prof)
        } catch (e: Exception) { hub.conn.fail(e) }
    }
    fun archiveProject(p: Project, restore: Boolean = false, hostId: String = hub.activeHostId(), prof: String = hub.lastProfile()) = scope.launch {
        try { hub.conn.gatewayFor(hostId, prof).call("projects.archive", JSONObject().put("id", p.id).put("restore", restore)); refreshAffected(hostId, prof) } catch (e: Exception) { hub.conn.fail(e) }
    }
    /** Deletes the project grouping; with [deleteFolder] also its folder on the PC (via the relay, with guards). */
    fun deleteProject(p: Project, deleteFolder: Boolean = false, deleteSessions: Boolean = false, hostId: String = hub.activeHostId(), prof: String = hub.lastProfile()) = scope.launch {
        try {
            if (deleteSessions) {
                val ids = p.sessionIds.toSet()
                val failed = deleteIds(hostId, prof, ids.toList())
                dropLocal(hostId, prof, ids - failed.keys)
                if (failed.isNotEmpty()) { val e = failed.values.first(); hub.error = s(Str.delete_failed_n, failed.size, e.message ?: e.javaClass.simpleName) }
            }
            if (deleteFolder && p.path != null) {
                // Keep list = paths of the same host+profile's other projects; the relay will not remove those folders.
                val keep = fetchProjects(hub.conn.gatewayFor(hostId, prof)).first.filter { it.id != p.id && !it.isHome }.mapNotNull { it.path }
                hub.pc.fsCall("rmdir", p.path!!, keep, hostId = hostId)
            }
            hub.conn.gatewayFor(hostId, prof).call("projects.delete", JSONObject().put("id", p.id)); refreshAffected(hostId, prof)
        } catch (e: Exception) { hub.conn.fail(e); refreshAffected(hostId, prof) }
    }
    fun setActiveProject(p: Project?, hostId: String = hub.activeHostId(), prof: String = hub.lastProfile()) = scope.launch {
        val id = p?.takeUnless { it.isHome }?.id
        try {
            hub.conn.gatewayFor(hostId, prof).call("projects.set_active", if (id == null) JSONObject() else JSONObject().put("id", id))
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { hub.error = s(Str.set_active_failed, e.message ?: e.javaClass.simpleName); return@launch }
        // Only a confirmed change is shown. The shown value is for the current host+profile; others go to their cache entry.
        if (hostId == hub.activeHostId() && prof == hub.lastProfile()) { activeProject = id }
        else { val k = hostId + "|" + prof; otherData[k]?.let { otherData = otherData + (k to Triple(it.first, it.second, id)) } }
    }

}
