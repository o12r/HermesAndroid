package dev.oscar.hermes

import org.json.JSONArray
import org.json.JSONObject

/** One readable part of the PC power estimate, e.g. "CPU package" from the RAPL energy counter. */
data class PcPowerPart(val name: String, val watts: Double, val source: String)

/**
 * Whole-PC power from GET /pc/stats "power". [watts] is the SUM of the readable parts only and is always shown as an
 * estimate. [missing] lists the sources the relay could not read (shown inside the (i) dialog only).
 */
data class PcPower(val available: Boolean, val watts: Double?, val parts: List<PcPowerPart>, val missing: List<String>) {
    companion object {
        fun fromJson(j: JSONObject?): PcPower? {
            if (j == null) return null
            val parts = j.optJSONArray("parts")?.let { a ->
                List(a.length()) { i ->
                    a.getJSONObject(i).let { p -> PcPowerPart(p.optString("name"), p.optDouble("watts", 0.0), p.optString("source")) }
                }
            } ?: emptyList()
            val missing = j.optJSONArray("sources_missing")?.let { a -> List(a.length()) { i -> a.optString(i) } } ?: emptyList()
            val total: Double? = if (j.isNull("watts_total_estimate")) null
                else j.optDouble("watts_total_estimate", Double.NaN).takeIf { !it.isNaN() }
            return PcPower(j.optBoolean("available", false) && total != null, total, parts, missing)
        }
    }
}

/** One point of GET /pc/power/history: [t] epoch milliseconds, [watts] the estimate at that time. */
data class PcPowerPoint(val t: Long, val watts: Double)

fun pcPowerHistoryFromJson(a: JSONArray): List<PcPowerPoint> =
    List(a.length()) { i -> a.getJSONObject(i).let { PcPowerPoint(it.optLong("t", 0L), it.optDouble("watts", 0.0)) } }
