package dev.oscar.hermes

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** Files the agent sent from the PC (pc/relay/send-to-phone.py): listed here; each platform saves them its own way. */
object Inbox {
    val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()

    data class Item(val name: String, val size: Long, val time: Long, val session: String, val anchor: Long = 0L, val hostId: String = "") {
        /** Identity of this outbox entry; the relay returns it again only if the file is re-sent. */
        val key: String get() = "$name|$time"
    }

    /** Request to [hostId]'s relay ("" = active host). */
    fun req(store: Store, path: String, hostId: String = ""): Request? {
        val reg = HostRegistry(store)
        val id = hostId.ifEmpty { reg.activeHostId.orEmpty() }
        val key = reg.host(id)?.apiKey?.takeIf { it.isNotEmpty() } ?: return null
        val base = reg.relayBase(id).trimEnd('/')
        if (!ApiClient.isTailscaleHost(java.net.URI(base).host ?: "") && base.startsWith("http:")) return null
        return Request.Builder().url(base + path).header("Authorization", "Bearer $key").build()
    }

    /** Files waiting on the PC relay. With [wait] > 0 and [known] keys it long-polls. Throws if the relay can't be reached. */
    fun list(store: Store, wait: Int = 0, known: Set<String> = emptySet(), hostId: String = ""): List<Item> {
        val q = if (wait > 0) "?wait=$wait&known=" + URLEncoder.encode(known.joinToString(","), "UTF-8") else ""
        val r = req(store, "/outbox$q", hostId) ?: throw ApiException("PC relay not reachable")
        http.newCall(r).execute().use { resp ->
            if (!resp.isSuccessful) throw ApiException("Inbox failed (HTTP ${resp.code})")
            val arr = JSONObject(resp.body!!.string()).optJSONArray("files") ?: return emptyList()
            return (0 until arr.length()).map { i -> arr.getJSONObject(i).let { Item(it.getString("name"), it.optLong("size"), it.optLong("time"), it.optString("session"), it.optLong("anchor"), hostId) } }
        }
    }

    /** Files waiting on one host's relay (base URL and key given by the caller). Long-polls when [wait] > 0. Items carry [hostId]. */
    fun listOn(base: String, key: String, hostId: String, wait: Int = 0, known: Set<String> = emptySet()): List<Item> {
        val b = base.trimEnd('/')
        if (!ApiClient.isTailscaleHost(java.net.URI(b).host ?: "") && b.startsWith("http:")) throw ApiException("PC relay not reachable")
        val q = if (wait > 0) "?wait=$wait&known=" + URLEncoder.encode(known.joinToString(","), "UTF-8") else ""
        val r = Request.Builder().url(b + "/outbox" + q).header("Authorization", "Bearer $key").build()
        http.newCall(r).execute().use { resp ->
            if (!resp.isSuccessful) throw ApiException("Inbox failed (HTTP ${resp.code})")
            val arr = JSONObject(resp.body!!.string()).optJSONArray("files") ?: return emptyList()
            return (0 until arr.length()).map { i -> arr.getJSONObject(i).let { Item(it.getString("name"), it.optLong("size"), it.optLong("time"), it.optString("session"), it.optLong("anchor"), hostId) } }
        }
    }

    /**
     * Removes [name] from the outbox of [hostId] ("" = active host) once it is saved to the phone's Downloads.
     * A failure only leaves the file listed.
     */
    fun ack(store: Store, name: String, hostId: String = "") {
        val reg = HostRegistry(store)
        val id = hostId.ifEmpty { reg.activeHostId.orEmpty() }
        val host = reg.host(id) ?: return
        if (host.apiKey.isEmpty()) return
        val base = reg.relayBase(id).trimEnd('/')
        if (!ApiClient.isTailscaleHost(java.net.URI(base).host ?: "") && base.startsWith("http:")) return
        val enc = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        runCatching {
            val r = Request.Builder().url("$base/outbox/$enc").header("Authorization", "Bearer ${host.apiKey}").delete().build()
            http.newCall(r).execute().close()
        }
    }

    fun sizeText(bytes: Long): String = when {
        bytes >= 1L shl 20 -> "%.1f MB".format(bytes / 1048576.0)
        bytes >= 1L shl 10 -> "%.1f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}
