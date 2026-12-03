package dev.oscar.hermes

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** Settings; the API key is AES-GCM encrypted with a non-exportable AndroidKeyStore key. */
class SecureStore(ctx: Context) : Store {
    private val prefs = ctx.getSharedPreferences("hermes", Context.MODE_PRIVATE)
    override fun historyTurns(): Int = prefs.getInt("historyTurns", 5).coerceIn(3, 30)
    override fun setHistoryTurns(v: Int) { prefs.edit().putInt("historyTurns", v.coerceIn(3, 30)).apply() }
    override fun keyCombos(): List<String> = (prefs.getString("keyCombos", "") ?: "").split("\n").filter { it.isNotBlank() }
    override fun setKeyCombos(v: List<String>) { prefs.edit().putString("keyCombos", v.joinToString("\n")).apply() }

    /** Shim over the active host: relayUrl = its first address, lanUrl = its second. No built-in address: an empty list is valid. */
    override var relayUrl: String
        get() = activeHostOrNull()?.addresses?.firstOrNull()?.url ?: ""
        set(v) = setAddrAt(0, v)
    /** "system" | "light" | "dark" | "black" */
    override var clock: String
        get() = prefs.getString("clock", "system")!!
        set(v) = prefs.edit().putString("clock", v).apply()
    override var allowLan: Boolean
        get() = prefs.getBoolean("allow_lan_http", false)
        set(v) { prefs.edit().putBoolean("allow_lan_http", v).apply(); ApiClient.allowLanHttp = v }
    override var theme: String
        get() = prefs.getString("theme", "system")!!
        set(v) = prefs.edit().putString("theme", v).apply()
    /** "balanced" | "saver": background power use (ping interval, wake lock, polling). */
    override var powerMode: String
        get() = prefs.getString("powerMode", "balanced")!!
        set(v) = prefs.edit().putString("powerMode", v).apply()
    /** "system" | "en" | "zh" */
    /** UI text scale, 0.8..1.5 (on top of the system font size). */
    override var fontScale: Float
        get() = prefs.getFloat("fontScale", 1f)
        set(v) = prefs.edit().putFloat("fontScale", v.coerceIn(0.5f, 1.5f)).apply()
    /** Last profile list scanned from the PC ("name\tdescription" lines): shim over the active host. */
    override var profileCache: List<Pair<String, String>>
        get() = profileCache(activeId())
        set(v) = setProfileCache(activeId(), v)
    override fun profileCache(hostId: String): List<Pair<String, String>> =
        prefs.getString("profileCache.$hostId", "").orEmpty().lines().filter { it.isNotBlank() }
            .map { it.substringBefore('\t') to it.substringAfter('\t', "") }
    override fun setProfileCache(hostId: String, v: List<Pair<String, String>>) =
        putWithMirror(hostId, "profileCache.$hostId", "profileCache",
            v.joinToString("\n") { it.first + "\t" + it.second.replace('\n', ' ') })
    /** Last session list + project tree per profile (JSON), so the session page opens instantly. Shims over the active host. */
    override fun lastOpenedRaw(): String? = prefs.getString("last_opened", null)
    override fun setLastOpenedRaw(v: String) { prefs.edit().putString("last_opened", v).apply() }
    override fun snap(profile: String): String? = snap(activeId(), profile)
    override fun setSnap(profile: String, json: String) = setSnap(activeId(), profile, json)
    override fun ctxCache(profile: String): String? = ctxCache(activeId(), profile)
    override fun setCtxCache(profile: String, json: String) = setCtxCache(activeId(), profile, json)
    override fun snap(hostId: String, profile: String): String? = prefs.getString("snap_${hostId}_$profile", null)
    override fun setSnap(hostId: String, profile: String, json: String) =
        putWithMirror(hostId, "snap_${hostId}_$profile", "snap_$profile", json)
    override fun ctxCache(hostId: String, profile: String): String? = prefs.getString("ctx_${hostId}_$profile", null)
    override fun setCtxCache(hostId: String, profile: String, json: String) =
        putWithMirror(hostId, "ctx_${hostId}_$profile", "ctx_$profile", json)
    /** Transcript window per chat, so an open chat shows before the network answers. Keeps the newest TX_MAX chats. */
    override fun transcriptCache(hostId: String, profile: String, sid: String): String? = prefs.getString(txKey(hostId, profile, sid), null)
    override fun setTranscriptCache(hostId: String, profile: String, sid: String, json: String) {
        val key = txKey(hostId, profile, sid)
        val all = listOf(key) + txIndex().filter { it != key }
        val e = prefs.edit().putString(key, json).putString(TX_INDEX, all.take(TX_MAX).joinToString("\n"))
        all.drop(TX_MAX).forEach { e.remove(it) }
        e.apply()
    }
    private fun txKey(hostId: String, profile: String, sid: String) = "tx_${hostId}_${profile}_$sid"
    private fun txIndex(): List<String> = prefs.getString(TX_INDEX, "").orEmpty().lines().filter { it.isNotBlank() }
    private val TX_INDEX = "txIndex"
    private val TX_MAX = 50
    /** MEDIA:<path> lines already handed to the relay (key = session|path), so reloading history does not resend them. */
    override fun mediaDone(key: String): Boolean = mediaList().contains(key)
    override fun markMedia(key: String) {
        val l = mediaList().filter { it != key } + key
        prefs.edit().putString("media_done_list", l.takeLast(500).joinToString("\n")).apply()
    }
    override fun unmarkMedia(key: String) { prefs.edit().putString("media_done_list", mediaList().filter { it != key }.joinToString("\n")).apply() }
    /** Insertion order, oldest first (so the 500 cap drops the oldest). Reads the old unordered set once, until the first write. */
    private fun mediaList(): List<String> =
        prefs.getString("media_done_list", null)?.lines()?.filter { it.isNotEmpty() }
            ?: prefs.getStringSet("media_done", emptySet())!!.toList()
    /** Per-reply token/speed stats, kept per session (key = hash of the reply text) so history keeps showing them. */
    override fun replyStat(sid: String, text: String): List<Float?>? = runCatching {
        val a = org.json.JSONObject(prefs.getString("mstat_$sid", "{}")!!).optJSONArray(text.hashCode().toString()) ?: return null
        List(4) { if (a.isNull(it)) null else a.getDouble(it).toFloat() }
    }.getOrNull()
    override fun setReplyStat(sid: String, text: String, v: List<Float?>) {
        val o = runCatching { org.json.JSONObject(prefs.getString("mstat_$sid", "{}")!!) }.getOrDefault(org.json.JSONObject())
        while (o.length() >= 300) o.remove(o.keys().next())
        o.put(text.hashCode().toString(), org.json.JSONArray(v.map { it ?: org.json.JSONObject.NULL }))
        prefs.edit().putString("mstat_$sid", o.toString()).apply()
    }
    /** Every reply stat this device holds for [sid], as the relay's JSON ({key: [4 numbers|null]}). */
    override fun replyStatsJson(sid: String): org.json.JSONObject = runCatching { org.json.JSONObject(prefs.getString("mstat_$sid", "{}")!!) }.getOrDefault(org.json.JSONObject())
    /** Adds stats other devices recorded (keeps this device's own on a clash). */
    override fun mergeReplyStats(sid: String, other: org.json.JSONObject) {
        val o = replyStatsJson(sid); var changed = false
        other.keys().forEach { k -> if (!o.has(k)) { o.put(k, other.get(k)); changed = true } }
        while (o.length() > 300) o.remove(o.keys().next())
        if (changed) prefs.edit().putString("mstat_$sid", o.toString()).apply()
    }
    /** User-chosen profile order (names); profiles not listed follow alphabetically. Shim over the active host. */
    override var profileOrder: List<String>
        get() = profileOrder(activeId())
        set(v) = setProfileOrder(activeId(), v)
    override fun profileOrder(hostId: String): List<String> =
        prefs.getString("profileOrder.$hostId", "").orEmpty().lines().filter { it.isNotBlank() }
    override fun setProfileOrder(hostId: String, v: List<String>) =
        putWithMirror(hostId, "profileOrder.$hostId", "profileOrder", v.joinToString("\n"))
    override var lang: String
        get() = prefs.getString("lang", "system")!!
        set(v) = prefs.edit().putString("lang", v).apply()
    override var lastUpdateCheck: Long
        get() = prefs.getLong("lastUpdateCheck", 0)
        set(v) = prefs.edit().putLong("lastUpdateCheck", v).apply()
    /** Optional feature modules the user left on (default) or off, so a switch needs no restart. */
    override fun featureEnabled(id: String): Boolean = prefs.getBoolean("feature." + id, true)
    override fun setFeatureEnabled(id: String, on: Boolean) { prefs.edit().putBoolean("feature." + id, on).apply() }
    /** Pinned top-bar entries, newline-separated in pin order. */
    override fun pinnedTop(): List<String> = prefs.getString("pinnedTop", "")!!.lines().filter { it.isNotBlank() }
    override fun setPinnedTop(ids: List<String>) { prefs.edit().putString("pinnedTop", ids.distinct().joinToString("\n")).apply() }
    /** Pinned sessions as "profile<TAB>session id" lines of the active host, in pin order. */
    override fun pinnedSessionKeys(): List<String> = pinnedSessionKeys(activeId())
    override fun setPinnedSessionKeys(keys: List<String>) = setPinnedSessionKeys(activeId(), keys)
    override fun pinnedSessionKeys(hostId: String): List<String> =
        pinnedSessions().filter { it.hostId == hostId }.map { it.profile + "\t" + it.id }
    override fun setPinnedSessionKeys(hostId: String, keys: List<String>) {
        val others = pinnedSessions().filter { it.hostId != hostId }
        val mine = keys.mapNotNull { k -> k.split('\t', limit = 2).takeIf { it.size == 2 }?.let { SessionRef(hostId, it[0], it[1]) } }
        setPinnedSessions(others + mine)
    }
    /** Stored as "hostId<TAB>profile<TAB>session id" lines (key pinnedSessH); the legacy key pinnedSess mirrors the first host. */
    override fun pinnedSessions(): List<SessionRef> =
        prefs.getString("pinnedSessH", "").orEmpty().lines().filter { it.isNotBlank() }.mapNotNull { l ->
            l.split('\t', limit = 3).takeIf { it.size == 3 }?.let { SessionRef(it[0], it[1], it[2]) }
        }
    override fun setPinnedSessions(v: List<SessionRef>) {
        val all = v.distinct()
        val first = hostsList().firstOrNull()?.id.orEmpty()
        prefs.edit()
            .putString("pinnedSessH", all.joinToString("\n") { it.hostId + "\t" + it.profile + "\t" + it.id })
            .putString("pinnedSess", all.filter { first.isNotEmpty() && it.hostId == first }.joinToString("\n") { it.profile + "\t" + it.id })
            .apply()
    }
    /** Relay URL from the hotfix config. Not used for the server list or as a fallback; nothing reads it now. */
    override var hotfixRelay: String?
        get() = prefs.getString("hotfixRelay", null)
        set(v) = prefs.edit().putString("hotfixRelay", v).apply()
    /** Optional LAN address of the PC relay, tried when the main (Tailscale) URL doesn't answer. */
    /** Shim over the active host's second address (never adds to the server list when unset). */
    override var lanUrl: String
        get() = activeHostOrNull()?.addresses?.getOrNull(1)?.url ?: ""
        set(v) = setAddrAt(1, v)
    /** Shim over the active host's address list (creates the first host when there is none). */
    override var servers: List<String>
        get() = activeHostOrNull()?.addresses?.map { it.url } ?: emptyList()
        set(v) {
            val urls = v.map { normalizeUrl(it) }.filter { it.isNotEmpty() }.distinct()
            mutateActive(create = urls.isNotEmpty()) { h ->
                h.copy(addresses = normalizeAddresses(urls.map { u -> Address(u, h.addresses.firstOrNull { it.url == u }?.note) }))
            }
        }
    /** Names per server address of the active host, {address: name}; a blank name is not stored. */
    override fun serverNotes(): Map<String, String> =
        (activeHostOrNull()?.addresses ?: emptyList()).mapNotNull { a -> a.note?.let { a.url to it } }.toMap()
    override fun setServerNotes(v: Map<String, String>) {
        val m = v.entries.associate { normalizeUrl(it.key) to it.value }
        mutateActive(create = m.isNotEmpty()) { h ->
            h.copy(addresses = h.addresses.map { a -> a.copy(note = m[a.url]?.trim()?.takeIf { n -> n.isNotEmpty() }) })
        }
    }
    /** The address of the active host that answered last (not persisted). */
    override var activeRelay: String?
        get() = activeAddress(activeId())
        set(v) = setActiveAddress(activeId(), v)
    override fun relayBase(): String = activeRelay ?: relayUrl
    override var profile: String
        get() = prefs.getString("profile", "default")!!
        set(v) = prefs.edit().putString("profile", v).apply()

