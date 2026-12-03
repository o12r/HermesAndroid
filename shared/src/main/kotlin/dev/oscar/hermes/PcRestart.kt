package dev.oscar.hermes

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Restarts parts of the PC from the phone: POST /pc/restart/{target} on the relay (answers first, then acts). */
object PcRestart {
    /** Result of one relay call: [error] carries the relay's message (or the transport error) when [ok] is false; null = no detail. */
    data class Outcome(val ok: Boolean, val error: String? = null)

    enum class Target(val path: String) { GATEWAY("gateway"), RELAY("relay"), TRAY("tray") }

    /** Whole-PC power: reboot or shutdown about 15 s after the relay answers (POST /pc/power/{path}). */
    enum class PowerTarget(val path: String) { REBOOT("reboot"), SHUTDOWN("shutdown") }

    /** True when the relay accepted the request (2xx). Blocking: call from IO. */
    fun request(http: OkHttpClient, base: String, key: String, target: Target): Boolean =
        requestResult(http, base, key, target).ok

    /** True when the relay accepted a reboot or shutdown. Blocking: call from IO. */
    fun power(http: OkHttpClient, base: String, key: String, target: PowerTarget): Boolean =
        powerResult(http, base, key, target).ok

    /** True when the relay cancelled a pending reboot or shutdown (409 when none is pending). Blocking: call from IO. */
    fun powerAbort(http: OkHttpClient, base: String, key: String): Boolean =
        powerAbortResult(http, base, key).ok

    /** Like [request], but says why the relay refused (or that the call never got there). Blocking: call from IO. */
    fun requestResult(http: OkHttpClient, base: String, key: String, target: Target): Outcome =
        post(http, base, key, "/pc/restart/" + target.path)

    /** Like [power], but says why. Blocking: call from IO. */
    fun powerResult(http: OkHttpClient, base: String, key: String, target: PowerTarget): Outcome =
        post(http, base, key, "/pc/power/" + target.path)

    /** Like [powerAbort], but says why. Blocking: call from IO. */
    fun powerAbortResult(http: OkHttpClient, base: String, key: String): Outcome =
        post(http, base, key, "/pc/power/abort")

    private fun post(http: OkHttpClient, base: String, key: String, path: String): Outcome {
        val req = Request.Builder().url(base.trimEnd('/') + path)
            .header("Authorization", "Bearer $key")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            http.newCall(req).execute().use { r ->
                if (r.isSuccessful) Outcome(true)
                else {
                    val body = r.body?.string().orEmpty()
                    val msg = runCatching { JSONObject(body).optString("error") }.getOrDefault("")
                    Outcome(false, msg.ifBlank { "HTTP ${r.code}" })
                }
            }
        } catch (e: Exception) {
            Outcome(false, e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Polls GET /health (unauthenticated) until it answers 2xx or [timeoutMs] passes.
     * [afterMs] waits first, so the old relay process has gone down before the first poll. Blocking: call from IO.
     */
    fun waitHealthy(http: OkHttpClient, base: String, afterMs: Long = 0, timeoutMs: Long = 60_000): Boolean {
        if (afterMs > 0) Thread.sleep(afterMs)
        val client = http.newBuilder().callTimeout(3, TimeUnit.SECONDS).build()
        val url = base.trimEnd('/') + "/health"
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val ok = runCatching { client.newCall(Request.Builder().url(url).build()).execute().use { it.isSuccessful } }
                .getOrDefault(false)
            if (ok) return true
            Thread.sleep(1000)
        }
        return false
    }
}
