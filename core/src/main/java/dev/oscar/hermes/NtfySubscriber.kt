package dev.oscar.hermes

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/*
 * Phone side of the push path: the PC relay POSTs each notification to an ntfy topic
 * (Title / Priority / Tags "hermes,<kind>"), and this subscriber streams that topic while the
 * KeepAlive foreground service runs, so the alert shows even when the app's WebSocket is down.
 *
 * Settings (read by NtfyConfig): pushEnabled (Boolean, default false), pushUrl (default https://ntfy.sh),
 * pushTopic (String), pushKindReply / pushKindApproval / pushKindCron / pushKindSubagent (Boolean, default true).
 */

/** One ntfy "message" event. [kind] is the first tag that isn't "hermes" (reply|approval|cron|subagent). */
data class NtfyMessage(
    val id: String,
    val time: Long,
    val title: String,
    val message: String,
    val priority: Int,
    val tags: List<String>,
) {
    val kind: String get() = tags.firstOrNull { it != "hermes" }.orEmpty()
}

/** ntfy event name of one stream line ("open", "keepalive", "message", ...), or null if the line isn't JSON. */
fun ntfyEventName(line: String): String? =
    runCatching { JSONObject(line).optString("event").takeIf { it.isNotBlank() } }.getOrNull()

/** Parses one line of the ntfy JSON stream. Returns null for anything that isn't a "message" event with an id. */
fun parseNtfyLine(line: String): NtfyMessage? {
    if (line.isBlank()) return null
    val o = runCatching { JSONObject(line) }.getOrNull() ?: return null
    if (o.optString("event") != "message") return null
    val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
    val arr = o.optJSONArray("tags")
    val tags = if (arr == null) emptyList() else List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
    return NtfyMessage(
        id = id,
        time = o.optLong("time", 0L),
        title = o.optString("title"),
        message = o.optString("message"),
        priority = o.optInt("priority", 3),
        tags = tags,
    )
}

/**
 * Reconnect delay for the given failure count: 2 s, 4 s, 8 s, 16 s, 32 s, then 60 s cap,
 * each multiplied by a jitter factor in 0.8..1.2 and clamped to 2 s..60 s.
 * [jitter] is a value in 0..1 (injectable for tests).
 */
fun ntfyBackoffMs(attempt: Int, jitter: Double = Random.nextDouble()): Long {
    val base = (2_000L shl attempt.coerceIn(0, 5)).coerceAtMost(60_000L)
    val j = jitter.coerceIn(0.0, 1.0)
    return (base * (0.8 + 0.4 * j)).toLong().coerceIn(2_000L, 60_000L)
}

/** Stream URL: <base>/<topic>/json, with since=<id> to resume after the last delivered message. */
fun ntfySubscribeUrl(base: String, topic: String, sinceId: String?): String {
    val path = base.trimEnd('/') + "/" + topic.trim('/') + "/json"
    return if (sinceId.isNullOrBlank()) path else "$path?since=$sinceId"
}

/** Notification channel for a relay kind; unknown kinds go to the general alerts channel. */
fun ntfyChannelFor(kind: String): String = when (kind) {
    "reply" -> Notify.CH_REPLIES
    "approval" -> Notify.CH_APPROVALS
    "cron" -> Notify.CH_CRON
    "subagent" -> Notify.CH_SUBAGENTS
    else -> Notify.CH_ALERTS
}

/**
 * Push settings snapshot.
 * TODO: switch to the Store/SecureStore accessors (pushEnabled, pushUrl, pushTopic, pushKind*) once they exist;
 * until then they are read from the SharedPreferences file named [PREFS] under the names below.
 */
object NtfyConfig {
    /** Same prefs file and keys as SecureStore. */
    const val PREFS = "hermes"
    const val KEY_ENABLED = "pushEnabled"
    const val KEY_URL = "pushUrl"
    const val KEY_TOPIC = "pushTopic"
    const val DEFAULT_URL = "https://ntfy.sh"
    /** kind -> preference key of its on/off toggle (default on). */
    val KIND_KEYS = mapOf(
        "reply" to "pushKind.reply",
        "approval" to "pushKind.approval",
        "cron" to "pushKind.cron",
        "subagent" to "pushKind.subagent",
    )

    data class Snapshot(val enabled: Boolean, val base: String, val topic: String, val kinds: Map<String, Boolean>) {
        val ready: Boolean get() = enabled && base.isNotBlank() && topic.isNotBlank()
        /** Unknown kinds are always delivered. */
        fun kindOn(kind: String): Boolean = kinds[kind] ?: true
    }

