package dev.oscar.hermes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * What to copy and where. Source and target are any (host, profile) pair, the same host or not; every pair is handled the
 * same way: the source's relay exports, this client carries the JSON, the target's relay imports.
 * [sessionCwd] re-homes the copied sessions into a folder (a target project's folder); null keeps each session's own folder.
 */
data class CloneSpec(
    val srcHost: String, val srcProf: String,
    val dstHost: String, val dstProf: String,
    val sessionIds: List<String> = emptyList(),
    val sessionCwd: String? = null,
    val projects: List<Project> = emptyList(),
    val config: Boolean = false,
)

class CloneController(val hub: ChatController) {
    var busy by mutableStateOf(false)
        private set
    /** Progress line while [busy], the result line afterwards. */
    var info by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    private fun t(key: String, fallback: String, vararg a: Any): String {
        val s = hub.platform.string(key, *a)
        return if (s != key) s else String.format(fallback, *a)
    }

    private val json = "application/json; charset=utf-8".toMediaType()

    private suspend fun post(hostId: String, path: String, body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val key = hub.relayKeyOf(hostId) ?: throw ApiException(hub.s(Str.err_set_key))
        val client = hub.relayFor(hostId).http.newBuilder().readTimeout(300, TimeUnit.SECONDS).writeTimeout(300, TimeUnit.SECONDS).build()
        val req = Request.Builder().url(hub.relayBaseOf(hostId).trimEnd('/') + "/admin/" + path)
            .header("Authorization", "Bearer $key").post(body.toString().toRequestBody(json)).build()
        client.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (r.code !in 200..299) {
                val msg = runCatching { JSONObject(text).optString("error") }.getOrDefault("")
                throw ApiException(msg.ifBlank { "HTTP ${r.code}" })
            }
            try { JSONObject(text) } catch (e: org.json.JSONException) { throw ApiException("invalid response from the PC (not JSON)") }
        }
    }

    fun start(spec: CloneSpec, onDone: () -> Unit = {}) {
        if (busy) return
        busy = true; error = null; info = null
        hub.scope.launch {
            try {
                var nProj = 0; var nSess = 0; var nEmpty = 0
                val dst = hub.conn.gatewayFor(spec.dstHost, spec.dstProf)
                for ((i, p) in spec.projects.withIndex()) {
                    val folder = p.path ?: continue
                    info = t("clone_progress_projects", "Copying projects %1\$d/%2\$d", i + 1, spec.projects.size)
                    if (hub.projectsOf(spec.dstHost, spec.dstProf).any { it.path == folder }) continue
                    if (spec.dstHost != spec.srcHost) {
                        // Same path already on the target: the project points to it; otherwise an empty folder is created (files are not copied).
                        val exists = runCatching { hub.pc.fsCall("stat", folder, hostId = spec.dstHost).optBoolean("dir") }.getOrDefault(false)
                        if (!exists) { hub.pc.fsCall("mkdir", folder, hostId = spec.dstHost); nEmpty++ }
                    }
                    dst.call("projects.create", JSONObject().put("name", p.name.trim()).put("folders", JSONArray().put(folder)).put("primary_path", folder))
                    nProj++
                }
                var cfgPending = spec.config
                var cfgDone = false
                val batches = spec.sessionIds.chunked(10).ifEmpty { if (cfgPending) listOf(emptyList()) else emptyList() }
                for ((i, ids) in batches.withIndex()) {
                    if (spec.sessionIds.isNotEmpty()) info = t("clone_progress_sessions", "Copying sessions %1\$d/%2\$d", minOf(i * 10 + ids.size, spec.sessionIds.size), spec.sessionIds.size)
                    val exp = post(spec.srcHost, "clone/export", JSONObject().put("profile", spec.srcProf)
                        .put("sessions", JSONArray(ids)).put("config", cfgPending))
                    val body = JSONObject().put("profile", spec.dstProf).put("bundle", exp)
                    if (spec.sessionCwd != null) body.put("cwd", spec.sessionCwd)
                    val res = post(spec.dstHost, "clone/import", body)
                    nSess += res.optInt("sessions")
                    if (res.optBoolean("config")) cfgDone = true
                    cfgPending = false
                }
                hub.refreshHost(spec.dstHost)
                if (spec.dstHost == hub.activeHostId() && spec.dstProf == hub.defaultProfileOf(spec.dstHost)) hub.conn.refreshSessions()
                info = t("clone_done", "Copied: %1\$d projects, %2\$d sessions%3\$s", nProj, nSess, if (cfgDone) t("clone_done_config", ", config") else "") +
                    (if (nEmpty > 0) t("clone_done_empty", " (%1\$d folders created empty on the target; files are not copied)", nEmpty) else "")
                onDone()
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { error = e.message ?: e.javaClass.simpleName
            } finally { busy = false }
        }
    }

    fun clear() { if (!busy) { info = null; error = null } }
}
