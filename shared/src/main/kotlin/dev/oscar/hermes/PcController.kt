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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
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
class PcController(val hub: ChatController) {
    val store get() = hub.store
    val scope get() = hub.scope
    val platform get() = hub.platform
    val main get() = hub.main
    fun s(key: String, vararg a: Any): String = hub.s(key, *a)

    /** Files the agent sent to the phone: download progress (0-100) per file name, shown on its chat bubble. */
    val fileProgress = mutableStateMapOf<String, Int>()
    /** Phone copies of PC files by [fileKey] (empty = known, not downloaded yet): drives the inline MEDIA cards. */
    val fileUris = mutableStateMapOf<String, String>()
    /** Downloads in flight by file name: [cancelDownload] stops one of them. */
    private val downloads = HashMap<String, kotlinx.coroutines.Deferred<String>>()
    /** Cancels a download: its HTTP call and partial copy are dropped, the card goes back to pending (no error shown). */
    fun cancelDownload(name: String) {
        fileProgress.remove(name)
        downloads.remove(name)?.cancel()
    }
    /** Fetches [name] into the app cache and shows it in the chat. Nothing is written to Downloads. Returns the cached file's uri. */
    suspend fun fetchInboxNow(name: String, session: String?, anchor: Long = 0L, key: String = "$name|${System.nanoTime()}", hostId: String): String {
        fileProgress[name] = 0
        // Own Deferred per name, so cancelDownload() stops this download without cancelling the caller (e.g. inboxWatch).
        val dl = scope.async(Dispatchers.IO) { platform.fetchInbox(name, key, hostId) { p ->
                scope.launch(main) { if (name in fileProgress) fileProgress[name] = p } } }
        downloads[name] = dl
        val uri = try { dl.await() }
            finally { dl.cancel(); if (downloads[name] === dl) { downloads.remove(name); fileProgress.remove(name) } }
        val u = uri
        var found = false
        for (c in (hub.chats + hub.cur).distinct()) {
            val i = c.messages.indexOfFirst { it.role == "file" && it.text == name && it.file == null && (it.hostId == hostId || it.hostId.isEmpty()) }
            if (i >= 0) { c.messages[i] = c.messages[i].copy(file = u); found = true }
        }
        val sid = outboxSession(session)
        fileUris[fileKey(hostId, profileOf(hostId, sid), sid, name)] = u
        if (!found) (hub.chats.firstOrNull { it.id == sid && it.hostId == hostId } ?: hub.cur.takeIf { it.hostId == hostId && (sid == null || it.id == sid) })
            ?.takeIf { !Internal.mediaNamed(it.messages, name) }
            ?.let { ch -> hub.engine.placeByTime(ch, UiMsg("file", name, file = u, session = sid, hostId = hostId, ts = if (anchor > 0) anchor + 1 else System.currentTimeMillis())) }
        sid?.let { store.upsertSessionFile(it, name, u, if (anchor > 0) anchor + 1 else 0L) }
        return uri
    }

    /** The card's Save button (file not on the phone yet): fetch it into the cache if needed, then copy it to Downloads. */
    fun saveInbox(name: String, session: String?, hostId: String) = scope.launch {
        if (name in fileProgress) return@launch
        try { exportToDownloads(name, fetchInboxNow(name, session, hostId = hostId), hostId) } catch (e: CancellationException) { throw e } catch (e: Exception) { hub.conn.fail(e) }
    }

    /** The Download button on a cached file: copy it to Downloads. */
    fun exportInbox(name: String, uri: String, hostId: String) = scope.launch {
        if (name in fileProgress) return@launch
        try { exportToDownloads(name, uri, hostId) } catch (e: CancellationException) { throw e } catch (e: Exception) { hub.conn.fail(e) }
    }

