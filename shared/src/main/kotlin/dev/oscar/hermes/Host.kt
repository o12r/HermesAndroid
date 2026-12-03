package dev.oscar.hermes

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One address of a PC relay (e.g. "http://100.x.y.z:8765"), with an optional name ("Home PC"). */
data class Address(val url: String, val note: String? = null)

/**
 * A physical PC running the relay. It owns one API key shared by all its addresses and an ordered
 * list of addresses (fallbacks: the first reachable one is used). [name] blank = derive from the relay.
 */
data class Host(val id: String, val name: String, val apiKey: String, val addresses: List<Address>,
    /** The PC's stable id from a protocol-2 pair link; blank when unknown. Used to merge a re-paired PC. */
    val pcHostId: String = "",
    /** The PC refused this host's device token: the host must pair again. */
    val revoked: Boolean = false,
) {

    fun toJson(): JSONObject {
        val arr = JSONArray()
        addresses.forEach { arr.put(JSONObject().put("url", it.url).put("note", it.note.orEmpty())) }
        return JSONObject().put("id", id).put("name", name).put("apiKey", apiKey).put("addresses", arr).put("pcHostId", pcHostId).put("revoked", revoked)
    }

    companion object {
        /** JSON array of hosts. The result holds API keys in clear: the store encrypts it at rest. */
        fun listToJson(hosts: List<Host>): String {
            val arr = JSONArray()
            hosts.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }

        /** Parses a host list; null when the text is not one (the caller must keep its old data). */
        fun listFromJson(s: String): List<Host>? = try {
            val arr = JSONArray(s)
            val out = ArrayList<Host>(arr.length())
            for (i in 0 until arr.length()) out.add(fromJson(arr.getJSONObject(i)) ?: return null)
            out
        } catch (e: Exception) {
            null
        }

        fun fromJson(o: JSONObject): Host? {
            val id = o.optString("id").trim()
            if (id.isEmpty()) return null
            val arr = o.optJSONArray("addresses") ?: JSONArray()
            val addrs = ArrayList<Address>()
            for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                addrs.add(Address(a.optString("url"), a.optString("note")))
            }
            return Host(id, o.optString("name").trim(), o.optString("apiKey").trim(), normalizeAddresses(addrs), o.optString("pcHostId").trim(), o.optBoolean("revoked"))
        }
    }
}

/** Points at one session of one host (pins and per-session state need the host to be unambiguous). */
data class SessionRef(val hostId: String, val profile: String, val id: String)

fun newHostId(): String = UUID.randomUUID().toString()

/** Canonical form of an address: trimmed, no trailing slash. */
fun normalizeUrl(u: String): String = u.trim().trimEnd('/')

/** Trims and normalises each address, drops blank urls and duplicates (the first one wins), blank notes become null. */
fun normalizeAddresses(list: List<Address>): List<Address> =
    list.map { Address(normalizeUrl(it.url), it.note?.trim()?.takeIf { n -> n.isNotEmpty() }) }
        .filter { it.url.isNotBlank() }
        .distinctBy { it.url }

/** "192.168.1.5:8765" from "http://192.168.1.5:8765/x" (used as a fallback name). */
fun hostLabelOf(url: String): String = url.substringAfter("://").substringBefore('/').ifBlank { url }

/** The name to show for a host: its own name, else the relay's /health host, else the first address. */
fun Host.displayName(healthHost: String? = null): String {
    if (name.isNotBlank()) return name
    val h = healthHost?.trim() ?: ""
    if (h.isNotEmpty()) return h
    addresses.firstOrNull()?.let { return hostLabelOf(it.url) }
    return id.take(8)
}