    /** "provider|model" or "" = server default; stored per profile. */
    override fun modelFor(profile: String): String = prefs.getString("model.$profile", "")!!
    override fun setModelFor(profile: String, v: String) = prefs.edit().putString("model.$profile", v).apply()
    /** Host-wide model, key "model.<host>": one value for every profile of the host; the profile argument is ignored.
     *  A saved host key (even "" = server default) wins. Migration when absent: see [migratedValue]. */
    override fun modelFor(hostId: String, profile: String): String =
        prefs.getString("model.$hostId", null) ?: migratedValue("model", hostId, profile)?.also { setModelFor(hostId, profile, it) } ?: ""
    override fun setModelFor(hostId: String, profile: String, v: String) = prefs.edit().putString("model.$hostId", v).apply()
    /** Migration source for a host-wide value: the first non-blank per-profile value of [hostId] (sorted by key), else the legacy profile-only value. */
    private fun migratedValue(kind: String, hostId: String, profile: String): String? {
        for (k in prefs.all.keys.filter { it.startsWith("$kind.$hostId.") }.sorted())
            prefs.getString(k, null)?.takeIf { it.isNotBlank() }?.let { return it }
        return prefs.getString("$kind.$profile", null)?.takeIf { it.isNotBlank() }
    }
    /** Files saved from the Inbox into a session: (name, content Uri). Kept so they show again when the chat reloads. */
    override fun sessionFiles(id: String): List<Triple<String, String, Long>> = runCatching {
        val a = org.json.JSONArray(prefs.getString("files.$id", "[]")!!)
        (0 until a.length()).map { a.getJSONObject(it).let { o -> Triple(o.getString("name"), o.getString("uri"), o.optLong("ts", 0L)) } }
    }.getOrDefault(emptyList())
    /** Add or replace (by name) a file in a session. An empty [uri] means the file is still on the PC. */
    override fun upsertSessionFile(id: String, name: String, uri: String, at: Long) {
        val a = runCatching { org.json.JSONArray(prefs.getString("files.$id", "[]")!!) }.getOrDefault(org.json.JSONArray())
        val out = org.json.JSONArray()
        var ts = if (at > 0) at else System.currentTimeMillis()   // when the file arrived; kept when the entry is replaced so the card stays where it was
        for (i in 0 until a.length()) a.getJSONObject(i).let { if (it.getString("name") != name) out.put(it) else if (it.optLong("ts", 0L) > 0) ts = it.getLong("ts") }
        out.put(org.json.JSONObject().put("name", name).put("uri", uri).put("ts", ts))
        prefs.edit().putString("files.$id", out.toString()).apply()
    }
    /** Outbox entries already handled on this phone, per host, so a file is shown once. Legacy shims = active host. */
    override fun inboxSeen(key: String): Boolean = inboxSeen(activeId(), key)
    override fun markInboxSeen(key: String) = markInboxSeen(activeId(), key)
    override fun inboxSeen(hostId: String, key: String): Boolean {
        migrateInboxSeen()
        return prefs.getStringSet(inboxSeenKey(hostId), emptySet())!!.contains(key)
    }
    override fun markInboxSeen(hostId: String, key: String) {
        migrateInboxSeen()
        val k = inboxSeenKey(hostId)
        val seen = prefs.getStringSet(k, emptySet())!!.toMutableSet()
        seen.add(key)
        while (seen.size > 300) seen.remove(seen.first())
        prefs.edit().putStringSet(k, seen).apply()
    }
    private fun inboxSeenKey(hostId: String): String = if (hostId.isEmpty()) "inboxSeen" else "inboxSeen.$hostId"
    /**
     * The old global set moves to the first host once (entries written as "hostId|key" go to that host).
     * Waits until a host exists. The global key stays as the rollback copy.
     */
    private fun migrateInboxSeen() {
        if (prefs.getBoolean(INBOX_MIGRATED_KEY, false)) return
        val hosts = hostsList()
        val first = hosts.firstOrNull()?.id ?: return
        val perHost = HashMap<String, MutableSet<String>>()
        for (k in prefs.getStringSet("inboxSeen", emptySet())!!) {
            val prefix = k.substringBefore('|', "")
            if (prefix.isNotEmpty() && hosts.any { it.id == prefix }) perHost.getOrPut(prefix) { mutableSetOf() }.add(k.substringAfter('|'))
            else perHost.getOrPut(first) { mutableSetOf() }.add(k)
        }
        val e = prefs.edit()
        for ((hid, set) in perHost) e.putStringSet(inboxSeenKey(hid), set)
        e.putBoolean(INBOX_MIGRATED_KEY, true).commit()
    }
    override fun sessionModel(id: String): String? = prefs.getString("smodel.$id", null)
    override fun setSessionModel(id: String, v: String) = prefs.edit().putString("smodel.$id", v).apply()
    override fun sessionEffort(id: String): String? = prefs.getString("seffort.$id", null)
    override fun setSessionEffort(id: String, v: String) = prefs.edit().putString("seffort.$id", v).apply()
    /** A blank per-profile effort means "not chosen": such a profile follows the global default effort. */
    override fun effortFor(profile: String): String = prefs.getString("effort.$profile", "").takeIf { !it.isNullOrBlank() } ?: defaultEffort()
    override fun defaultEffort(): String = prefs.getString("effortDefault", "")!!.takeIf { it in EFFORTS } ?: ""
    override fun setDefaultEffort(v: String) = prefs.edit().putString("effortDefault", v).apply()
    override fun setEffortFor(profile: String, v: String) = prefs.edit().putString("effort.$profile", v).apply()
    /** Host-wide effort, key "effort.<host>": one value for every profile; the profile argument is ignored. A blank host key = the global default. */
    override fun effortFor(hostId: String, profile: String): String {
        if (prefs.contains("effort.$hostId")) return prefs.getString("effort.$hostId", "")!!.takeIf { it.isNotBlank() } ?: defaultEffort()
        return migratedValue("effort", hostId, profile)?.also { setEffortFor(hostId, profile, it) } ?: defaultEffort()
    }
    override fun setEffortFor(hostId: String, profile: String, v: String) = prefs.edit().putString("effort.$hostId", v).apply()