    fun read(ctx: Context): Snapshot {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Snapshot(
            enabled = p.getBoolean(KEY_ENABLED, false),
            base = (p.getString(KEY_URL, DEFAULT_URL) ?: DEFAULT_URL).trim().trimEnd('/').ifBlank { DEFAULT_URL },
            topic = (p.getString(KEY_TOPIC, "") ?: "").trim().trim('/'),
            kinds = KIND_KEYS.mapValues { p.getBoolean(it.value, true) },
        )
    }
}

/** Last delivered ntfy message id per server+topic, so a reconnect resumes without replay or gaps. */
private object NtfyCursor {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ntfy", Context.MODE_PRIVATE)

    fun get(ctx: Context, cfg: NtfyConfig.Snapshot): String? {
        val p = prefs(ctx)
        if (p.getString("key", null) != cfg.base + "|" + cfg.topic) return null
        return p.getString("id", null)?.takeIf { it.isNotBlank() }
    }

    fun set(ctx: Context, cfg: NtfyConfig.Snapshot, m: NtfyMessage) {
        prefs(ctx).edit().putString("key", cfg.base + "|" + cfg.topic).putString("id", m.id).putLong("time", m.time).apply()
    }
}

/**
 * Streams the push topic and posts a notification per relay message. Owned by [KeepAliveService]:
 * [start] is idempotent; the loop re-reads [NtfyConfig] before each connection and while streaming,
 * so enabling, disabling or changing the topic takes effect without restarting the service.
 */
class NtfySubscriber(private val ctx: Context, private val scope: CoroutineScope) {
    /** Read timeout is above ntfy's keepalive interval, so a silent dead socket is detected. */
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private var job: Job? = null
    @Volatile private var activeCall: okhttp3.Call? = null

    fun start() {
        synchronized(this) {
            if (job?.isActive == true) return
            job = scope.launch { loop() }
        }
    }

    fun stop() {
        synchronized(this) { job?.cancel(); job = null }
        activeCall?.cancel()
    }

    private suspend fun loop() {
        var attempt = 0
        while (true) {
            val cfg = NtfyConfig.read(ctx)
            if (!cfg.ready) {   // disabled or no topic: poll the settings slowly, no connection
                delay(15_000)
                attempt = 0
                continue
            }
            try {
                connect(cfg) { attempt = 0 }   // returns normally when the settings changed
                continue
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // connection dropped / failed: fall through to backoff
            }
            delay(ntfyBackoffMs(attempt))
            attempt++
        }
    }

    /** One streaming connection. Throws on failure or EOF; returns when the settings change. */
    private suspend fun connect(cfg: NtfyConfig.Snapshot, onOpen: () -> Unit) {
        val url = ntfySubscribeUrl(cfg.base, cfg.topic, NtfyCursor.get(ctx, cfg)).toHttpUrlOrNull()
            ?: throw IOException("bad push URL")
        val call = http.newCall(Request.Builder().url(url).header("Accept", "application/x-ndjson").build())
        activeCall = call
        // Cancelling the coroutine must also abort the blocking socket read.
        val handle = currentCoroutineContext()[Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val src = resp.body?.source() ?: throw IOException("empty body")
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = src.readUtf8Line() ?: throw IOException("stream closed")
                    if (NtfyConfig.read(ctx) != cfg) return   // settings changed: reconnect with the new ones
                    if (ntfyEventName(line) == "open") onOpen()
                    val m = parseNtfyLine(line) ?: continue
                    NtfyCursor.set(ctx, cfg, m)
                    deliver(m, cfg)
                }
            }
        } finally {
            handle?.dispose()
            activeCall = null
        }
    }

    private fun deliver(m: NtfyMessage, cfg: NtfyConfig.Snapshot) {
        if (!cfg.kindOn(m.kind)) return
        if (Notify.visible) return                                            // app on screen: it shows the chat itself
        if (System.currentTimeMillis() - Notify.lastAlertAt < RECENT_MS) return  // a local alert just went out
        Notify.channels(ctx)
        val n = Notification.Builder(ctx, ntfyChannelFor(m.kind))
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(m.title.ifBlank { "Hermes" })
            .setContentText(m.message.take(300))
            .setStyle(Notification.BigTextStyle().bigText(m.message.take(1000)))
            .setContentIntent(Notify.openApp(ctx))
            .setAutoCancel(true)
            .build()
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify(("ntfy|" + m.id).hashCode(), n) }
    }

    companion object {
        const val RECENT_MS = 60_000L
    }
}
