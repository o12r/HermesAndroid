package dev.oscar.hermes

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Android shell around [ChatController] (all chat logic lives in :shared): lifecycle, Uri-based file access, launcher icon. */
class ChatViewModel(app: Application) : AndroidViewModel(app) {
    val store = SecureStore(app)
    val c = ChatController(store, AndroidPlatform(app, store), viewModelScope, Dispatchers.Main)
    /** Landscape split view (two panes); inert in portrait. */
    val panes = Panes(c, store)
    /** Scroll state of the tab row, shared by every screen so switching pages does not rebuild it. */
    val tabsState = LazyListState()

    init {
        // Inline replies from reply notifications go to this controller; replies queued while no controller existed go out now.
        ReplyNotify.deliver = { h, p, s, t -> sendNotificationReply(h, p, s, t) }
        ReplyNotify.flushQueued(app) { h, p, s, t -> sendNotificationReply(h, p, s, t) }
        Thread { MediaCache.sweep(app) }.start()   // drop received media older than 7 days
    }

    /** Reply from a notification of [hostId] (blank = the active host). Queued when that chat is mid-turn. */
    fun sendNotificationReply(hostId: String, profile: String, sid: String, text: String) {
        val chat = c.chatFor(hostId.ifBlank { c.activeHostId() }, profile, sid)
        if (chat.streaming) chat.queue.add(text) else c.msg.sendMessage(text, emptyList(), chat)
    }

    /** Launcher icon: "dark" (black, white H) or "light" (white, black H); switches which activity-alias is enabled. */
    var appIcon by mutableStateOf(run {
        val pm = getApplication<android.app.Application>().packageManager
        val light = android.content.ComponentName(getApplication<android.app.Application>(), "dev.oscar.hermes.IconLight")
        if (pm.getComponentEnabledSetting(light) == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED) "light" else "dark"
    })
    fun chooseIcon(v: String) {
        if (v == appIcon) return
        val app = getApplication<android.app.Application>(); val pm = app.packageManager
        fun set(n: String, on: Boolean) = pm.setComponentEnabledSetting(android.content.ComponentName(app, "dev.oscar.hermes.$n"),
            if (on) android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED else android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            android.content.pm.PackageManager.DONT_KILL_APP)
        set(if (v == "light") "IconLight" else "IconDark", true); set(if (v == "light") "IconDark" else "IconLight", false)
        appIcon = v
    }

    /** Host a chat-scoped action acts on: the given host, or the chat on screen's host when blank. */
    private fun hostOr(hostId: String): String = hostId.ifBlank { c.cur.hostId.ifBlank { c.activeHostId() } }

    /** Send from the composer of [chat]: the chat on screen takes the normal path (slash commands, steer, attachments); other chats send into themselves. */
    fun sendFrom(chat: Chat, text: String) = if (chat === c.cur) c.msg.send(text) else c.msg.sendMessage(text, emptyList(), chat)

    /** Queue [text] in [chat] (sent when its running turn ends). */
    fun queueFrom(chat: Chat, text: String) { val t = text.trim(); if (t.isNotEmpty()) chat.queue.add(t) }

    fun addAttachments(uris: List<Uri>, chat: Chat = c.cur) = c.pc.addAttachments(hostOr(chat.hostId), uris.map { u -> { UriAttachment(getApplication(), u) } }, chat)

    /** Attach button: each picked file is resolved to its phone path (off the main thread) and handed to [onPath] as a FILE: line; no path = a note, no copy. */
    fun stageFiles(uris: List<Uri>, onPath: (String) -> Unit) = viewModelScope.launch {
        for (u in uris) {
            try {
                val p = withContext(Dispatchers.IO) { FileStaging.pathFor(getApplication(), u) }
                if (p == null) c.error = c.s(if (FileStaging.hasAllFiles()) Str.file_no_path_help else Str.file_need_all_files) else onPath(p)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                c.error = e.message ?: e.toString()
            }
        }
    }

    /** A long paste, saved as cache/paste/paste.txt (paste-2.txt, … if taken) and attached like a picked file. */
    fun attachPaste(text: String, chat: Chat = c.cur) = c.pc.addAttachments(hostOr(chat.hostId), listOf({ PasteAttachment(getApplication(), text) }), chat)

    /** [hostId] = the host of the card / message the file belongs to (blank = the chat on screen's host). */
    suspend fun fsDownload(pcPath: String, name: String, hostId: String = ""): Uri = Uri.parse(c.pc.fsDownload(pcPath, name, hostId = hostOr(hostId)))
    suspend fun fetchInboxNow(name: String, session: String?, anchor: Long = 0L, hostId: String = ""): Uri = Uri.parse(c.pc.fetchInboxNow(name, session, anchor, hostId = hostOr(hostId)))
    suspend fun fsUpload(uri: Uri, folder: String, overwrite: Boolean, hostId: String = "") {
        val cr = getApplication<Application>().contentResolver
        var name = "file"
        withContext(Dispatchers.IO) { cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) name = it.getString(0) ?: name } }
        c.pc.fsUpload(name, { cr.openInputStream(uri) ?: throw java.io.IOException("cannot open ${uri}") }, folder, overwrite, hostId = hostOr(hostId))
    }

    override fun onCleared() { ReplyNotify.deliver = null; c.close() }
}
