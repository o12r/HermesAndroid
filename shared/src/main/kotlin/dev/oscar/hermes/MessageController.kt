package dev.oscar.hermes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
class MessageController(val hub: ChatController) {
    val store get() = hub.store
    val scope get() = hub.scope
    val platform get() = hub.platform
    val main get() = hub.main
    fun s(key: String, vararg a: Any): String = hub.s(key, *a)

    var lastSent: Pair<String, List<Attachment>>? = null

    // Transcript cache bounds (per chat): newest messages, chars per text, steps per reply.
    private val TX_MSGS = 40
    private val TX_CHARS = 4000
    private val TX_STEPS = 8
    private val TX_STEP_CHARS = 300
    private val TX_MAX_BYTES = 200_000

    fun localCommands(): List<Pair<String, String>> = SLASH_COMMANDS.map { (c, id) -> c to s(id) }
    fun helpText() = s(Str.help_header) + "\n" + localCommands().joinToString("\n") { "${it.first} — ${it.second}" } + "\n\n" + s(Str.help_footer)
    fun commandList(): List<Pair<String, String>> {
        val names = (localCommands() + hub.proj.serverCommands).map { it.first }.toSet()
        return localCommands() + hub.proj.serverCommands + hub.proj.skills.filter { "/" + it.name !in names }.map { "/" + it.name to it.description }
    }
    fun note(text: String) { hub.messages.add(UiMsg("system", text)) }
    /** Note into chat [c] (not necessarily the open one). */
    private fun noteIn(c: Chat, text: String) { c.messages.add(UiMsg("system", text)) }
    /** Per-chat reload generation: every reload bumps it, so an older-batch fetch started before a reload is dropped. */
    private val reloadGens = java.util.IdentityHashMap<Chat, Int>()
    private fun reloadGenOf(c: Chat): Int = synchronized(reloadGens) { reloadGens[c] ?: 0 }
    private fun bumpReloadGen(c: Chat) = synchronized(reloadGens) { reloadGens[c] = (reloadGens[c] ?: 0) + 1 }

    /** Share this device's reply stats with the PC relay (best effort). */
    fun pushReplyStats(sid: String, hostId: String = hub.activeHostId()) = scope.launch(kotlinx.coroutines.Dispatchers.IO) {
        runCatching { hub.relayFor(hostId).json("POST", "/stats", JSONObject().put("session", sid).put("stats", store.replyStatsJson(sid)).toString()) }
    }
    /** Pull stats other devices measured and push ours the relay lacks. Blocking: call from IO. */
    fun syncReplyStats(sid: String, hostId: String = hub.activeHostId()) {
        runCatching {
            val remote = JSONObject(hub.relayFor(hostId).json("GET", "/stats?session=" + java.net.URLEncoder.encode(sid, "UTF-8"), null) ?: return)
            val mine = store.replyStatsJson(sid)
            store.mergeReplyStats(sid, remote)
            if (mine.keys().asSequence().any { !remote.has(it) }) hub.relayFor(hostId).json("POST", "/stats", JSONObject().put("session", sid).put("stats", mine).toString())
        }
    }
    /** From a notification tap: open [id] of [prof] on [hostId] (null = active host). The global profile is not changed. */
    fun openFromNotification(hostId: String?, prof: String?, id: String) {
        val h = hostId?.takeIf { hub.conn.registry.host(it) != null } ?: hub.activeHostId()
        hub.openSession(h, prof ?: hub.defaultProfileOf(h), id)
        hub.refreshHost(h)
    }

    /** Opens a stored session of [prof] on [hostId] (the active host and profile by default). */
    fun open(s: Session, hostId: String = hub.activeHostId(), prof: String = hub.defaultProfileOf(hostId)) {
        val c = hub.chatFor(hostId, prof, s.id, s.title)
        if (s.title != null) c.title = s.title
        c.projectId = hub.proj.projects.find { s.id in it.sessionIds }?.id ?: c.projectId
        hub.cur = c; hub.addTab(c); hub.activePage = null; hub.seen()
        hub.setLastOpened(hostId, prof, c.projectId)
        if (c.ctxMax <= 0) hub.proj.sessionCtx[s.id]?.let { (u, m) -> c.ctxUsed = u; c.ctxMax = m }  // instant figure from the list, refined below
        showCached(c)
        openChat(c)
    }