    /** Cache file -> the user's Downloads as [name], then the file is removed from the PC outbox. Returns the Downloads uri. */
    suspend fun exportToDownloads(name: String, uri: String, hostId: String): String {
        // The ack goes to the host the file was downloaded from.
        val saved = withContext(Dispatchers.IO) { platform.saveFromCache(uri, name).also { Inbox.ack(store, name, hostId) } }
        hub.status = platform.string("pf_downloaded", name)
        return saved
    }

    /** Chat a PC-sent file belongs to: its own session (kept in the store and shown when that chat is open), else the open chat. */
    fun outboxSession(s: String?): String? = s?.takeIf { it.isNotBlank() } ?: hub.cur.id

    /** Key of a PC file's phone copy: "hostId|profile|session|name" (profile or session empty when unknown). */
    fun fileKey(hostId: String, profile: String?, sid: String?, name: String): String = "$hostId|${profile.orEmpty()}|${sid.orEmpty()}|$name"
    /** Profile of chat [sid] on [hostId], from the open chats (null when none has it). */
    private fun profileOf(hostId: String, sid: String?): String? = (hub.chats + hub.cur).firstOrNull { it.id == sid && it.hostId == hostId }?.profile

    fun showPendingFile(item: Inbox.Item, hostId: String) {
        val sid = outboxSession(item.session)
        val key = fileKey(hostId, profileOf(hostId, sid), sid, item.name)
        if (fileUris[key] == null) fileUris[key] = ""
        (hub.chats.firstOrNull { it.id == sid && it.hostId == hostId } ?: hub.cur.takeIf { it.hostId == hostId && (sid == null || it.id == sid) })
            ?.takeIf { !Internal.mediaNamed(it.messages, item.name) }
            ?.let { ch -> hub.engine.placeByTime(ch, UiMsg("file", item.name, file = null, session = sid, hostId = hostId, ts = if (item.anchor > 0) item.anchor + 1 else System.currentTimeMillis())) }
        sid?.let { store.upsertSessionFile(it, item.name, "", if (item.anchor > 0) item.anchor + 1 else 0L) }
    }

    /** Real-time inbox: one long-poll loop per host, each in its own coroutine, so a slow or offline host never holds up the others. Images are saved at once on every host; other files appear as cards. */
    suspend fun inboxWatch() = coroutineScope {
        val watching = HashSet<String>()
        while (true) {
            if (store.paired) for (h in hub.conn.registry.hosts()) if (watching.add(h.id)) launch { watchHost(h.id) }
            delay(3000)
        }
    }

    /** Long-polls the outbox of one host until the host disappears; failures are reported in the status line and retried. */
    private suspend fun watchHost(hid: String) {
        var known: Set<String> = emptySet()
        while (true) {
            val h = hub.conn.registry.hosts().firstOrNull { it.id == hid } ?: return
            if (!store.paired) { delay(3000); continue }
            val items = try {
                withContext(Dispatchers.IO) { Inbox.listOn(hub.conn.registry.relayBase(hid), h.apiKey, hid, wait = 25, known = known) }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                hub.status = "inbox: host $hid poll failed (${e.message ?: e.javaClass.simpleName}), retrying"
                delay(5000); continue
            }
            known = items.map { it.key }.toSet()
            for (item in items) {
                if (store.inboxSeen(hid, item.key)) continue
                try {
                    if (isImageName(item.name)) fetchInboxNow(item.name, item.session, item.anchor, item.key, hid) else showPendingFile(item, hid)
                    store.markInboxSeen(hid, item.key)
                } catch (e: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw e
                    store.markInboxSeen(hid, item.key) // the user cancelled this one: don't fetch it again
                } catch (e: Exception) {
                    hub.status = "inbox: ${item.name} on host $hid failed (${e.message ?: e.javaClass.simpleName}), retrying"
                    delay(5000)
                }
            }
        }
    }

