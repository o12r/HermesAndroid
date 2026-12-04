package dev.oscar.hermes

import org.json.JSONObject

/** Resolution + refresh rate of a PC agent screen (SudoVDA virtual monitor). */
data class AgentScreenMode(val w: Int, val h: Int, val hz: Int) {
    override fun toString() = "${w}x$h@$hz"

    companion object {
        /** Same bounds as hermes-vdisplay MODE_LIMITS / the relay: 320..7680 x 240..4320, 1..500 Hz. */
        val W_RANGE = 320..7680
        val H_RANGE = 240..4320
        val HZ_RANGE = 1..500
        val PRESETS = listOf(
            AgentScreenMode(1280, 800, 30), AgentScreenMode(1280, 720, 30), AgentScreenMode(1920, 1080, 30),
            AgentScreenMode(1920, 1080, 60), AgentScreenMode(2560, 1440, 60), AgentScreenMode(3840, 2160, 60),
            AgentScreenMode(1920, 1080, 120), AgentScreenMode(2560, 1440, 144),
        )

        /** null when any value is missing or out of range. */
        fun of(w: Int?, h: Int?, hz: Int?): AgentScreenMode? =
            if (w != null && h != null && hz != null && w in W_RANGE && h in H_RANGE && hz in HZ_RANGE) AgentScreenMode(w, h, hz) else null

        fun fromJson(o: JSONObject?): AgentScreenMode? =
            o?.takeIf { it.has("w") && it.has("h") && it.has("hz") }?.let { of(it.optInt("w"), it.optInt("h"), it.optInt("hz")) }
    }
}

/** Answer of the relay's /vdisplay/mode and /vdisplay/status: [error] set when it failed (driver refused, no agent screen, ...). */
data class AgentScreenResult(val ok: Boolean, val mode: AgentScreenMode?, val error: String?, val warning: String? = null)

/** Relay call shared by phone + desktop: POST /vdisplay/mode {session, w, h, hz}. Blocking: call from IO. */
fun RelayClient.setAgentScreenMode(session: String, mode: AgentScreenMode): AgentScreenResult =
    agentScreenCall("/vdisplay/mode", JSONObject().put("session", session).put("w", mode.w).put("h", mode.h).put("hz", mode.hz))

/** The current mode of [session]'s agent screen (null mode + no error when it is off). Blocking. */
fun RelayClient.agentScreenStatus(session: String): AgentScreenResult =
    agentScreenCall("/vdisplay/status", JSONObject().put("session", session))

private fun RelayClient.agentScreenCall(path: String, body: JSONObject): AgentScreenResult = try {
    http.newCall(request(path, body)).execute().use { r ->
        val o = runCatching { JSONObject(r.body?.string().orEmpty()) }.getOrDefault(JSONObject())
        val err = o.optString("error").takeIf { it.isNotBlank() } ?: if (r.code == 404) "relay too old (no /vdisplay/mode)" else if (!r.isSuccessful && !o.has("ok")) "HTTP ${r.code}" else null
        AgentScreenResult(err == null && o.optBoolean("ok", true), AgentScreenMode.fromJson(o.optJSONObject("agent_mode")), err,
            o.optString("warning").takeIf { it.isNotBlank() })
    }
} catch (e: Exception) { AgentScreenResult(false, null, e.message ?: e.javaClass.simpleName) }