    /** Opens [c]'s transcript and its live session together. The REST first page is shown as soon as it arrives; the gateway
     *  attach (session.resume, may wait up to the connect timeout) runs in parallel and then settles c.streaming, which decides
     *  whether a live transcript is kept or reloaded. Timings go to the "perf" log. */
    fun openChat(c: Chat): Job = scope.launch {
        val t0 = platform.elapsedMs()
        perf("attach start", t0)
        val turnStamp = c.turnStartAt   // a turn starting from here on is seen by the check after attach
        // A chat already streaming with its transcript loaded keeps its live text (the same case reloadOnOpen keeps).
        val early = !(c.streaming && c.loaded)
        val page = if (early) launch { loadMessagesInto(c); if (c.loaded) perf("messages shown", t0) } else null
        // Subscribe right away so Hermes's questions, approvals and replies from a turn started elsewhere show up live.
        val attach = launch {
            runCatching { val g = hub.conn.gatewayFor(c.hostId, c.profile); hub.conn.ensureLive(g, c) }.onFailure { if (hub.cur === c) hub.conn.fail(it) }
            perf("gateway ready", t0)
        }
        attach.join()
        launch { hub.loadChatCtx(c) }   // needs the live id the attach has just set
        page?.join()
        // After attach (it settles c.streaming): a chat still really streaming keeps its live transcript, otherwise the stored one is loaded.
        // A turn that started during the open and already finished never reached the loaded transcript: reload it.
        val missed = c.turnStartAt != turnStamp
        if (!early) hub.reloadOnOpen(c, "list")
        else if (c.loaded) { if (c.streaming) hub.engine.deferReload(c) else if (missed) hub.reloadOnOpen(c, "turn-during-open") }   // still running: reload when it completes
        else if (!c.streaming) hub.reloadOnOpen(c, "list")
    }

    private fun perf(what: String, t0: Long) = platform.log("perf", "open $what ${platform.elapsedMs() - t0} ms")

    /** Before the network answers: an empty chat shows its cached transcript; the next fetch replaces it. */
    fun showCached(c: Chat) {
        val sid = c.id ?: return
        if (c.loaded || c.messages.isNotEmpty()) return
        val raw = store.transcriptCache(c.hostId, c.profile, sid) ?: return
        val a = runCatching { JSONArray(raw) }.getOrNull() ?: return
        val ui = (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val steps = o.optJSONArray("s")?.let { s -> (0 until s.length()).mapNotNull { j ->
                s.optJSONObject(j)?.let { so -> Step(kind = so.optString("k"), name = so.optString("n"), detail = so.optString("d"),
                    output = if (so.has("o")) so.getString("o") else null, toolId = if (so.has("id")) so.getString("id") else null,
                    clarify = so.optJSONArray("c")?.let { ca -> (0 until ca.length()).mapNotNull { x -> ca.optJSONObject(x)?.let { ClarifyAns(it.optString("q"), if (it.has("a")) it.getString("a") else null) } } }) }
            } } ?: emptyList()
            UiMsg(role = o.optString("r"), text = o.optString("t"), id = if (o.has("i")) o.getInt("i") else null, steps = steps,
                ts = o.optLong("ts"), raw = if (o.has("raw")) o.getString("raw") else null,
                tokIn = if (o.has("ti")) o.getLong("ti") else null, tokOut = if (o.has("to")) o.getLong("to") else null,
                prefillTps = if (o.has("pt")) o.getDouble("pt").toFloat() else null,
                genTps = if (o.has("gt")) o.getDouble("gt").toFloat() else null)
        }
        if (ui.isEmpty() || c.messages.isNotEmpty()) return
        c.messages.addAll(ui)
        platform.log("chatSync", "cache hostId=${c.hostId} session=$sid profile=${c.profile} msgs=${ui.size}")
    }

    /** Keeps the newest user/assistant turns of [c] (no notes, cards or files), so the next open can show them at once. */
    private fun saveTranscript(c: Chat, sid: String) {
        val a = JSONArray()
        for (m in c.messages.filter { (it.role == "user" || it.role == "assistant") && !it.failed }.takeLast(TX_MSGS)) {
            val o = JSONObject().put("r", m.role).put("t", m.text.take(TX_CHARS)).put("ts", m.ts)
            m.id?.let { o.put("i", it) }
            m.raw?.let { o.put("raw", it.take(TX_CHARS)) }
            m.tokIn?.let { o.put("ti", it) }; m.tokOut?.let { o.put("to", it) }
            m.prefillTps?.let { o.put("pt", it.toDouble()) }; m.genTps?.let { o.put("gt", it.toDouble()) }
            if (m.steps.isNotEmpty()) o.put("s", JSONArray(m.steps.take(TX_STEPS).map { st ->
                JSONObject().put("k", st.kind).put("n", st.name).put("d", st.detail.take(TX_STEP_CHARS)).also { so ->
                    st.output?.let { so.put("o", it.take(TX_STEP_CHARS)) }; st.toolId?.let { so.put("id", it) }
                    st.clarify?.let { cl -> so.put("c", JSONArray(cl.map { x -> JSONObject().put("q", x.question).also { xo -> x.answer?.let { a -> xo.put("a", a) } } })) } } }))
            a.put(o)
        }
        val json = a.toString()
        if (json.length <= TX_MAX_BYTES) store.setTranscriptCache(c.hostId, c.profile, sid, json)
    }

