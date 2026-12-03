package dev.oscar.hermes

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.TimeUnit

/** Authenticated calls to the PC relay's own endpoints (/vdisplay, /fs, /tabs, /elevate ...). Blocking: call from IO. */
class RelayClient(
    private val base: () -> String,
    private val key: () -> String?,
    /** Message for the exception thrown when no API key is set. */
    private val noKey: () -> String,
) {
    private val jsonType = "application/json".toMediaType()
    private val shortHttp: OkHttpClient by lazy { SharedHttp.client.newBuilder().readTimeout(10, TimeUnit.SECONDS).build() }
    private val midHttp: OkHttpClient by lazy { SharedHttp.client.newBuilder().readTimeout(30, TimeUnit.SECONDS).build() }

    /** Shared client with the long (90 s) read timeout used by screen/config calls. */
    val http: OkHttpClient by lazy { SharedHttp.client.newBuilder().readTimeout(90, TimeUnit.SECONDS).build() }

    /** Short call; null when there is no key, the relay URL is unsafe for a Bearer key, or the relay answered non-2xx. POST sends [body] (default "{}"). */
    fun json(method: String, path: String, body: String?): String? {
        val k = key() ?: return null
        val rb = runCatching { authed(base().trimEnd('/') + path, k) }.getOrNull() ?: return null
        if (method == "POST") rb.post((body ?: "{}").toRequestBody(jsonType))
        return shortHttp.newCall(rb.build()).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
    }

    /** Like [json] with an empty POST body and a 30 s read timeout. */
    fun call(method: String, path: String): String? {
        val k = key() ?: return null
        val rb = runCatching { authed(base().trimEnd('/') + path, k) }.getOrNull() ?: return null
        if (method == "POST") rb.post("{}".toRequestBody(jsonType))
        return midHttp
            .newCall(rb.build()).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
    }

    /** POST request with a JSON body; throws ApiException when no key is set or the relay URL is unsafe for a Bearer key. */
    fun request(path: String, body: JSONObject): Request {
        val k = key() ?: throw ApiException(noKey())
        return authed(base().trimEnd('/') + path, k).post(body.toString().toRequestBody(jsonType)).build()
    }

    companion object {
        /** Returns [url] if it may carry the Bearer key: https, or plain http only to Tailscale / private LAN (same rule as ApiClient). Throws ApiException otherwise. */
        fun requireSafe(url: String): String {
            val u = runCatching { URI(url.trim()) }.getOrNull() ?: throw ApiException("Bad relay address")
            when (u.scheme) {
                "https" -> Unit
                "http" -> if (!ApiClient.isTailscaleHost(u.host ?: "")) throw ApiException("Plain http is only allowed to Tailscale or private LAN addresses")
                else -> throw ApiException("Relay address must start with http:// or https://")
            }
            return url.trim()
        }

        /** Request builder for a full relay URL with the Bearer key. Throws ApiException if the URL is unsafe for a key.
         *  Raw relay OkHttp calls (e.g. ProjectController) should build their requests through this. */
        fun authed(url: String, key: String): Request.Builder =
            Request.Builder().url(requireSafe(url)).header("Authorization", "Bearer $key")
    }
}
