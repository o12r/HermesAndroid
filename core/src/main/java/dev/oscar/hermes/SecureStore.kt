package dev.oscar.hermes

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** Settings; the per-device tokens (hosts) are AES-GCM encrypted with a non-exportable AndroidKeyStore key. */
class SecureStore(ctx: Context) : Store {
    private val prefs = ctx.getSharedPreferences("hermes", Context.MODE_PRIVATE)
    override fun historyTurns(): Int = prefs.getInt("historyTurns", 5).coerceIn(3, 30)
    override fun setHistoryTurns(v: Int) { prefs.edit().putInt("historyTurns", v.coerceIn(3, 30)).apply() }
    override fun keyCombos(): List<String> = (prefs.getString("keyCombos", "") ?: "").split("\n").filter { it.isNotBlank() }
    override fun setKeyCombos(v: List<String>) { prefs.edit().putString("keyCombos", v.joinToString("\n")).apply() }

    /** "system" | "light" | "dark" | "black" */
    override var clock: String
        get() = prefs.getString("clock", "system")!!
        set(v) = prefs.edit().putString("clock", v).apply()
    /** Settings > Appearance: max panes side by side in landscape (1..3). */
    var splitPanes: Int
        get() = prefs.getInt("split_panes", 2).coerceIn(1, 3)
        set(v) { prefs.edit().putInt("split_panes", v.coerceIn(1, 3)).apply() }
    /** Settings > Appearance: one tab row above all split panes (true) or one per pane (false). */
    var globalTabs: Boolean
        get() = prefs.getBoolean("global_tabs", false)
        set(v) { prefs.edit().putBoolean("global_tabs", v).apply() }
    /** Settings > Appearance: "Recent" group on top of the Sessions page. */
    /** Appearance font (see AppFonts); empty = default. */
    var appFont: String
        get() = prefs.getString("app_font", "") ?: ""
        set(v) { prefs.edit().putString("app_font", v).apply() }
    var forceLandscapeImages: Boolean
        get() = prefs.getBoolean("force_landscape_images", false)
        set(v) { prefs.edit().putBoolean("force_landscape_images", v).apply() }
    var showRecent: Boolean
        get() = prefs.getBoolean("show_recent", false)
        set(v) { prefs.edit().putBoolean("show_recent", v).apply() }
    var recentCount: Int
        get() = prefs.getInt("recent_count", 10)
        set(v) { prefs.edit().putInt("recent_count", v).apply() }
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
    override fun profileCache(hostId: String): List<Pair<String, String>> =
        prefs.getString("profileCache.$hostId", "").orEmpty().lines().filter { it.isNotBlank() }
            .map { it.substringBefore('\t') to it.substringAfter('\t', "") }
    override fun setProfileCache(hostId: String, v: List<Pair<String, String>>) =
        prefs.edit().putString("profileCache.$hostId", v.joinToString("\n") { it.first + "\t" + it.second.replace('\n', ' ') }).apply()
    /** Last session list + project tree per host and profile (JSON), so the session page opens instantly. */
    override fun lastOpenedRaw(): String? = prefs.getString("last_opened", null)
    override fun setLastOpenedRaw(v: String) { prefs.edit().putString("last_opened", v).apply() }
    override fun openTabsRaw(): String? = prefs.getString("open_tabs", null)
    override fun expandLevel(): Int = prefs.getInt("expand_level", 1)
    override fun setExpandLevel(v: Int) { prefs.edit().putInt("expand_level", v).apply() }
    override fun setOpenTabsRaw(v: String) { prefs.edit().putString("open_tabs", v).apply() }
    override fun snap(hostId: String, profile: String): String? = prefs.getString("snap_${hostId}_$profile", null)
    override fun setSnap(hostId: String, profile: String, json: String) =
        prefs.edit().putString("snap_${hostId}_$profile", json).apply()
    override fun ctxCache(hostId: String, profile: String): String? = prefs.getString("ctx_${hostId}_$profile", null)
    override fun setCtxCache(hostId: String, profile: String, json: String) =
        prefs.edit().putString("ctx_${hostId}_$profile", json).apply()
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
    /** Insertion order, oldest first (so the 500 cap drops the oldest). */
    private fun mediaList(): List<String> =
        prefs.getString("media_done_list", null)?.lines()?.filter { it.isNotEmpty() } ?: emptyList()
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
    /** User-chosen profile order (names) per host; profiles not listed follow alphabetically. */
    override fun profileOrder(hostId: String): List<String> =
        prefs.getString("profileOrder.$hostId", "").orEmpty().lines().filter { it.isNotBlank() }
    override fun setProfileOrder(hostId: String, v: List<String>) =
        prefs.edit().putString("profileOrder.$hostId", v.joinToString("\n")).apply()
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
    /** Stored as "hostId<TAB>profile<TAB>session id" lines (key pinnedSessH). */
    override fun pinnedSessions(): List<SessionRef> =
        prefs.getString("pinnedSessH", "").orEmpty().lines().filter { it.isNotBlank() }.mapNotNull { l ->
            l.split('\t', limit = 3).takeIf { it.size == 3 }?.let { SessionRef(it[0], it[1], it[2]) }
        }
    override fun setPinnedSessions(v: List<SessionRef>) {
        prefs.edit().putString("pinnedSessH", v.distinct().joinToString("\n") { it.hostId + "\t" + it.profile + "\t" + it.id }).apply()
    }
    /** Host-wide model, key "model.<host>" ("provider|model", "" = server default). */
    override fun modelFor(hostId: String): String = prefs.getString("model.$hostId", "")!!
    override fun setModelFor(hostId: String, v: String) = prefs.edit().putString("model.$hostId", v).apply()
    /** Host-wide effort, key "effort.<host>"; blank = the global default. */
    override fun effortFor(hostId: String): String = prefs.getString("effort.$hostId", "")!!.takeIf { it.isNotBlank() } ?: defaultEffort()
    override fun setEffortFor(hostId: String, v: String) = prefs.edit().putString("effort.$hostId", v).apply()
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
    /** Outbox entries already handled on this phone, per host, so a file is shown once. */
    override fun inboxSeen(hostId: String, key: String): Boolean =
        prefs.getStringSet(inboxSeenKey(hostId), emptySet())!!.contains(key)
    override fun markInboxSeen(hostId: String, key: String) {
        val k = inboxSeenKey(hostId)
        val seen = prefs.getStringSet(k, emptySet())!!.toMutableSet()
        seen.add(key)
        while (seen.size > 300) seen.remove(seen.first())
        prefs.edit().putStringSet(k, seen).apply()
    }
    private fun inboxSeenKey(hostId: String): String = "inboxSeen.$hostId"
    override fun sessionModel(id: String): String? = prefs.getString("smodel.$id", null)
    override fun setSessionModel(id: String, v: String) = prefs.edit().putString("smodel.$id", v).apply()
    override fun sessionEffort(id: String): String? = prefs.getString("seffort.$id", null)
    override fun setSessionEffort(id: String, v: String) = prefs.edit().putString("seffort.$id", v).apply()
    override fun defaultEffort(): String = prefs.getString("effortDefault", "")!!.takeIf { it in EFFORTS } ?: ""
    override fun setDefaultEffort(v: String) = prefs.edit().putString("effortDefault", v).apply()

    /** True when at least one host has an API key (a paired device). */
    override val paired get() = hostsList().any { it.apiKey.isNotEmpty() }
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
                k == "model.$hostId" || k == "effort.$hostId") e.remove(k)
        }
        e.apply()
        setActiveAddress(hostId, null)
        setPinnedSessions(pinnedSessions().filter { it.hostId != hostId })
    }

    /** Decrypted hosts (cached). Null = the stored blob cannot be read; it is then never overwritten silently. */
    private var hostCache: List<Host>? = null
    /** Transient: the address of each host that answered last. Key = host id ("" when there is no host). */
    private val activeAddrs = java.util.concurrent.ConcurrentHashMap<String, String>()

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
    private fun saveHosts(list: List<Host>) {
        val e = prefs.edit()
        if (readHosts() == null) prefs.getString(HOSTS_KEY, null)?.let { e.putString("hostsKeptAside." + System.currentTimeMillis(), it) }
        e.putString(HOSTS_KEY, encrypt(Host.listToJson(list)))
        e.commit()
        hostCache = list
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
        val EFFORTS = Store.EFFORTS
        /** Fallback until the PC's profile list has been fetched once. */
        val PROFILES = listOf("default")
    }
}
