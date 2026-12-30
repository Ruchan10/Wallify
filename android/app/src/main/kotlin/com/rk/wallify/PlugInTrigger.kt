package com.rk.wallify

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/**
 * Changes the wallpaper each time the phone starts charging, when the user turned
 * that on. Since Android 8 apps aren't told about ACTION_POWER_CONNECTED unless
 * they are running, so this waits with work that needs charging. That work would
 * run again at once if it were queued while still plugged in, so after each change
 * a periodic check looks for the phone being unplugged before queueing it again.
 */
object PlugInTrigger {
    private const val CHANGE_WORK = "wallify_plug_in_change"
    private const val UNPLUG_WORK = "wallify_wait_for_unplug"

    /** Applies the current settings. Safe to call at any time. */
    fun update(context: Context) {
        val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("flutter.autoWallpaperEnabled", false) ||
            !prefs.getBoolean("flutter.changeOnPlugIn", false)
        ) {
            cancel(context)
        } else if (WallpaperUtils.isDeviceCharging(context)) {
            // Turning this on while charging isn't plugging in. A change that is
            // already queued or running is left alone.
            waitForUnplug(context)
        } else {
            arm(context)
        }
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).run {
            cancelUniqueWork(CHANGE_WORK)
            cancelUniqueWork(UNPLUG_WORK)
        }
    }

    internal fun arm(context: Context) {
        val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val folderOnly = prefs.getString("flutter.wallpaperSource", "toppicks") == "folder"
        val request = OneTimeWorkRequestBuilder<WallpaperBackgroundWorker>()
            .setInputData(workDataOf(WallpaperBackgroundWorker.KEY_PLUG_IN to true))
            .setConstraints(
                Constraints.Builder()
                    .setRequiresCharging(true)
                    .setRequiredNetworkType(if (folderOnly) NetworkType.NOT_REQUIRED else NetworkType.CONNECTED)
                    .build()
            )
            .build()
        WorkManager.getInstance(context).run {
            enqueueUniqueWork(CHANGE_WORK, ExistingWorkPolicy.REPLACE, request)
            cancelUniqueWork(UNPLUG_WORK)
        }
        WorkerLogger.i(context, "PlugIn", "Will change the wallpaper when plugged in")
    }

    internal fun waitForUnplug(context: Context) {
        val request = PeriodicWorkRequestBuilder<UnplugWorker>(15, TimeUnit.MINUTES)
            .setInitialDelay(15, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(UNPLUG_WORK, ExistingPeriodicWorkPolicy.KEEP, request)
    }
}

class UnplugWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        if (!WallpaperUtils.isDeviceCharging(applicationContext)) PlugInTrigger.update(applicationContext)
        return Result.success()
    }
}
