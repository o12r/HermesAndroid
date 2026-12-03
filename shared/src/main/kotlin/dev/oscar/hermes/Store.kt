package dev.oscar.hermes

import org.json.JSONObject

/** Persistent settings and caches the controller needs; Android backs it with SharedPreferences + Keystore, desktop with its own store. */
interface Store {
    var profile: String
    var relayUrl: String
    var lanUrl: String
    /** Ordered relay addresses (first = main). Replaces the old relay + LAN pair. */
    var servers: List<String>
    var allowLan: Boolean
    var apiKey: String?
    val hasKey: Boolean
    var activeRelay: String?
    fun relayBase(): String
    var clock: String
    var theme: String
    var powerMode: String
    var fontScale: Float
    var lang: String
    var lastUpdateCheck: Long
    /** Phone push (ntfy): the PC relay publishes a generic alert to the topic while no phone is connected; the KeepAlive subscriber shows it. Off by default. */
    var pushEnabled: Boolean
        get() = false
        set(v) {}
    /** ntfy server base URL. */
    var pushUrl: String
        get() = "https://ntfy.sh"
        set(v) {}
    /** ntfy topic (letters, digits, - and _). Blank = none. */
    var pushTopic: String
        get() = ""
        set(v) {}
    /** Per-event push switch; kind is one of Store.PUSH_KINDS. On by default. */
    fun pushKindOn(kind: String): Boolean = true
    fun setPushKindOn(kind: String, on: Boolean) {}
    /** Runtime switch of an optional feature module (Settings → modules); on unless the user turned it off. */
    fun featureEnabled(id: String): Boolean = true
    fun setFeatureEnabled(id: String, on: Boolean) {}
    /** Reply notifications with an inline Reply box when a reply finishes in the background (Settings → connection). On by default. */
    fun replyNotifyOn(): Boolean = true
    fun setReplyNotifyOn(on: Boolean) {}
    /** Turns loaded on open and per older batch when scrolling up (Settings > Appearance), 3..30. */
    fun historyTurns(): Int = 5
    fun setHistoryTurns(v: Int) {}
    /** Ids of Settings groups / feature entries pinned to the top bar, in pin order (see TopPins). */
    fun pinnedTop(): List<String> = emptyList()
    fun setPinnedTop(ids: List<String>) {}
    /** Sessions pinned to the top of the session list, as "profile<TAB>session id" keys in pin order. */
    fun pinnedSessionKeys(): List<String> = emptyList()
    fun setPinnedSessionKeys(keys: List<String>) {}
    /** Saved PC key chords ("ctrl+alt+f10") for the PC page buttons. */
    fun keyCombos(): List<String> = emptyList()
    fun setKeyCombos(v: List<String>) {}
    var hotfixRelay: String?
    /** Optional name per server address ("Home PC"), keyed by the normalised address. Kept apart from [servers] so the list format stays. */
    fun serverNotes(): Map<String, String> = emptyMap()
    fun setServerNotes(v: Map<String, String>) {}
    var profileCache: List<Pair<String, String>>
    var profileOrder: List<String>
    fun snap(profile: String): String?
    fun setSnap(profile: String, json: String)
    fun ctxCache(profile: String): String?
    fun setCtxCache(profile: String, json: String)
    fun mediaDone(key: String): Boolean
    fun markMedia(key: String)
    fun unmarkMedia(key: String)
    fun replyStat(sid: String, text: String): List<Float?>?
    fun setReplyStat(sid: String, text: String, v: List<Float?>)
    fun replyStatsJson(sid: String): JSONObject
    fun mergeReplyStats(sid: String, other: JSONObject)
    fun modelFor(profile: String): String
    fun setModelFor(profile: String, v: String)
    fun effortFor(profile: String): String
    fun setEffortFor(profile: String, v: String)
    /** Host-wide model/effort (key "<host>"): one value for every profile of the host; the profile argument is ignored. */
    fun modelFor(hostId: String, profile: String): String = modelFor(profile)
    fun setModelFor(hostId: String, profile: String, v: String) = setModelFor(profile, v)
    fun effortFor(hostId: String, profile: String): String = effortFor(profile)
    fun setEffortFor(hostId: String, profile: String, v: String) = setEffortFor(profile, v)
    /** Last opened chat as "hostId\tprofile\tprojectId" (projectId may be empty). Persisted by the platform; default = not kept. */
    fun lastOpenedRaw(): String? = null
    fun setLastOpenedRaw(v: String) {}

    /** One global default thinking effort; used by a profile/chat with no effort of its own. "" = server default. */
    fun defaultEffort(): String = ""
    fun setDefaultEffort(v: String) {}
    fun sessionModel(id: String): String?
    fun setSessionModel(id: String, v: String)
    fun sessionEffort(id: String): String?
    fun setSessionEffort(id: String, v: String)
    fun sessionFiles(id: String): List<Triple<String, String, Long>>
    fun upsertSessionFile(id: String, name: String, uri: String, at: Long = 0L)
    fun inboxSeen(key: String): Boolean
    fun markInboxSeen(key: String)
    /** Outbox entries already handled on one host (hostId "" = active host). Default: the global set. */
    fun inboxSeen(hostId: String, key: String): Boolean = inboxSeen(key)
    fun markInboxSeen(hostId: String, key: String) = markInboxSeen(key)
    // ---- multi-host (hosts own addresses + one API key; per-host caches) ----
    /** All hosts as JSON (Host.listToJson, keys included). The store encrypts them at rest; invalid JSON on set is ignored. */
    var hostsJson: String
    /** Host selected for the per-host screens; unknown or unset = first host. */
    var activeHostId: String?
    /** Per-host session list + project tree JSON (see snap/ctxCache for the legacy first-host shims). */
    fun snap(hostId: String, profile: String): String?
    fun setSnap(hostId: String, profile: String, json: String)
    fun ctxCache(hostId: String, profile: String): String?
    fun setCtxCache(hostId: String, profile: String, json: String)
    /** Last transcript window of one chat (JSON), per host, profile and session. Null = none. */
    fun transcriptCache(hostId: String, profile: String, sid: String): String? = null
    fun setTranscriptCache(hostId: String, profile: String, sid: String, json: String) {}
    fun profileOrder(hostId: String): List<String>
    fun setProfileOrder(hostId: String, v: List<String>)
    fun profileCache(hostId: String): List<Pair<String, String>>
    fun setProfileCache(hostId: String, v: List<Pair<String, String>>)
    /** Pinned sessions of one host as "profile<TAB>session id" keys, in pin order. */
    fun pinnedSessionKeys(hostId: String): List<String>
    fun setPinnedSessionKeys(hostId: String, keys: List<String>)
    /** Pinned sessions of every host, in pin order. */
    fun pinnedSessions(): List<SessionRef>
    fun setPinnedSessions(v: List<SessionRef>)
    /** The address of a host that answered last (transient, not persisted). */
    fun activeAddress(hostId: String): String?
    fun setActiveAddress(hostId: String, url: String?)
    /** Drops every stored cache, pin and transient address of a removed host. */
    fun forgetHost(hostId: String)
    companion object {
        val EFFORTS = listOf("", "none", "minimal", "low", "medium", "high", "xhigh", "max")
        /** Event kinds with their own push switch (reply done, approval/clarify, cron done, sub-agent done/failed). */
        val PUSH_KINDS = listOf("reply", "approval", "cron", "subagent")
    }
}