    /** Shim over the active host's API key (creates the first host when there is none). */
    override var apiKey: String?
        get() = activeHostOrNull()?.apiKey?.takeIf { it.isNotEmpty() }
        set(v) = mutateActive(create = !v.isNullOrBlank()) { h -> h.copy(apiKey = v?.trim() ?: "") }
    override val hasKey get() = activeHostOrNull()?.apiKey?.isNotEmpty() == true
    /** Reply notifications with an inline Reply box (default on); off = the plain "replied" alert. */
    override fun replyNotifyOn(): Boolean = prefs.getBoolean("replyNotify", true)
    override fun setReplyNotifyOn(on: Boolean) { prefs.edit().putBoolean("replyNotify", on).apply() }
    /** Phone push (ntfy) settings; the KeepAlive subscriber reads these. */
    override var pushEnabled: Boolean
        get() = prefs.getBoolean("pushEnabled", false)
        set(v) = prefs.edit().putBoolean("pushEnabled", v).apply()
    override var pushUrl: String
        get() = prefs.getString("pushUrl", null)?.takeIf { it.isNotBlank() } ?: "https://ntfy.sh"
        set(v) = prefs.edit().putString("pushUrl", v.trim().trimEnd('/')).apply()
    override var pushTopic: String
        get() = prefs.getString("pushTopic", "")!!
        set(v) = prefs.edit().putString("pushTopic", v.trim()).apply()
    override fun pushKindOn(kind: String): Boolean = prefs.getBoolean("pushKind.$kind", true)
    override fun setPushKindOn(kind: String, on: Boolean) { prefs.edit().putBoolean("pushKind.$kind", on).apply() }

