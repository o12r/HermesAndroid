package dev.oscar.hermes

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject

/**
 * Optional feature: read-only Admin page (skills, memory, toolsets, dashboard plugins, usage) fed by the PC
 * relay's GET /dash/<path> endpoints, plus a top-bar button and a Settings group as entry points.
 */
class AdminFeature : UiFeature {
    override val id = "admin"
    lateinit var hub: ChatController
    private val api by lazy { AdminApi(hub) }

    /** Last response per (profile, /dash path), see [key]; kept so flipping between sections does not refetch. */
    val data = mutableStateMapOf<String, AdminResp>()
    var loadingPath by mutableStateOf<String?>(null)
        private set
    /** Bumped by refresh / entering the page; the page refetches on change. */
    var reloadKey by mutableStateOf(0)
        private set

    override fun attach(hub: ChatController) { this.hub = hub }
    override fun hasPage(kind: String) = kind == "admin"
    override fun pageTitleKey(kind: String) = if (kind == "admin") Str.admin else null
    override fun pageIcon(kind: String): ImageVector? = if (kind == "admin") Icons.Default.AdminPanelSettings else null
    override fun pageEntered(kind: String) { if (kind == "admin") reloadKey++ }
    override fun close() {}

    /** Cache key for one dashboard path of one profile (or of [ADMIN_ALL_PROFILES]) on one host. */
    fun key(path: String, profile: String, hostId: String) = hostId + "|" + profile + "|" + path

    /** Last profile picked on the Admin page, per host (memory only): the page opens on it again. */
    private val lastProfile = HashMap<String, String>()
    fun rememberProfile(hostId: String, profile: String) { lastProfile[hostId] = profile }

    /** Profiles of [hostId] in the user's order: that host's own list, else its cache. Never another host's list. */
    fun profilesOf(hostId: String): List<String> {
        val ordered = hub.conn.connection(hostId)?.orderedProfiles?.map { it.first }.orEmpty()
        return ordered.ifEmpty { hub.profilesOf(hostId) }
    }

    /** Page default for [hostId]: the last pick there, else ALL profiles of the host. */
    fun defaultProfile(hostId: String): String = lastProfile[hostId] ?: ADMIN_ALL_PROFILES

    /** Fetch one section of [profile] on [hostId] unless it is cached and already good. [ADMIN_ALL_PROFILES] merges every profile. */
    internal suspend fun load(path: String, profile: String, hostId: String, force: Boolean = false) {
        val k = key(path, profile, hostId)
        if (!force && data[k]?.ok == true) return
        loadingPath = path
        try {
            data[k] = if (profile == ADMIN_ALL_PROFILES) aggregate(path, hostId) else api.get(path, profile, hostId)
        } finally { loadingPath = null }
    }

    /**
     * [path] of every profile of [hostId], fetched in parallel and merged; every item carries its "profile".
     * A profile that fails keeps its cached answer. With no cache it is skipped and named in the result's error text.
     */
    private suspend fun aggregate(path: String, hostId: String): AdminResp = coroutineScope {
        val names = profilesOf(hostId).ifEmpty { listOf("default") }
        val answers = names.map { p -> async { p to api.get(path, p, hostId) } }.awaitAll()
        val parts = ArrayList<Pair<String, Any>>()
        val skipped = ArrayList<String>()
        var lastError: AdminResp? = null
        for ((p, r) in answers) {
            val fresh = if (r.ok) parseJson(r.body) else null
            if (fresh != null) {
                data[key(path, p, hostId)] = r
                parts.add(p to fresh)
                continue
            }
            val cached = data[key(path, p, hostId)]?.takeIf { it.ok }?.let { parseJson(it.body) }
            if (cached != null) parts.add(p to cached) else { skipped.add(p); lastError = r }
        }
        if (parts.isEmpty()) return@coroutineScope lastError ?: AdminResp(0, "", "")
        val merged: Any = if (path == "analytics/usage") mergeUsage(parts.mapNotNull { it.second as? JSONObject }, skipped)
            else mergeSection(parts)
        AdminResp(200, merged.toString(), skipped.joinToString(", "))
    }

    private fun parseJson(body: String): Any? = runCatching {
        val t = body.trimStart()
        if (t.startsWith("[")) JSONArray(t) else JSONObject(t)
    }.getOrNull()

