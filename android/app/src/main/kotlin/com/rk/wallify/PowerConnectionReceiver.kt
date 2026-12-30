package com.rk.wallify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Reschedules after a reboot or update. Plugging in is handled by [PlugInTrigger]. */
class PowerConnectionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.d("Wallify", "PowerConnectionReceiver received action: $action")

        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                WorkerLogger.i(context, "PowerReceiver", "System boot or package update completed")
                val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
                val autoEnabled = prefs.getBoolean("flutter.autoWallpaperEnabled", false)
                if (autoEnabled) {
                    WorkManagerExt.scheduleAutoChange(context)
                }
            }
        }
    }
}