    suspend fun fsCall(op: String, path: String, keep: List<String> = emptyList(), hostId: String): JSONObject = withContext(Dispatchers.IO) {
        val key = hub.relayKeyOf(hostId) ?: throw ApiException(s(Str.err_set_key))
        val url = hub.relayBaseOf(hostId).trimEnd('/') + "/fs/" + op
        val body = JSONObject().put("path", path).put("keep", JSONArray(keep)).toString().toRequestBody("application/json".toMediaType())
        SharedHttp.client.newCall(okhttp3.Request.Builder().url(url).header("Authorization", "Bearer $key").post(body).build()).execute().use { r ->
            val o = runCatching { JSONObject(r.body!!.string()) }.getOrDefault(JSONObject())
            if (!r.isSuccessful) throw ApiException(o.optString("error").ifBlank { "HTTP ${r.code}" })
            o
        }
    }

    /** Relay file-system call (list / mkdir / rename / delete) with an arbitrary JSON body. */
    suspend fun fsJson(op: String, body: JSONObject, hostId: String): JSONObject = withContext(Dispatchers.IO) {
        val key = hub.relayKeyOf(hostId) ?: throw ApiException(s(Str.err_set_key))
        val rb = body.toString().toRequestBody("application/json".toMediaType())
        SharedHttp.client.newCall(okhttp3.Request.Builder().url(hub.relayBaseOf(hostId).trimEnd('/') + "/fs/" + op).header("Authorization", "Bearer $key").post(rb).build()).execute().use { r ->
            val o = runCatching { JSONObject(r.body!!.string()) }.getOrDefault(JSONObject())
            if (!r.isSuccessful) throw ApiException(if (r.code == 404 && o.optString("error").lowercase().let { it.isBlank() || it == "not found" }) s(Str.pf_old_relay) else o.optString("error").ifBlank { "HTTP ${r.code}" })
            o
        }
    }

    /** Relay client for file streams: the shared one, without read/write timeouts (a big file can take minutes). */
    private val streamHttp: okhttp3.OkHttpClient by lazy {
        SharedHttp.client.newBuilder().readTimeout(0, java.util.concurrent.TimeUnit.SECONDS).writeTimeout(0, java.util.concurrent.TimeUnit.SECONDS).build()
    }

    /** Folder shown in the PC files tab, per host (kept while the tab is open). */
    private val filesPaths = mutableStateMapOf<String, String>()
    fun filesPathOf(hostId: String): String = filesPaths[hostId].orEmpty()
    fun setFilesPath(hostId: String, path: String) { filesPaths[hostId] = path }

    /** PC file -> the phone's Downloads folder (returns the saved file's uri). */
    suspend fun fsDownload(pcPath: String, name: String, hostId: String): String = withContext(Dispatchers.IO) {
        val key = hub.relayKeyOf(hostId) ?: throw ApiException(s(Str.err_set_key))
        val http = streamHttp
        val url = hub.relayBaseOf(hostId).trimEnd('/') + "/fs/download?path=" + java.net.URLEncoder.encode(pcPath, "UTF-8")
        val tmp = java.io.File(platform.cacheDir, "pcfile-" + System.nanoTime()).also { it.parentFile?.mkdirs() }
        try {
            http.newCall(okhttp3.Request.Builder().url(url).header("Authorization", "Bearer $key").build()).execute().use { r ->
                if (!r.isSuccessful) throw ApiException(runCatching { JSONObject(r.body!!.string()).optString("error") }.getOrNull().orEmpty().ifBlank { "HTTP ${r.code}" })
                tmp.outputStream().use { o -> r.body!!.byteStream().copyTo(o) }
            }
            platform.saveToDownloads(tmp, name)
        } finally { tmp.delete() }
    }