    /** Reply stats measured on other devices, applied to the replies on screen (main thread). */
    private fun restyleStats(c: Chat, sid: String) {
        if (c.id != sid || c.streaming) return
        for (i in c.messages.indices) {
            val m = c.messages[i]
            if (m.role != "assistant") continue
            val st = store.replyStat(sid, m.text) ?: continue
            if (m.tokIn == st[0]?.toLong() && m.tokOut == st[1]?.toLong() && m.prefillTps == st[2] && m.genTps == st[3]) continue
            c.messages[i] = m.copy(tokIn = st[0]?.toLong(), tokOut = st[1]?.toLong(), prefillTps = st[2], genTps = st[3])
        }
    }

    /** Fill in stored row ids (needed for edit/branch) after a turn, keeping local notes. */
    suspend fun refreshIds(c: Chat = hub.cur) {
        val id = c.id ?: return
        // The loaded list is only the newest turns: fetch the same tail and align it from the end.
        val stored = runCatching { hub.apiFor(c.hostId, c.profile).messagesPage(id, turns = c.loadedTurns + 2).msgs }.getOrNull() ?: return
        val messages = c.messages
        var j = stored.size - 1
        for (i in messages.indices.reversed()) {
            val m = messages[i]
            if (m.failed || (m.role != "user" && m.role != "assistant")) continue
            while (j >= 0 && stored[j].role != m.role) j--
            if (j < 0) break
            if (m.id == null) messages[i] = m.copy(id = stored[j].id)
            j--
        }
    }

    /** Revision-fenced session.mutate for chat [c] (default: the open chat), via c's own host and profile gateway. */
    suspend fun mutate(operation: String, payload: JSONObject, c: Chat = hub.cur): JSONObject {
        val g = hub.conn.gatewayFor(c.hostId, c.profile); val sid = hub.conn.ensureLive(g, c)
        fun params() = JSONObject().put("session_id", sid).put("request_id", UUID.randomUUID().toString())
            .put("expected_revision", c.revision).put("expected_generation", c.generation).put("operation", operation).put("payload", payload)
        return try { g.call("session.mutate", params()) } catch (e: ApiException) {
            if (e.message != "revision_conflict" && e.message != "stale_generation") throw e
            val snap = g.call("session.resume", JSONObject().put("session_id", sid).put("omit_messages", true))
            c.revision = snap.optInt("revision", c.revision); c.generation = snap.optInt("execution_generation", c.generation)
            g.call("session.mutate", params())
        }.also { r -> if (r.has("revision")) c.revision = r.optInt("revision", c.revision) }
    }

    /** Replace a sent user message: rewind to it (drops it and everything after), then send the new text. */
    fun editMessage(m: UiMsg, newText: String, c: Chat = hub.cur) {
        val target = m.id ?: return
        if (c.streaming || newText.isBlank()) return
        scope.launch {
            try {
                mutate("rewind", JSONObject().put("target_message_id", target), c)
                val idx = c.messages.indexOfFirst { it.id == target }
                if (idx >= 0) while (c.messages.size > idx) c.messages.removeAt(c.messages.lastIndex)
                sendMessage(newText, emptyList(), c)
            } catch (e: Exception) { hub.conn.fail(e) }
        }
    }

    /** New session with the conversation up to and including [m]; opens it. */
    fun branchFrom(m: UiMsg, c: Chat = hub.cur) {
        val through = m.id ?: return
        scope.launch {
            try {
                val r = mutate("branch", JSONObject().put("through_message_id", through), c)
                val newId = r.optString("branched_session_id").ifBlank { r.optString("session_id") }
                hub.conn.refreshSessions().join()
                val s = hub.conn.sessions.find { it.id == newId } ?: Session(newId, r.optString("title").ifBlank { null }, null, null, 0, "local")
                open(s)
            } catch (e: Exception) { hub.conn.fail(e) }
        }
    }
    /** New chat on [hostId] and [prof] (blank = the last opened chat's host/profile, else the active host and its first profile).
     *  [projectId] puts it in that project of the target host+profile. The chat is created on that host+profile, never a global one. */
    fun newChat(hostId: String = "", prof: String = "", projectId: String? = null) {
        val last = hub.lastOpened()
        val h = hostId.takeIf { hub.conn.registry.host(it) != null } ?: last?.first ?: hub.activeHostId()
        val p = prof.ifBlank { if (last != null && last.first == h) last.second else hub.profilesOf(h).firstOrNull() ?: "default" }
        val project = if (projectId != null) hub.projectsOf(h, p).find { it.id == projectId }
            else hub.proj.newChatCwd?.let { cwd -> hub.proj.projects.find { it.path == cwd || it.homeCwd == cwd } } ?: (if (hub.proj.newChatNone) null else hub.proj.fabProject)
        val c = hub.chatFor(h, p, null)   // id null = always a new chat; registers it in chats
        c.newCwd = hub.proj.newChatCwd ?: project?.let { pr -> pr.path ?: pr.homeCwd }
        c.projectId = project?.id
        hub.cur = c; hub.addTab(c)
        hub.setLastOpened(h, p, c.projectId)
        hub.proj.newChatCwd = null; hub.proj.newChatNone = false; c.attachments.clear(); hub.activePage = null
    }