    /** Arrays concatenate, objects merge key by key (nested objects get the profile in each key); items get their "profile". */
    private fun mergeSection(parts: List<Pair<String, Any>>): Any {
        if (parts.first().second is JSONArray) {
            val out = JSONArray()
            parts.forEach { (p, v) -> (v as? JSONArray)?.let { a -> for (i in 0 until a.length()) out.put(labelled(a.opt(i), p, "")) } }
            return out
        }
        val out = JSONObject()
        parts.forEach { (p, v) ->
            val o = v as? JSONObject ?: return@forEach
            for (k in o.keys().asSequence().toList()) {
                when (val x = o.get(k)) {
                    is JSONArray -> {
                        val acc = out.optJSONArray(k) ?: JSONArray().also { out.put(k, it) }
                        for (i in 0 until x.length()) acc.put(labelled(x.opt(i), p, k))
                    }
                    is JSONObject -> {
                        val acc = out.optJSONObject(k) ?: JSONObject().also { out.put(k, it) }
                        for (sk in x.keys().asSequence().toList()) acc.put("$sk ($p)", x.get(sk))
                    }
                    is Boolean -> out.put(k, out.optBoolean(k, false) || x)
                    else -> if (out.optString(k).isBlank()) out.put(k, x)
                }
            }
        }
        return out
    }

    /** One merged item: objects get their "profile"; log lines (key "lines") get a "[profile] " prefix. */
    private fun labelled(item: Any?, profile: String, key: String): Any? = when (item) {
        is JSONObject -> item.put("profile", profile)
        is String -> if (key == "lines") "[$profile] $item" else item
        else -> item
    }

    /** Uncached GET of a section for [profile]: the per-profile switch state in the toggle dialog. */
    internal suspend fun fetchFresh(path: String, profile: String, hostId: String): AdminResp = api.get(path, profile, hostId)

    /** name -> enabled for every item of one section of one profile on one host; remembered so dialogs open instantly and later dialogs of the same profile need no fetch. */
    private val stateCache = HashMap<String, Map<String, Boolean>>()
    internal fun cachedStates(path: String, profile: String, hostId: String): Map<String, Boolean>? = stateCache["$hostId|$path|$profile"]

    /** Fetches (and caches) the states of [hostId]; null on failure. */
    internal suspend fun fetchStates(path: String, profile: String, hostId: String): Pair<Map<String, Boolean>?, AdminResp> {
        val r = api.get(path, profile, hostId)
        if (!r.ok) return null to r
        val a = runCatching { r.arr() }.getOrNull() ?: return null to r
        val m = HashMap<String, Boolean>()
        for (i in 0 until a.length()) a.optJSONObject(i)?.let { o -> val n = o.optString("name"); if (n.isNotBlank()) m[n] = o.optBoolean("enabled") }
        stateCache["$hostId|$path|$profile"] = m
        return m to r
    }
    internal fun bumpReload() { reloadKey++ }

    /**
     * Enables/disables one skill (skills/toggle) or toolset (tools/toolsets/<name>) on the PC for [profile].
     * On success the cached section of that profile is dropped, so the list refetches on screen.
     */
    internal suspend fun setEnabled(isSkill: Boolean, name: String, profile: String, enabled: Boolean, hostId: String, reload: Boolean = true): AdminResp {
        val r = if (isSkill) api.put("skills/toggle", profile, JSONObject().put("name", name).put("enabled", enabled), hostId)
            else api.put("tools/toolsets/" + name, profile, JSONObject().put("enabled", enabled), hostId)
        if (r.ok) {
            val sec = if (isSkill) "skills" else "tools/toolsets"
            data.remove(key(sec, profile, hostId))
            data.remove(key(sec, ADMIN_ALL_PROFILES, hostId))
            (stateCache["$hostId|$sec|$profile"] as? MutableMap<String, Boolean>)?.put(name, enabled)
            if (reload) reloadKey++
        }
        return r
    }

    /** Installed plugins per profile ("hostId|profile"), each labelled with its profile; a failed profile keeps its last list. */
    private val pluginsByProfile = mutableStateMapOf<String, List<JSONObject>>()
    /** Profile -> error of the last plugins fetch that failed for it. */
    val pluginsErrors = mutableStateMapOf<String, String>()
    var pluginsAllBusy by mutableStateOf(false)
        private set

    /** Merged plugin list of the ALL view; null until at least one profile has answered. */
    fun pluginsAll(hostId: String, profiles: List<String>): List<JSONObject>? =
        if (profiles.none { pluginsByProfile.containsKey(hostId + "|" + it) }) null
        else profiles.flatMap { pluginsByProfile[hostId + "|" + it].orEmpty() }