    // ---- hosts ----
    override var hostsJson: String
        get() = Host.listToJson(hostsList())
        set(v) {
            val l = if (v.isBlank()) emptyList<Host>() else Host.listFromJson(v) ?: return
            saveHosts(l)
        }
    override var activeHostId: String?
        get() = activeHostOrNull()?.id
        set(v) { prefs.edit().putString(ACTIVE_KEY, v).apply() }
    override fun activeAddress(hostId: String): String? = activeAddrs[hostId]
    override fun setActiveAddress(hostId: String, url: String?) {
        if (url.isNullOrBlank()) activeAddrs.remove(hostId) else activeAddrs[hostId] = url
    }
    override fun forgetHost(hostId: String) {
        if (hostId.isEmpty()) return
        val e = prefs.edit()
        for (k in prefs.all.keys) {
            if (k.startsWith("snap_${hostId}_") || k.startsWith("ctx_${hostId}_") || k.startsWith("tx_${hostId}_") ||
                k == "profileOrder.$hostId" || k == "profileCache.$hostId" || k == inboxSeenKey(hostId) ||
                k == "model.$hostId" || k == "effort.$hostId" || k.startsWith("model.${hostId}.") || k.startsWith("effort.${hostId}.")) e.remove(k)
        }
        e.apply()
        setActiveAddress(hostId, null)
        setPinnedSessions(pinnedSessions().filter { it.hostId != hostId })
    }

