package dev.oscar.hermes

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

/**
 * A protocol-2 pairing link: `hermes://pair?v=2&code=XXXX-XXXX&host=<id>&name=<name>&addr=<url>&addr=<url>...`
 * (see pair_protocol.md). Links without v=2 are not accepted.
 */
data class PairLink(val code: String, val hostId: String, val name: String, val addresses: List<String>) {
    companion object {
        private const val SCHEME = "hermes://pair"

        /** The code in display form (XXXX-XXXX). The relay ignores case, spaces and dashes. */
        fun normalizeCode(s: String): String {
            val c = s.filter { it.isLetterOrDigit() }.uppercase()
            return if (c.length == 8) c.substring(0, 4) + "-" + c.substring(4) else c
        }

        /** Parses a v2 link; null for anything else (other scheme, no v=2, no code, no address). */
        fun parse(text: String): PairLink? {
            val t = text.trim()
            if (!t.startsWith(SCHEME, ignoreCase = true)) return null
            val rest = t.substring(SCHEME.length)
            if (rest.isNotEmpty() && rest[0] != '?') return null
            val q = HashMap<String, MutableList<String>>()
            for (part in rest.removePrefix("?").split('&')) {
                if (part.isEmpty()) continue
                q.getOrPut(decode(part.substringBefore('='))) { mutableListOf() }
                    .add(decode(if (part.contains('=')) part.substringAfter('=') else ""))
            }
            if (q["v"]?.firstOrNull()?.trim() != "2") return null
            val code = normalizeCode(q["code"]?.firstOrNull().orEmpty())
            if (code.isEmpty()) return null
            val addrs = normalizeAddresses(q["addr"].orEmpty().map { Address(it) }).map { it.url }
            if (addrs.isEmpty()) return null
            return PairLink(code, q["host"]?.firstOrNull()?.trim().orEmpty(), q["name"]?.firstOrNull()?.trim().orEmpty(), addrs)
        }

        private fun decode(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
    }
}

/** Outcome of [PairClaim.claim]. [Failed.key] is a string key to show the user. */
sealed class ClaimResult {
    data class Ok(val token: String, val hostId: String, val name: String, val addresses: List<String>) : ClaimResult()
    data class Failed(val key: String) : ClaimResult()
}

/** Per-device tokens (`hdt_...`) issued by the relay's /pair/claim. They are accepted like the API key. */
object DeviceTokens {
    const val PREFIX = "hdt_"
    fun isDeviceToken(key: String): Boolean = key.startsWith(PREFIX)
}

/** Claims a pairing code: POST /pair/claim. Never logs or returns the code or the token except in [ClaimResult.Ok]. */
object PairClaim {
    private val json = "application/json".toMediaType()
    private val http by lazy { SharedHttp.client.newBuilder().callTimeout(8, TimeUnit.SECONDS).build() }

    /**
     * Tries each address of [link] in order. The first one that answers over HTTP decides the result; an address that
     * cannot be reached (or is not allowed for a Bearer token) is skipped. Blocking work runs on IO.
     */
    suspend fun claim(link: PairLink, deviceName: String, platform: String): ClaimResult = withContext(Dispatchers.IO) {
        val body = JSONObject().put("code", link.code).put("device_name", deviceName.take(64)).put("platform", platform)
            .toString().toRequestBody(json)
        var answered = false
        for (base in link.addresses) {
            val url = runCatching { RelayClient.requireSafe(base.trimEnd('/') + "/pair/claim") }.getOrNull() ?: continue
            val resp = runCatching { http.newCall(Request.Builder().url(url).post(body).build()).execute() }.getOrNull() ?: continue
            resp.use { r ->
                answered = true
                val o = runCatching { JSONObject(r.body?.string().orEmpty()) }.getOrNull()
                return@withContext when (r.code) {
                    200 -> success(o, link)
                    401 -> ClaimResult.Failed("pair_err_code")
                    429 -> ClaimResult.Failed("pair_err_rate")
                    else -> ClaimResult.Failed("pair_err_other")
                }
            }
        }
        ClaimResult.Failed(if (answered) "pair_err_other" else "pair_err_unreachable")
    }

    private fun success(o: JSONObject?, link: PairLink): ClaimResult {
        val token = o?.optString("token").orEmpty()
        if (!DeviceTokens.isDeviceToken(token)) return ClaimResult.Failed("pair_err_other")
        val h = o?.optJSONObject("host")
        val arr = h?.optJSONArray("addresses")
        val fromPc = arr?.let { a -> List(a.length()) { a.optString(it) } }.orEmpty()
        val addrs = normalizeAddresses((fromPc + link.addresses).map { Address(it) }).map { it.url }
        return ClaimResult.Ok(
            token,
            h?.optString("id").orEmpty().trim().ifEmpty { link.hostId },
            h?.optString("name").orEmpty().trim().ifEmpty { link.name },
            addrs,
        )
    }
}
