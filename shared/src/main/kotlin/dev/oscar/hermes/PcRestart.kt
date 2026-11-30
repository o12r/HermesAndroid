package dev.oscar.hermes

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** Restarts parts of the PC from the phone: POST /pc/restart/{target} on the relay (answers first, then acts). */
object PcRestart {
    enum class Target(val path: String) { GATEWAY("gateway"), RELAY("relay"), TRAY("tray") }

    /** Whole-PC power: reboot or shutdown about 15 s after the relay answers (POST /pc/power/{path}). */
    enum class PowerTarget(val path: String) { REBOOT("reboot"), SHUTDOWN("shutdown") }

    /** True when the relay accepted the request (2xx). Blocking: call from IO. */
    fun request(http: OkHttpClient, base: String, key: String, target: Target): Boolean =
        post(http, base, key, "/pc/restart/" + target.path)

    /** True when the relay accepted a reboot or shutdown. Blocking: call from IO. */
    fun power(http: OkHttpClient, base: String, key: String, target: PowerTarget): Boolean =
        post(http, base, key, "/pc/power/" + target.path)

    /** True when the relay cancelled a pending reboot or shutdown (409 when none is pending). Blocking: call from IO. */
    fun powerAbort(http: OkHttpClient, base: String, key: String): Boolean =
        post(http, base, key, "/pc/power/abort")

    private fun post(http: OkHttpClient, base: String, key: String, path: String): Boolean {
        val req = Request.Builder().url(base.trimEnd('/') + path)
            .header("Authorization", "Bearer $key")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        return runCatching { http.newCall(req).execute().use { it.isSuccessful } }.getOrDefault(false)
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