    /** Decrypted hosts (cached). Null = the stored blob cannot be read; it is then never overwritten silently. */
    private var hostCache: List<Host>? = null
    /** Transient: the address of each host that answered last. Key = host id ("" when there is no host). */
    private val activeAddrs = java.util.concurrent.ConcurrentHashMap<String, String>()

    init { migrateHosts() }

    private fun readHosts(): List<Host>? {
        hostCache?.let { return it }
        val blob = prefs.getString(HOSTS_KEY, null) ?: return emptyList<Host>().also { hostCache = it }
        val parsed = runCatching { Host.listFromJson(decrypt(blob)) }.getOrNull() ?: return null
        hostCache = parsed
        return parsed
    }
    private fun hostsList(): List<Host> = readHosts().orEmpty()
    private fun activeHostOrNull(): Host? {
        val l = hostsList()
        return l.firstOrNull { it.id == prefs.getString(ACTIVE_KEY, null) } ?: l.firstOrNull()
    }
    /** Id used for per-profile caches and transient state; "" when there is no host yet. */
    private fun activeId(): String = activeHostOrNull()?.id ?: ""
    private fun isFirstHost(hostId: String): Boolean = hostId.isNotEmpty() && hostsList().firstOrNull()?.id == hostId

    private fun saveHosts(list: List<Host>) {
        val e = prefs.edit()
        if (readHosts() == null) prefs.getString(HOSTS_KEY, null)?.let { e.putString("hostsKeptAside." + System.currentTimeMillis(), it) }
        e.putString(HOSTS_KEY, encrypt(Host.listToJson(list)))
        mirrorLegacy(e, list)
        e.commit()
        hostCache = list
    }

