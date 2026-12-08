package dev.oscar.hermes

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * In-app updates + hotfix config, from GitHub only: releases/latest of [GITHUB_REPO] (asset *.apk, versionCode in
 * the asset name) and hotfix.json on main.
 */
class UpdateManager(private val ctx: Context) : Updater {
    init { runCatching { cleanup() } }
    private val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true).build()

    override val currentCode: Int = ctx.packageManager.getPackageInfo(ctx.packageName, 0).let {
        if (Build.VERSION.SDK_INT >= 28) it.longVersionCode.toInt() else @Suppress("DEPRECATION") it.versionCode }
    override val currentName: String = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"

    /** JSON of a 2xx response; throws (network error or "HTTP <code>") so a failed check is never shown as up to date. */
    private fun fetchJson(r: Request): JSONObject =
        http.newCall(r).execute().use { if (it.isSuccessful) JSONObject(it.body!!.string()) else throw java.io.IOException("HTTP ${it.code}") }

    private fun getJson(r: Request): JSONObject? = runCatching { fetchJson(r) }.getOrNull()

    /** Newest GitHub release build if it is newer than this one, or null. */
    override suspend fun check(): UpdateInfo? = withContext(Dispatchers.IO) {
        github()?.takeIf { it.versionCode > currentCode }
    }

    private fun github(): UpdateInfo? {
        // GitHub's API rejects requests without a User-Agent (403), so the check silently found nothing before.
        val o = fetchJson(Request.Builder().url("https://api.github.com/repos/$GITHUB_REPO/releases/latest")
            .header("Accept", "application/vnd.github+json").header("User-Agent", "HermesAndroid").build())
        val assets = o.optJSONArray("assets") ?: throw java.io.IOException("release has no assets")
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i); val name = a.optString("name")
            val code = Regex("""-(\d+)\.apk$""").find(name)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            return UpdateInfo(code, o.optString("tag_name").removePrefix("v"), o.optString("body"),
                a.getString("browser_download_url"))
        }
        return null
    }

    override suspend fun hotfix(): Hotfix = withContext(Dispatchers.IO) {
        val o = getJson(Request.Builder().url("https://raw.githubusercontent.com/$GITHUB_REPO/main/hotfix.json").build())
        o?.let { runCatching { Hotfix.parse(it) }.getOrNull() } ?: Hotfix.NONE
    }

    /** Download the APK and hand it to the system installer (the user confirms). */
    override suspend fun install(u: UpdateInfo, progress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        val file = File(ctx.cacheDir, "update-${u.versionCode}.apk")
        ctx.cacheDir.listFiles()?.filter { it.name.startsWith("update") && !it.name.startsWith(file.name) }?.forEach { it.delete() }
        // Already downloaded and verified (e.g. the last install was cancelled or failed): install it again, no re-download.
        if (!(File(file.path + ".parts").exists().not() && apkOk(file, u))) {
            // Keep the CPU and Wi-Fi awake while downloading, so going to the background doesn't stall the sockets.
            val pm = ctx.getSystemService(android.os.PowerManager::class.java)
            val wake = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "hermes:update").apply { acquire(10 * 60_000L) }
            @Suppress("DEPRECATION")
            val wifi = ctx.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                ?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "hermes:update")?.apply { acquire() }
            try {
                for (pass in 0..1) {
                    Downloader.fetch(http, file, req = { Request.Builder().url(u.apkUrl).build() }, progress = progress)
                    // A corrupt file (HTML error page, bad resume) makes the installer fail: verify, else download once from scratch.
                    if (apkOk(file, u)) break
                    file.delete(); File(file.path + ".parts").delete()
                    if (pass == 1) throw ApiException("Downloaded APK is invalid; try again")
                }
            } finally { runCatching { wake.release() }; runCatching { wifi?.release() } }
        }
        progress(100)
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            file.inputStream().use { input -> s.openWrite("base.apk", 0, file.length()).use { input.copyTo(it); s.fsync(it) } }
            val intent = Intent(ctx, InstallReceiver::class.java)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(PendingIntent.getBroadcast(ctx, id, intent, flags).intentSender)
        }
        // Keep the APK: if the install fails or is cancelled, the next try reuses it. Deleted once this version runs.
    }

    /** Bytes of downloaded / partly downloaded update files in the cache. */
    override fun downloadedSize(): Long = ctx.cacheDir.listFiles()?.filter { it.name.startsWith("update") }?.sumOf { it.length() } ?: 0L

    /** Delete every downloaded or partial update file (user action). */
    override fun deleteFiles() { ctx.cacheDir.listFiles()?.filter { it.name.startsWith("update") }?.forEach { it.delete() } }

    /** Drop downloaded APKs for versions that are already installed. */
    fun cleanup() {
        ctx.cacheDir.listFiles()?.filter { f ->
            f.name.startsWith("update-") && (Regex("""update-(\d+)""").find(f.name)?.groupValues?.get(1)?.toIntOrNull() ?: 0) <= currentCode
        }?.forEach { it.delete() }
    }

    private fun apkOk(f: File, u: UpdateInfo): Boolean {
        if (!f.exists() || f.length() < 4096) return false
        val info = runCatching { ctx.packageManager.getPackageArchiveInfo(f.path, 0) }.getOrNull() ?: return false
        @Suppress("DEPRECATION")
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        return info.packageName == ctx.packageName && (u.versionCode <= 0 || code == u.versionCode.toLong())
    }

    companion object {
        const val GITHUB_REPO = "o12r/HermesAndroid"
    }
}

/** Receives installer status; launches the system confirmation screen when needed. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else intent.getParcelableExtra(Intent.EXTRA_INTENT)) ?: return
                // Android blocks starting the installer from the background: then post a tap-to-install notification.
                if (Notify.visible) context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                else Notify.installReady(context, confirm)
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            else -> android.widget.Toast.makeText(context,
                intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Install failed", android.widget.Toast.LENGTH_LONG).show()
        }
    }
}