    /** Loads the installed plugins of every profile in parallel (the ALL view of the plugins section). */
    suspend fun loadPluginsAll(hostId: String, profiles: List<String>) {
        pluginsAllBusy = true
        pluginsErrors.clear()
        try {
            coroutineScope {
                profiles.map { p -> async { p to fetchPluginsOf(hostId, p) } }.awaitAll().forEach { (p, res) ->
                    res.onSuccess { list -> pluginsByProfile[hostId + "|" + p] = list.map { JSONObject(it.toString()).put("profile", p) } }
                        .onFailure { e -> pluginsErrors[p] = e.message ?: e.javaClass.simpleName }
                }
            }
        } finally { pluginsAllBusy = false }
    }

    private suspend fun fetchPluginsOf(hostId: String, profile: String): Result<List<JSONObject>> = try {
        Result.success(hub.skp.fetchPlugins(hostId, profile))
    } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }

    /** Forget everything and refetch (refresh button / pull). */
    fun refresh() { data.clear(); reloadKey++ }

    @Composable override fun Page(vm: ChatViewModel, kind: String) { AdminScreen(vm) }

    /** Offered as a pin (Settings long-press) for the top bar; shown there only while this module is on. */
    override fun pinItems() = listOf(PinItem("admin", R.string.admin, Icons.Default.AdminPanelSettings) { it.openPage("admin") })

    /** Settings group card, in the same style as the other Settings cards. */
    @Composable override fun Slot(vm: ChatViewModel, name: String) {
        if (name != "settings.groups") return
        SettingsGroupCard(vm, "admin", R.string.admin, Icons.Default.AdminPanelSettings, stringResource(R.string.admin_summary)) {
            vm.c.openPage("admin")
        }
    }
}

val ChatController.admin: AdminFeature get() = feature<AdminFeature>()!!

/** "All profiles" view sentinel: never sent to the relay; profile names cannot contain '*', so it never clashes with a real profile. */
internal const val ADMIN_ALL_PROFILES = "*all*"

private val USAGE_TOTAL_KEYS = listOf("total_input", "total_output", "total_cache_read", "total_reasoning",
    "total_estimated_cost", "total_actual_cost", "total_sessions", "total_api_calls")
private val DAILY_KEYS = listOf("input_tokens", "output_tokens", "cache_read_tokens", "reasoning_tokens",
    "estimated_cost", "actual_cost", "sessions", "api_calls")
private val MODEL_KEYS = listOf("input_tokens", "output_tokens", "estimated_cost", "sessions", "api_calls")
private val COST_KEYS = setOf("total_estimated_cost", "total_actual_cost", "estimated_cost", "actual_cost")

/** Adds one numeric field of [src] into [acc] (costs as double, counts as long). */
private fun addNum(acc: JSONObject, k: String, src: JSONObject) {
    if (k in COST_KEYS) acc.put(k, acc.optDouble(k, 0.0) + src.optDouble(k, 0.0))
    else acc.put(k, acc.optLong(k, 0L) + src.optLong(k, 0L))
}

/**
 * Sums analytics/usage responses in the same shape the usage page renders: totals summed, daily merged by day
 * (ascending), by_model merged by model (sorted by name). [skipped] profile names are kept for a note.
 */
internal fun mergeUsage(list: List<JSONObject>, skipped: List<String>): JSONObject {
    val totals = JSONObject()
    val days = java.util.TreeMap<String, JSONObject>()
    val models = java.util.TreeMap<String, JSONObject>()
    for (o in list) {
        o.optJSONObject("totals")?.let { t -> USAGE_TOTAL_KEYS.forEach { addNum(totals, it, t) } }
        o.optJSONArray("daily")?.let { a ->
            (0 until a.length()).forEach { i ->
                val d = a.optJSONObject(i) ?: return@forEach
                val day = d.optString("day")
                val acc = days.getOrPut(day) { JSONObject().put("day", day) }
                DAILY_KEYS.forEach { addNum(acc, it, d) }
            }
        }
        o.optJSONArray("by_model")?.let { a ->
            (0 until a.length()).forEach { i ->
                val m = a.optJSONObject(i) ?: return@forEach
                val name = m.optString("model")
                val acc = models.getOrPut(name) { JSONObject().put("model", name) }
                MODEL_KEYS.forEach { addNum(acc, it, m) }
            }
        }
    }
    val dailyArr = JSONArray()
    days.values.forEach { dailyArr.put(it) }
    val modelArr = JSONArray()
    models.values.forEach { modelArr.put(it) }
    val skippedArr = JSONArray()
    skipped.forEach { skippedArr.put(it) }
    return JSONObject()
        .put("period_days", list.firstOrNull()?.optInt("period_days", 30) ?: 30)
        .put("totals", totals)
        .put("daily", dailyArr)
        .put("by_model", modelArr)
        .put("skipped", skippedArr)
}