    /** Applies [f] to the active host; with [create] and no host yet, makes one first. */
    private fun mutateActive(create: Boolean, f: (Host) -> Host) {
        val cur = activeHostOrNull() ?: run {
            if (!create) return
            Host(newHostId(), "", "", emptyList()).also { prefs.edit().putString(ACTIVE_KEY, it.id).apply() }
        }
        val l = hostsList().toMutableList()
        val i = l.indexOfFirst { it.id == cur.id }
        if (i < 0) l.add(f(cur)) else l[i] = f(cur)
        saveHosts(l)
    }

    private fun setAddrAt(idx: Int, url: String) =
        mutateActive(create = normalizeUrl(url).isNotEmpty()) { h -> h.copy(addresses = withAddr(h.addresses, idx, url)) }

    private fun withAddr(list: List<Address>, idx: Int, url: String): List<Address> {
        val u = normalizeUrl(url)
        val out = list.toMutableList()
        val old = out.getOrNull(idx)
        when {
            u.isEmpty() -> if (old != null) out.removeAt(idx)
            old != null -> out[idx] = Address(u, old.note)
            else -> out.add(Address(u))
        }
        return normalizeAddresses(out)
    }

    /** Writes a per-host key; for the first host also the legacy key, so one release can roll back. */
    private fun putWithMirror(hostId: String, key: String, legacy: String, value: String?) {
        val e = prefs.edit()
        if (value == null) e.remove(key) else e.putString(key, value)
        if (isFirstHost(hostId)) { if (value == null) e.remove(legacy) else e.putString(legacy, value) }
        e.apply()
    }

