package dev.oscar.hermes

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts the keep-alive service after a reboot or an app update, when the user had it on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED && intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (ctx.getSharedPreferences("keepalive", Context.MODE_PRIVATE).getBoolean("on", false)) KeepAliveService.start(ctx)
    }
}