    suspend fun loadMessages(id: String) { if (hub.cur.id == id) loadMessagesInto(hub.cur) }

    /** Reload [c]'s stored transcript; keeps unsent (failed) messages at the end. */
    /** "MEDIA:<path>" in an agent reply: have the relay copy that PC file to the phone Inbox (once per session+path); it then shows in the chat. */
    /** Live replies pass no anchor: the card is placed at completion time (ms, same unit as UiMsg.ts), i.e. after the whole turn. */
    fun sendMedia(c: Chat, text: String, sid: String? = c.id, anchor: Long = System.currentTimeMillis()) {
        if (!text.contains("MEDIA:")) return
        for (path in Internal.mediaPaths(text)) {
            val key = "${sid.orEmpty()}|$path"
            if (store.mediaDone(key)) continue
            store.markMedia(key)
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { hub.relayFor(c.hostId).json("POST", "/outbox/send", JSONObject().put("path", path).put("session", sid.orEmpty()).put("ts", anchor).toString()) }
                    .onFailure { store.unmarkMedia(key) }
                    .onSuccess { if (it == null) store.unmarkMedia(key) }
            }
        }
    }

    suspend fun loadMessagesInto(c: Chat) {
        val id = c.id ?: return
        bumpReloadGen(c)
        try {
            // Newest turns only. A reload keeps every turn already loaded (and any older batch the user scrolled to):
            // the window is widened by the turns that finished since the last load.
            val known = c.messages.lastOrNull { it.role == "user" && it.id != null }?.id
            var page = hub.apiFor(c.hostId, c.profile).messagesPage(id, turns = if (c.loadedTurns > 0) c.loadedTurns + 2 else historyTurns())
            if (c.loadedTurns > 0 && known != null) {
                val fresh = page.msgs.count { it.role == "user" && (it.id ?: 0) > known }
                if (fresh > 2) page = hub.apiFor(c.hostId, c.profile).messagesPage(id, turns = c.loadedTurns + fresh)
            }
            val m = page.msgs
            // History: a server assistant ts can be the turn start, so the card goes after the whole turn, i.e. just before the
            // next user message: anchor = max(reply ts, next user ts - 2), card ts = anchor + 1 (placeByTime: before the first item with a larger ts).
            // With no next user message (last turn) the card goes right after the reply.
            m.forEachIndexed { i, r ->
                if (r.role != "assistant") return@forEachIndexed
                val nextUser = m.drop(i + 1).firstOrNull { it.role == "user" && it.ts > 0 }?.ts ?: 0L
                val anchor = if (nextUser > 0 && r.ts > 0) maxOf(r.ts, nextUser - 2) else r.ts
                sendMedia(c, r.content, id, anchor)
            }
            // A turn is live: its streamed reply is in c.messages and the clear below would wipe it. Reload when the turn completes.
            if (c.streaming) { hub.engine.deferReload(c); return }
            val failed = c.messages.filter { it.failed }
            val cards = c.messages.filter { it.task != null }   // sub-agent / background / process cards are not in the server history
            c.messages.clear(); c.messages.addAll(m.mapNotNull { r ->
                (Internal.clean(r.role, r.content) ?: if (r.steps.isNotEmpty() || (r.role == "assistant" && r.content.contains("MEDIA:"))) "" else null)?.let { t -> val st = if (r.role == "assistant") store.replyStat(id, t) else null
                    UiMsg(r.role, t, id = r.id, steps = r.steps, ts = r.ts, raw = if (r.role == "assistant") r.content else null, tokIn = st?.get(0)?.toLong(), tokOut = st?.get(1)?.toLong(), prefillTps = st?.get(2), genTps = st?.get(3)) } })
            val files = store.sessionFiles(id)
            // Files older than the loaded window belong to older turns: placeByTime would stack them above the first message.
            val winStart = if (page.hasOlder) c.messages.firstOrNull { it.ts > 0 }?.ts ?: 0L else 0L
            files.filter { (n, _, _) -> !Internal.mediaNamed(c.messages, n) }.forEach { (n, u, t) -> val ft = if (t > 0) t else fileTime(u); if (ft >= winStart) placeByTime(c, UiMsg("file", n, file = u.ifBlank { null }, session = id, ts = ft)) }
            c.messages.addAll(failed); cards.forEach { placeCard(c, it) }; c.loaded = true
            c.oldestLoadedOffset = page.nextOffset; c.loadedTurns = page.turns; c.hasMoreHistory = page.hasOlder
            if (!c.streaming) saveTranscript(c, id)
            scope.launch(Dispatchers.IO) { syncReplyStats(id, c.hostId); withContext(main) { restyleStats(c, id) } }
            if (c === hub.cur) { hub.offline = false; hub.error = null }
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { if (c === hub.cur) hub.conn.fail(e) }
    }

    /** Turns loaded on open and per older batch (Settings > Appearance), clamped to 3..30. */
    private fun historyTurns(): Int = store.historyTurns().coerceIn(3, 30)

    /** Prepend the next older batch above the loaded turns. Returns the number of messages added (0 = none).
     *  The offset counts from the newest row, so a turn that finished since the last load can make the batch overlap
     *  the loaded rows; those are dropped by row id. */
    suspend fun loadOlder(c: Chat = hub.cur): Int {
        val id = c.id ?: return 0
        if (!c.loaded || !c.hasMoreHistory || c.loadingOlder) return 0
        c.loadingOlder = true
        val gen = reloadGenOf(c)
        try {
            val page = hub.apiFor(c.hostId, c.profile).messagesPage(id, turns = historyTurns(), beforeOffset = c.oldestLoadedOffset)
            if (reloadGenOf(c) != gen) return 0   // a reload ran meanwhile: its transcript is newer, drop this batch
            val have = c.messages.mapNotNull { it.id }.toHashSet()
            val older = page.msgs.filter { m -> m.id == null || m.id !in have }
            page.msgs.forEachIndexed { i, r ->
                if (r.role != "assistant") return@forEachIndexed
                val nextUser = page.msgs.drop(i + 1).firstOrNull { it.role == "user" && it.ts > 0 }?.ts ?: 0L
                val anchor = if (nextUser > 0 && r.ts > 0) maxOf(r.ts, nextUser - 2) else r.ts
                sendMedia(c, r.content, id, anchor)
            }
            val ui = older.mapNotNull { r ->
                (Internal.clean(r.role, r.content) ?: if (r.steps.isNotEmpty() || (r.role == "assistant" && r.content.contains("MEDIA:"))) "" else null)?.let { t ->
                    val st = if (r.role == "assistant") store.replyStat(id, t) else null
                    UiMsg(r.role, t, id = r.id, steps = r.steps, ts = r.ts, raw = if (r.role == "assistant") r.content else null,
                        tokIn = st?.get(0)?.toLong(), tokOut = st?.get(1)?.toLong(), prefillTps = st?.get(2), genTps = st?.get(3))
                }
            }
            val oldStart = c.messages.firstOrNull { it.ts > 0 }?.ts ?: 0L
            c.messages.addAll(0, ui)
            // Files go above the loaded window, i.e. ft < oldStart. No timed message loaded: nothing to anchor to, so place none (no duplicates).
            // A batch without any timed message has no known lower bound: use the upper bound only; the duplicate check keeps repeats out.
            val newStart = if (page.hasOlder) ui.firstOrNull { it.ts > 0 }?.ts ?: 0L else 0L
            if (oldStart > 0L) store.sessionFiles(id).filter { (n, _, _) -> !Internal.mediaNamed(c.messages, n) }.forEach { (n, u, t) ->
                val ft = if (t > 0) t else fileTime(u)
                if (ft >= newStart && ft < oldStart && c.messages.none { it.role == "file" && it.text == n && it.ts == ft })
                    placeByTime(c, UiMsg("file", n, file = u.ifBlank { null }, session = id, ts = ft))
            }
            c.oldestLoadedOffset = page.nextOffset; c.loadedTurns += page.turns; c.hasMoreHistory = page.hasOlder
            return ui.size
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            if (c === hub.cur) hub.conn.fail(e)
            return 0
        } finally { c.loadingOlder = false }
    }

    fun rename(s: Session, title: String, hostId: String, prof: String) = scope.launch {
        try { hub.apiFor(hostId, prof).rename(s.id, title); hub.conn.refreshSessions() } catch (e: Exception) { hub.conn.fail(e) } }
    fun delete(s: Session, hostId: String, prof: String) = scope.launch {
        try { hub.apiFor(hostId, prof).delete(s.id); hub.chats.removeAll { it.profile == prof && it.hostId == hostId && it.id == s.id }; hub.tabs.removeAll { it.profile == prof && it.hostId == hostId && it.id == s.id }; if (hub.cur.id == s.id && hub.cur.profile == prof && hub.cur.hostId.ifEmpty { hub.activeHostId() } == hostId) newChat(hostId); hub.conn.refreshSessions() } catch (e: Exception) { hub.conn.fail(e) } }

    // ---------- sending ----------
    fun send(text: String, c: Chat = hub.cur) {
        val t = text.trim()
        if (t.startsWith("/") && c.attachments.isEmpty()) { slash(t, c); return }
        if (c.streaming && t.isNotEmpty()) { steer(t, c); return }
        sendMessage(text, c.attachments.toList(), c); c.attachments.clear()
    }

    /** App-side commands first (model/think/profile/... need the phone UI); everything else runs on Hermes. */
    fun slash(t: String, c: Chat = hub.cur) {
        val cmd = t.substringBefore(' ').drop(1).lowercase()
        val arg = t.substringAfter(' ', "").trim()
        when (cmd) {
            "help" -> { note(helpText()); if (hub.proj.serverCommands.isNotEmpty()) note(s(Str.note_hermes_cmds, hub.proj.serverCommands.joinToString(" ") { it.first })) }
            "model" -> if (arg.isBlank()) hub.modelMenuOpen = true else {
                val opts = hub.proj.modelOptions?.choices.orEmpty()
                val hit = if (arg == "default") "" else opts.firstOrNull { it.model.equals(arg, true) || it.key.equals(arg, true) }?.key
                    ?: opts.firstOrNull { it.model.contains(arg, true) }?.key
                if (hit == null) note(s(Str.note_no_model, arg)) else { hub.proj.chooseModel(hit, c); note(s(Str.note_model, hub.proj.modelLabel())) }
            }
            "think", "thinking", "effort" -> {
                val e = if (arg == "default") "" else arg.lowercase()
                if (e !in Store.EFFORTS) note(s(Str.note_levels, Store.EFFORTS.drop(1).joinToString(", ")))
                else { hub.proj.chooseEffort(e, c); note(s(Str.note_thinking, e.ifBlank { s(Str.default_) })) }
            }
            "stop" -> stop(c)
            "profile" -> if (arg in hub.conn.profileNames()) hub.openSession(hub.activeHostId(), arg, null) else note(s(Str.note_profiles, hub.conn.profileNames().joinToString(", ")))
            "sessions" -> { hub.openPage("sessions") }
            "delete" -> {
                val id = c.id
                val hostId = c.hostId
                if (id == null) note(s(Str.note_no_delete))
                else if (arg != "confirm") note(s(Str.note_delete_confirm))
                else scope.launch { try { hub.apiFor(hostId, c.profile).delete(id); newChat(hostId, c.profile); hub.openPage("sessions") } catch (e: Exception) { hub.conn.fail(e) } }
            }
            "new" -> { newChat(); if (arg.isNotBlank()) sendMessage(arg, emptyList(), hub.cur) }
            "retry" -> { val l = lastSent; if (l == null) note(s(Str.note_nothing_retry)) else {
                val cont = agentWorkedAfter(c, c.messages.indexOfLast { it.role == "user" })
                sendMessage(if (cont) s(Str.continue_msg) else l.first, if (cont) emptyList() else l.second, c) } }
            // Like the desktop: these are session mutations, not slash.exec commands.
            "compress" -> compressChat(arg, c)
            "reload-mcp", "reload_mcp" -> reloadMcp(c)
            "branch", "fork" -> branchWhole(arg, c)
            "undo" -> undoTurns(arg, c)
            "save" -> saveChat(arg, c)
            "reload-skills", "reload_skills" -> reloadSkills(c)
            "steer" -> if (arg.isBlank()) note(s(Str.usage_steer)) else steer(arg, c)
            "queue" -> if (arg.isBlank()) note(s(Str.usage_queue)) else c.queue.add(arg)
            "bg", "background" -> if (arg.isBlank()) note(s(Str.usage_bg)) else sideAgent("prompt.background", arg, s(Str.note_bg_started), c)
            "btw" -> if (arg.isBlank()) note(s(Str.usage_btw)) else sideAgent("prompt.btw", arg, null, c)
            "resume" -> if (arg.isBlank()) hub.openPage("sessions") else {
                val hit = hub.conn.sessions.firstOrNull { it.id == arg } ?: hub.conn.sessions.firstOrNull { it.title.equals(arg, true) }
                    ?: hub.conn.sessions.firstOrNull { it.title?.contains(arg, true) == true }
                if (hit == null) note(s(Str.note_no_session, arg)) else open(hit, c.hostId, c.profile)
            }
            else -> if (hub.hotfix.serverSlash) serverSlash(t, c) else note(s(Str.err_desktop_only, t))
        }
    }

    /** /undo [N]: drop the last N user turns (gateway session.undo each), then reload the transcript. */
    fun undoTurns(arg: String, c: Chat = hub.cur) {
        if (c.streaming) { noteIn(c, s(Str.note_busy_cmd)); return }
        val n = (arg.toIntOrNull() ?: 1).coerceIn(1, 50)
        scope.launch {
            try {
                val g = hub.conn.gatewayFor(c.hostId, c.profile); val sid = hub.conn.ensureLive(g, c)
                var done = 0
                repeat(n) { if (g.call("session.undo", JSONObject().put("session_id", sid)).optInt("removed", 0) > 0) done++ }
                if (done > 0) loadMessagesInto(c)
                noteIn(c, if (done > 0) s(Str.note_undone, done) else s(Str.note_nothing_undo))
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { hub.conn.fail(e) }
        }
    }

    /** /save [json]: the gateway writes a json snapshot under the profile's sessions/saved (no format/filename params exist). */
    fun saveChat(arg: String, c: Chat = hub.cur) {
        val fmt = arg.substringBefore(' ').lowercase()
        if (fmt.isNotEmpty() && fmt != "json") { noteIn(c, s(Str.note_save_fmt)); return }
        scope.launch {
            try {
                val g = hub.conn.gatewayFor(c.hostId, c.profile); val sid = hub.conn.ensureLive(g, c)
                noteIn(c, s(Str.note_saved, g.call("session.save", JSONObject().put("session_id", sid)).optString("file")))
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { hub.conn.fail(e) }
        }
    }

    /** /reload-skills: gateway skills.reload; shows its summary text. */
    fun reloadSkills(c: Chat = hub.cur) = scope.launch {
        try {
            val g = hub.conn.gatewayFor(c.hostId, c.profile); val sid = hub.conn.ensureLive(g, c)
            val r = g.call("skills.reload", JSONObject().put("session_id", sid).put("profile", c.profile))
            noteIn(c, s(Str.note_skills_reloaded, r.optString("output")))
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { hub.conn.fail(e) }
    }

    /** /bg and /btw: spawn a side agent; the answer arrives later as background.complete / btw.complete. */
    fun sideAgent(method: String, text: String, started: String?, c: Chat = hub.cur) = scope.launch {
        try {
            val g = hub.conn.gatewayFor(c.hostId, c.profile); val sid = hub.conn.ensureLive(g, c)
            g.call(method, JSONObject().put("session_id", sid).put("text", text))
            if (started != null) noteIn(c, started)
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { hub.conn.fail(e) }
    }

    /** /reload-mcp: bring this profile's live MCP servers in step with its config (gateway reload.mcp, confirmed). */
    fun reloadMcp(c: Chat = hub.cur) = scope.launch {
        try {
            val g = hub.conn.gatewayFor(c.hostId, c.profile); val sid = hub.conn.ensureLive(g, c)
            val r = g.call("reload.mcp", JSONObject().put("session_id", sid).put("confirm", true))
            val bad = r.optJSONArray("unavailable")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
            noteIn(c, if (bad.isEmpty()) s(Str.note_mcp_reloaded) else s(Str.note_mcp_reloaded_bad, bad.joinToString(", ")))
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { hub.conn.fail(e) }
    }

    /** /compress [focus]: summarise older context into a continuation session (Hermes moves this chat to it). */
    fun compressChat(focus: String, c: Chat = hub.cur) {
        if (c.id == null) { noteIn(c, s(Str.note_nothing_to_compress)); return }
        if (c.streaming) { noteIn(c, s(Str.move_busy)); return }
        c.messages.add(UiMsg("user", "/compress" + if (focus.isNotBlank()) " $focus" else ""))
        c.status = s(Str.compressing)
        scope.launch {
            try {
                val r = mutate("compress", if (focus.isNotBlank()) JSONObject().put("focus", focus) else JSONObject(), c)
                val target = r.str("target_session_id").ifBlank { r.str("session_id") }.ifBlank { null }
                c.status = null
                // Hermes's own summary, e.g. "No changes from compression: 4 messages" / token estimate.
                val sum = r.optJSONObject("summary")
                val detail = listOfNotNull(sum?.str("headline")?.ifBlank { null }, sum?.str("token_line")?.ifBlank { null },
                    sum?.str("note")?.ifBlank { null }).joinToString("\n")
                val noop = r.str("status") == "noop" || sum?.optBoolean("noop") == true
                if (!noop) {
                    // Reload the compacted transcript of this chat, then show the result after it (reloading clears notes).
                    if (target != null && target != c.id) { c.id = target; c.liveId = null }
                    if (c.id != null) { loadMessagesInto(c); runCatching { val g = hub.conn.gatewayFor(c.hostId, c.profile); hub.conn.ensureLive(g, c) } }
                }
                noteIn(c, if (noop) s(Str.compress_noop) + if (detail.isNotBlank()) "\n$detail" else ""
                    else s(Str.compressed) + if (detail.isNotBlank()) "\n$detail" else "")
                if (!noop) platform.alert(s(Str.n_compress_done), detail.ifBlank { s(Str.compressed) }, profile = c.profile, session = c.id, kind = "compress")
                hub.conn.refreshSessions()
            } catch (e: CancellationException) { c.status = null; throw e
            } catch (e: Exception) { c.status = null; hub.conn.fail(e) }
        }
    }

    /** /branch [title]: copy the whole conversation into a new session and open it. */
    fun branchWhole(title: String, c: Chat = hub.cur) {
        if (c.id == null) { noteIn(c, s(Str.note_nothing_to_compress)); return }
        scope.launch {
            try {
                val r = mutate("branch", if (title.isNotBlank()) JSONObject().put("title", title) else JSONObject(), c)
                val newId = r.str("branched_session_id").ifBlank { r.str("session_id") }
                hub.conn.refreshSessions().join()
                open(hub.conn.sessions.find { it.id == newId } ?: Session(newId, title.ifBlank { null }, null, null, 0, "local"))
            } catch (e: Exception) { hub.conn.fail(e) }
        }
    }

    fun serverSlash(t: String, c: Chat = hub.cur) = scope.launch {
        c.messages.add(UiMsg("user", t))
        try {
            val g = hub.conn.gatewayFor(c.hostId, c.profile); val sid = hub.conn.ensureLive(g, c)
            val r = g.call("slash.exec", JSONObject().put("session_id", sid).put("command", t))
            val type = r.optString("type")
            val msg = r.optString("message").ifBlank { null }
            when {
                type == "skill" && msg != null -> submit(g, sid, msg, emptyList(), c)
                msg != null && type == "send" -> submit(g, sid, msg, emptyList(), c)
                else -> listOf(r.optString("output"), r.optString("notice"), r.optString("warning"), msg.orEmpty())
                    .filter { it.isNotBlank() && it != "null" }.joinToString("\n\n").ifBlank { "✓ $t" }.let { c.messages.add(UiMsg("assistant", it)) }
            }
            if (t.startsWith("/title") || t.startsWith("/new")) hub.conn.refreshSessions()
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            if (e.message == "unsupported_command") noteIn(c, s(Str.err_desktop_only, t)) else hub.conn.fail(e)
        }
    }

    fun sendMessage(text: String, atts: List<Attachment>, c: Chat = hub.cur) = hub.engine.sendMessage(text, atts, c)

    /** Red ! menu: send a failed message again / drop it. Edit = put its text back via [editFailed]. */
    fun agentWorkedAfter(c: Chat, idx: Int) = hub.engine.agentWorkedAfter(c, idx)
    fun resendFailed(m: UiMsg, c: Chat = hub.cur) {
        val cont = agentWorkedAfter(c, c.messages.indexOfFirst { it.uid == m.uid })
        c.messages.removeAll { it.uid == m.uid }
        sendMessage(if (cont) s(Str.continue_msg) else m.resend ?: m.text, emptyList(), c)
    }
    fun deleteFailed(m: UiMsg, c: Chat = hub.cur) { c.messages.removeAll { it.uid == m.uid } }
    fun editFailed(m: UiMsg, newText: String, c: Chat = hub.cur) { c.messages.removeAll { it.uid == m.uid }; if (newText.isNotBlank()) sendMessage(newText, emptyList(), c) }

    fun dropEmpty(c: Chat = hub.cur) = hub.engine.dropEmpty(c)
    fun updateLast(c: Chat, f: (UiMsg) -> UiMsg) = hub.engine.updateLast(c, f)

    fun kickProcPoll(c: Chat = hub.cur) = hub.engine.kickProcPoll(c)

    /** Put a task card where it started: before the first message sent after its start (not always at the bottom, e.g. after a restart). */
    /** Insert [m] before the first user/assistant message that is newer than it (files without a known time go last). */
    /** Files saved before arrival times were recorded: use the saved file's own modified/added time (MAX = unknown, goes last). */
    suspend fun fileTime(uri: String): Long = platform.fileTimeAsync(uri)

    fun placeByTime(c: Chat, m: UiMsg) = hub.engine.placeByTime(c, m)
    fun placeCard(c: Chat, card: UiMsg) = hub.engine.placeCard(c, card)

    /** Open a task card's read-only transcript as a tab. */
    fun openTask(t: TaskInfo) { hub.addTab(t.chat); hub.switchTo(t.chat) }
    fun forceStop(t: TaskInfo, c: Chat = hub.cur) = hub.engine.forceStop(c, t)

    fun onServerRequest(g: GatewayWs, id: String, method: String, p: JSONObject) {
        when (method) {
            "approval" -> {
                val ch = p.optJSONArray("choices")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: listOf("once", "deny")
                hub.approval = Approval(id, p.optString("command"), p.optString("description"), ch)
            }
            "clarify" -> {
                val qs = p.optJSONArray("questions") ?: JSONArray()
                hub.clarify = Clarify(id, (0 until qs.length()).map { qs.getJSONObject(it) }.map { q ->
                    val ch = q.optJSONArray("choices")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
                    ClarifyQ(q.getString("qid"), q.optString("question"), ch, q.optBoolean("multi_select") && ch.isNotEmpty())
                })
            }
            else -> g.respond(id, null, "not supported on the phone")
        }
    }

    fun answerApproval(choice: String, c: Chat = hub.cur) = hub.engine.answerApproval(choice, c)
    fun answerClarify(answers: Map<String, String>?, c: Chat = hub.cur) = hub.engine.answerClarify(answers, c)

    suspend fun submit(g: GatewayWs, sid: String, text: String, atts: List<Attachment>, c: Chat = hub.cur) = hub.engine.submit(g, sid, text, atts, c)
    fun steer(t: String, c: Chat = hub.cur) = hub.engine.steer(t, c)
    fun stop(c: Chat = hub.cur) = hub.engine.stop(c)

}