    /** Legacy keys (servers, relayUrl, lanUrl, serverNotes, apiKeyEnc) follow the first host. */
    private fun mirrorLegacy(e: SharedPreferences.Editor, list: List<Host>) {
        val f = list.firstOrNull()
        val urls = f?.addresses?.map { it.url } ?: emptyList()
        e.putString("servers", urls.joinToString("\n"))
            .putString("relayUrl", urls.getOrNull(0) ?: "")
            .putString("lanUrl", urls.getOrNull(1) ?: "")
        val notes = JSONObject()
        f?.addresses?.forEach { a -> a.note?.let { notes.put(a.url, it) } }
        e.putString("serverNotes", notes.toString())
        if (f == null || f.apiKey.isEmpty()) e.remove("apiKeyEnc") else e.putString("apiKeyEnc", encrypt(f.apiKey))
    }

    private fun legacyServers(): List<String> {
        val s = prefs.getString("servers", null)
        val raw = s?.split("\n") ?: listOf(prefs.getString("relayUrl", "") ?: "", prefs.getString("lanUrl", "") ?: "")
        return normalizeAddresses(raw.map { Address(it) }).map { it.url }
    }

    private fun legacyNotes(): Map<String, String> = runCatching {
        val o = JSONObject(prefs.getString("serverNotes", "{}") ?: "{}")
        o.keys().asSequence().associate { normalizeUrl(it) to o.optString(it) }.filterValues { it.isNotBlank() }
    }.getOrDefault(emptyMap())

    /**
     * One-time move of the legacy keys into one host. Idempotent: the flag is set in the same commit as the new data.
     * Legacy keys stay in place as the rollback copy. An unreadable hosts blob is kept under hostsKeptAside.* (never dropped).
     */
    private fun migrateHosts() {
        if (prefs.getBoolean(MIGRATED_KEY, false)) return
        runCatching {
            val e = prefs.edit()
            val hadBlob = prefs.contains(HOSTS_KEY)
            if (hadBlob && readHosts() != null) {
                prefs.edit().putBoolean(MIGRATED_KEY, true).commit()
                return@runCatching
            }
            if (hadBlob) {
                prefs.getString(HOSTS_KEY, null)?.let { e.putString("hostsKeptAside." + System.currentTimeMillis(), it) }
                e.remove(HOSTS_KEY)
            }
            val urls = legacyServers()
            val key = prefs.getString("apiKeyEnc", null)?.let { runCatching { decrypt(it) }.getOrNull() } ?: ""
            if (urls.isNotEmpty() || key.isNotEmpty() || prefs.contains("apiKeyEnc")) {
                val notes = legacyNotes()
                val h = Host(newHostId(), "", key, normalizeAddresses(urls.map { Address(it, notes[it]) }))
                val list = listOf(h)
                e.putString(HOSTS_KEY, encrypt(Host.listToJson(list))).putString(ACTIVE_KEY, h.id)
                mirrorLegacy(e, list)
                for (k in prefs.all.keys) {
                    val v = prefs.all[k] as? String ?: continue
                    if (k.startsWith("snap_")) e.putString("snap_${h.id}_" + k.removePrefix("snap_"), v)
                    if (k.startsWith("ctx_")) e.putString("ctx_${h.id}_" + k.removePrefix("ctx_"), v)
                }
                e.putString("profileOrder.${h.id}", prefs.getString("profileOrder", "") ?: "")
                e.putString("profileCache.${h.id}", prefs.getString("profileCache", "") ?: "")
                val pins = (prefs.getString("pinnedSess", "") ?: "").lines().filter { it.isNotBlank() }
                e.putString("pinnedSessH", pins.joinToString("\n") { h.id + "\t" + it })
            }
            e.putBoolean(MIGRATED_KEY, true).commit()
        }
        hostCache = null
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val ct = c.doFinal(plain.toByteArray())
        return Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
    }

    private fun decrypt(s: String): String {
        val (iv, ct) = s.split(":").map { Base64.decode(it, Base64.NO_WRAP) }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
        return String(c.doFinal(ct))
    }

    companion object {
        const val ALIAS = "hermes_api_key"
        const val HOSTS_KEY = "hostsEnc"
        const val ACTIVE_KEY = "activeHostId"
        const val MIGRATED_KEY = "hostsMigrated"
        const val INBOX_MIGRATED_KEY = "inboxSeenMigrated"
        val EFFORTS = Store.EFFORTS
        /** Fallback until the PC's profile list has been fetched once. */
        val PROFILES = listOf("default")
    }
}