    private val readCache = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, ByteArray>) = size > 24
    })
    /** Bytes of an image for a tool card: http(s) url directly, else a PC path through the relay's /fs/download. Cached per ref+host. */
    suspend fun readImage(ref: String, hostId: String): ByteArray = withContext(Dispatchers.IO) {
        val ck = hostId + "|" + ref
        readCache[ck]?.let { return@withContext it }
        val local = Steps.localPcPath(ref)
        val req = if (local == null) okhttp3.Request.Builder().url(ref).build() else {
            val key = hub.relayKeyOf(hostId) ?: throw ApiException(s(Str.err_set_key))
            okhttp3.Request.Builder().url(hub.relayBaseOf(hostId).trimEnd('/') + "/fs/download?path=" + java.net.URLEncoder.encode(local, "UTF-8")).header("Authorization", "Bearer $key").build()
        }
        val bytes = streamHttp.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw ApiException("HTTP ${r.code}")
            r.body!!.bytes()
        }
        readCache[ck] = bytes
        bytes
    }

    /** Phone file -> a PC folder (throws ApiException("exists") when the name is taken and [overwrite] is false). */
    suspend fun fsUpload(name: String, open: () -> java.io.InputStream, folder: String, overwrite: Boolean, hostId: String) = withContext(Dispatchers.IO) {
        val key = hub.relayKeyOf(hostId) ?: throw ApiException(s(Str.err_set_key))
        val body = object : okhttp3.RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun writeTo(sink: okio.BufferedSink) { open().use { ins -> val buf = ByteArray(65536); while (true) { val n = ins.read(buf); if (n < 0) break; sink.write(buf, 0, n) } } }
        }
        val url = hub.relayBaseOf(hostId).trimEnd('/') + "/fs/upload?path=" + java.net.URLEncoder.encode(folder, "UTF-8") + "&name=" + java.net.URLEncoder.encode(name, "UTF-8") + if (overwrite) "&overwrite=1" else ""
        streamHttp.newCall(okhttp3.Request.Builder().url(url).header("Authorization", "Bearer $key").post(body).build()).execute().use { r ->
            if (!r.isSuccessful) {
                val msg = runCatching { JSONObject(r.body!!.string()).optString("error") }.getOrNull().orEmpty()
                throw ApiException(msg.ifBlank { if (r.code == 404) s(Str.pf_old_relay) else "HTTP ${r.code}" })
            }
        }
    }

    /** Each host's PC user home folder (target for "move to home"), learned from that host's relay. */
    private val pcHomes = mutableStateMapOf<String, String>()
    fun pcHomeOf(hostId: String): String? = pcHomes[hostId]
    /** The active host's home folder (ProjectController reads this for the home project). */
    val pcHome: String? get() = pcHomeOf(hub.activeHostId())
    fun loadPcHome(hostId: String) {
        if (pcHomes[hostId] != null) return
        scope.launch {
            runCatching { fsJson("list", JSONObject().put("path", ""), hostId).optString("home").ifBlank { null } }.getOrNull()?.let { pcHomes[hostId] = it }
        }
    }

    // ---------- attachments ----------
    /** Progress notice while a big file streams to the PC ("Uploading large file... 42%"); null when idle. */
    var uploadStatus by mutableStateOf<String?>(null)
    val uploader = PcUploader(
        s = { k, a -> s(k, *a) },
        onStatus = { n, pct -> uploadStatus = if (n == null) null else s(Str.uploading_large, n, pct) },
        encodeBase64 = { java.util.Base64.getEncoder().encodeToString(it) })

    /** Reads each source on IO and queues it as an attachment for [hostId] (the chat's host at pick time); [makers] build the platform sources lazily. */
    fun addAttachments(hostId: String, makers: List<() -> AttachmentSource>, c: Chat = hub.cur) = scope.launch {
        if (!hub.hotfix.attachments) { hub.error = s(Str.attachments_disabled); return@launch }
        for (m in makers) {
            try { c.attachments.add(withContext(Dispatchers.IO) { uploader.read(m(), { hub.relayBaseOf(hostId) }, { hub.relayKeyOf(hostId) }) }.copy(hostId = hostId)) } catch (e: CancellationException) { throw e } catch (e: Exception) { hub.error = e.message ?: e.toString() }
        }
    }

}
