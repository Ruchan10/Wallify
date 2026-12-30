package com.rk.wallify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.WallpaperManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.random.Random
import org.json.JSONArray
import java.util.*
import java.text.SimpleDateFormat
import androidx.core.graphics.scale
import android.graphics.Bitmap
import org.json.JSONObject
import androidx.palette.graphics.Palette
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector.ObjectDetectorOptions
import com.google.mediapipe.tasks.vision.facedetector.FaceDetector
import com.google.mediapipe.tasks.vision.facedetector.FaceDetector.FaceDetectorOptions
import android.graphics.RectF

object WallpaperUtils {
    // Written by the Flutter side (shared_preferences prefixes its keys).
    private const val CACHED_PATHS_KEY = "flutter.cachedWallpaperPaths"
    private const val LEGACY_CACHED_PATHS_KEY = "cachedWallpaperPaths"
    private val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")

    private var cachedObjectDetector: ObjectDetector? = null
    private var cachedFaceDetector: FaceDetector? = null
    private var objectDetectorFailed = false
    private var faceDetectorFailed = false

    private const val FOCUS_TAG = "FocusDetect"
    private const val DETECTION_MAX_DIM = 1280

    /** How a wallpaper change attempt ended. */
    enum class ChangeResult { CHANGED, SKIPPED, BUSY, OFFLINE, FAILED }

    // One change at a time. The periodic worker, Change Now, the widget, the
    // notification and the app shortcut can fire together, and each would
    // otherwise apply a wallpaper of its own.
    private val changeLock = ReentrantLock()
    private const val CHANGE_WAIT_MINUTES = 3L

    /** Epoch millis of the last change. Native only, so no "flutter." prefix. */
    private const val LAST_CHANGE_MILLIS_KEY = "lastWallpaperChangeMillis"

    /** Downloads failing in a row before a run stops trying the network. */
    private const val MAX_NETWORK_FAILURES = 3
    private const val PLUG_IN_QUIET_MILLIS = 5 * 60_000L

    const val CHANGE_NOTIFICATION_ID = 1001

    /** The running change's current step, for the Change Now button; null when idle. */
    @Volatile
    var changeStatus: String? = null
        private set

    /** Logs to logcat and to the in-app worker log screen. */
    private fun focusLog(context: Context, message: String) {
        Log.d(FOCUS_TAG, message)
        WorkerLogger.i(context, FOCUS_TAG, message)
    }

    /**
     * Real screen size in physical pixels, portrait-oriented. Falls back to the
     * values stored by the Flutter side, then to 1080x1920.
     */
    internal fun getScreenSize(context: Context): Pair<Int, Int> {
        try {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            val display = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                return Pair(
                    minOf(metrics.widthPixels, metrics.heightPixels),
                    maxOf(metrics.widthPixels, metrics.heightPixels)
                )
            }
        } catch (e: Exception) {
            WorkerLogger.w(context, FOCUS_TAG, "Could not read display metrics: ${e.message}")
        }

        val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        fun readInt(key: String): Int? = when (val v = prefs.all[key]) {
            is Int -> v
            is Long -> v.toInt()
            is String -> v.toIntOrNull()
            else -> null
        }
        val w = readInt("flutter.deviceWidth")
        val h = readInt("flutter.deviceHeight")
        if (w != null && h != null && w > 0 && h > 0) {
            WorkerLogger.w(context, FOCUS_TAG, "Using saved screen size ${w}x$h")
            return Pair(minOf(w, h), maxOf(w, h))
        }
        WorkerLogger.w(context, FOCUS_TAG, "Screen size unknown, defaulting to 1080x1920")
        return Pair(1080, 1920)
    }

    private fun getObjectDetector(context: Context): ObjectDetector? {
        if (objectDetectorFailed) return null
        if (cachedObjectDetector == null) {
            try {
                val baseOptions = BaseOptions.builder()
                    .setModelAssetPath("efficientdet_lite0.tflite")
                    .build()
                val options = ObjectDetectorOptions.builder()
                    .setBaseOptions(baseOptions)
                    .setMaxResults(5)
                    .setScoreThreshold(0.3f)
                    .setRunningMode(RunningMode.IMAGE)
                    .build()
                cachedObjectDetector = ObjectDetector.createFromOptions(context, options)
                focusLog(context, "Object detector model loaded")
            } catch (e: Throwable) {
                WorkerLogger.e(context, FOCUS_TAG, "Object detector not available: ${e.message}")
                Log.w("Wallify", "Object detector not available: ${e.message}")
                objectDetectorFailed = true
                return null
            }
        }
        return cachedObjectDetector
    }

    private fun getFaceDetector(context: Context): FaceDetector? {
        if (faceDetectorFailed) return null
        if (cachedFaceDetector == null) {
            try {
                val baseOptions = BaseOptions.builder()
                    .setModelAssetPath("blaze_face_short_range.tflite")
                    .build()
                val options = FaceDetectorOptions.builder()
                    .setBaseOptions(baseOptions)
                    .setMinDetectionConfidence(0.5f)
                    .setRunningMode(RunningMode.IMAGE)
                    .build()
                cachedFaceDetector = FaceDetector.createFromOptions(context, options)
                focusLog(context, "Face detector model loaded")
            } catch (e: Throwable) {
                WorkerLogger.e(context, FOCUS_TAG, "Face detector not available: ${e.message}")
                Log.w("Wallify", "Face detector not available: ${e.message}")
                faceDetectorFailed = true
                return null
            }
        }
        return cachedFaceDetector
    }

    /**
     * Only the constraints the settings page offers. Wi-Fi only, the schedule and
     * allowed SSIDs lost their UI in earlier versions, and their leftover values
     * blocked changes with no way to see or turn them off.
     */
    fun checkConstraints(context: Context): Pair<Boolean, String> {
        val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)

        val autoEnabled = prefs.getBoolean("flutter.autoWallpaperEnabled", false)
        if (!autoEnabled) {
            return Pair(false, "Auto wallpaper is disabled")
        }

        val requiresCharging = prefs.getBoolean("flutter.constraint_charging", false)
        if (requiresCharging && !isDeviceCharging(context)) {
            return Pair(false, "Device is not plugged in")
        }

        val requiresBatteryNotLow = prefs.getBoolean("flutter.constraint_battery_not_low", false)
        if (requiresBatteryNotLow && !isBatteryNotLow(context)) {
            return Pair(false, "Battery level is low (<15%)")
        }

        val requiresStorageNotLow = prefs.getBoolean("flutter.constraint_storage_not_low", false)
        if (requiresStorageNotLow && !isStorageNotLow(context)) {
            return Pair(false, "Storage space is low (<100MB free)")
        }

        return Pair(true, "All constraints met")
    }

    /**
     * Plugged in, whether or not the battery is filling right now: battery
     * protection and adaptive charging hold it at 80-85% and report "not charging".
     */
    fun isDeviceCharging(context: Context): Boolean {
        return try {
            val intent = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            val plugged = intent?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            val status = intent?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
            plugged != 0 ||
                status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                status == android.os.BatteryManager.BATTERY_STATUS_FULL
        } catch (e: Exception) {
            true
        }
    }

    fun isBatteryNotLow(context: Context): Boolean {
        return try {
            val intent = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) {
                val pct = (level * 100) / scale.toFloat()
                pct >= 15f
            } else {
                true
            }
        } catch (e: Exception) {
            true
        }
    }

    fun isStorageNotLow(context: Context): Boolean {
        return try {
            val stat = android.os.StatFs(context.filesDir.path)
            val availableBytes = stat.availableBlocksLong * stat.blockSizeLong
            availableBytes > 100 * 1024 * 1024
        } catch (e: Exception) {
            true
        }
    }

    /**
     * Changes the wallpaper. If another change is running it waits for that one
     * instead, and doesn't change the wallpaper a second time once it succeeds.
     * Automatic runs ([isManual] false) also skip when the constraints aren't met
     * or the wallpaper changed recently; for [isPlugIn] runs, which the user expects
     * on every plug-in, that is minutes rather than half an interval. [isStopped]
     * aborts before anything is applied.
     */
    fun downloadAndSetWallpaperBackground(
        context: Context,
        isManual: Boolean = false,
        isPlugIn: Boolean = false,
        isStopped: () -> Boolean = { false },
    ): ChangeResult {
        val lastChangeBefore = lastChangeMillis(context)
        val waited = !changeLock.tryLock()
        if (waited) {
            WorkerLogger.i(context, "Wallify", "Another wallpaper change is running, waiting for it")
            val acquired = try {
                changeLock.tryLock(CHANGE_WAIT_MINUTES, TimeUnit.MINUTES)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!acquired) {
                WorkerLogger.w(context, "Wallify", "Gave up waiting for the running wallpaper change")
                return ChangeResult.BUSY
            }
        }
        try {
            if (waited && lastChangeMillis(context) != lastChangeBefore) {
                WorkerLogger.i(context, "Wallify", "Wallpaper changed while waiting, not changing it again")
                return if (isManual) ChangeResult.CHANGED else ChangeResult.SKIPPED
            }
            return changeWallpaperLocked(context, isManual, isPlugIn, isStopped)
        } finally {
            changeStatus = null
            changeLock.unlock()
        }
    }

    private fun changeWallpaperLocked(
        context: Context,
        isManual: Boolean,
        isPlugIn: Boolean,
        isStopped: () -> Boolean,
    ): ChangeResult {
        try {
            WorkerLogger.i(context, "Wallify", "Starting background wallpaper change check (manual=$isManual)")
            Log.d("Wallify", "Starting background wallpaper change (no Activity)")

            if (!isManual) {
                if (changedRecently(context, isPlugIn)) return ChangeResult.SKIPPED
                val (met, reason) = checkConstraints(context)
                if (!met) {
                    WorkerLogger.w(context, "Wallify", "Skipping wallpaper change: $reason")
                    Log.d("Wallify", "Skipping wallpaper change: $reason")
                    return ChangeResult.SKIPPED
                }
            }
            changeStatus = "Finding wallpapers…"

            val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            val wallpaperSource = prefs.getString("flutter.wallpaperSource", "toppicks") ?: "toppicks"
            val sources = wallpaperSource.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            WorkerLogger.i(context, "Wallify", "Sources: $sources")

            val imageSources = mutableListOf<String>()

            if (sources.contains("folder")) {
                val folderPathsRaw = prefs.getString("flutter.folderPath", "[]") ?: "[]"
                val folderPaths = try {
                    JSONArray(folderPathsRaw).let { arr ->
                        (0 until arr.length()).map { arr.getString(it) }
                    }
                } catch (_: Exception) {
                    listOf(folderPathsRaw).filter { it.isNotEmpty() }
                }
                if (folderPaths.isNotEmpty()) {
                    var totalFound = 0
                    for (folderPath in folderPaths) {
                        val folder = File(folderPath)
                        if (folder.exists() && folder.isDirectory()) {
                            val count = imageSources.size
                            folder.listFiles { f -> f.isFile && f.extension.lowercase() in imageExtensions }
                                ?.forEach { imageSources.add(it.absolutePath) }
                            val found = imageSources.size - count
                            totalFound += found
                            WorkerLogger.i(context, "Wallify", "Found $found images in folder: $folderPath")
                            Log.d("Wallify", "Found $found images in folder: $folderPath")
                        } else {
                            WorkerLogger.e(context, "Wallify", "Folder does not exist: $folderPath")
                            Log.e("Wallify", "Folder does not exist: $folderPath")
                        }
                    }
                    WorkerLogger.i(context, "Wallify", "Total $totalFound images from all folders")
                    Log.d("Wallify", "Total $totalFound images from all folders")
                } else {
                    WorkerLogger.e(context, "Wallify", "Folder source selected but no folder paths set")
                    Log.e("Wallify", "Folder source selected but no folder paths set")
                }
            }

            if (sources.contains("internet") || sources.contains("toppicks") || sources.isEmpty() || sources.contains("folder").not()) {
                val cachedPaths = getCachedLocalPaths(context)
                if (cachedPaths.isNotEmpty()) {
                    WorkerLogger.i(context, "Wallify", "Using ${cachedPaths.size} locally cached wallpapers")
                    Log.d("Wallify", "Using ${cachedPaths.size} locally cached wallpapers")
                    imageSources.addAll(cachedPaths)
                } else {
                    val rawJson = prefs.getString("flutter.imageUrls", "[]") ?: "[]"
                    val imageUrls = parseImageUrlsJson(rawJson)

                    if (imageUrls.isEmpty()) {
                        WorkerLogger.w(context, "Wallify", "No image URLs found, fetching new ones from APIs...")
                        Log.w("Wallify", "No image URLs found, fetching new ones from APIs...")
                        val fetched = fetchFreshWallpapers(context)
                        if (fetched.isEmpty()) {
                            WorkerLogger.e(context, "Wallify", "Could not fetch any wallpapers, aborting.")
                            Log.e("Wallify", "Could not fetch any wallpapers, aborting.")
                            return ChangeResult.FAILED
                        } else {
                            imageUrls.addAll(fetched)
                            WorkerLogger.i(context, "Wallify", "Added ${fetched.size} new wallpapers from API")
                            Log.d("Wallify", "Added ${fetched.size} new wallpapers from API")
                        }
                    } else {
                        WorkerLogger.i(context, "Wallify", "Loaded ${imageUrls.size} image URLs from storage")
                    }
                    imageSources.addAll(imageUrls)
                }
            }

            if (imageSources.isEmpty()) {
                WorkerLogger.e(context, "Wallify", "No wallpapers from any source, aborting.")
                Log.e("Wallify", "No wallpapers from any source, aborting.")
                return ChangeResult.FAILED
            }
            WorkerLogger.i(context, "Wallify", "Total image candidates: ${imageSources.size}")

            val wallpaperLocationValue = prefs.all["flutter.wallpaperLocation"]
            val wallpaperLocation = when (wallpaperLocationValue) {
                is Int -> wallpaperLocationValue
                is Long -> wallpaperLocationValue.toInt()
                is String -> wallpaperLocationValue.toIntOrNull() ?: 3
                else -> 3
            }
            // The removed random mode (4) and unknown values fall back to both.
            val resolvedLocation = wallpaperLocation.takeIf { it in 1..3 } ?: 3
            WorkerLogger.i(context, "Wallify", "Wallpaper location mode: $wallpaperLocation (resolved: $resolvedLocation)")

            val wallpaperManager = WallpaperManager.getInstance(context)
            val (screenW, screenH) = getScreenSize(context)

            // Pick and crop everything before applying anything, then set home and
            // lock back to back: they change together instead of seconds apart, and
            // a run the system stops never leaves only one screen changed.
            var home: PickedWallpaper? = null
            var lock: PickedWallpaper? = null
            if (resolvedLocation != 2) {
                home = pickWallpaper(context, imageSources, emptySet(), screenW, screenH, isStopped)
                    ?: return noWallpaperFound(context, isStopped, "home")
                imageSources.remove(home.path)
            }
            if (resolvedLocation != 1) {
                // With both screens the lock screen gets a second wallpaper if there is one.
                lock = try {
                    pickWallpaper(context, imageSources, home?.keys?.toSet().orEmpty(), screenW, screenH, isStopped)
                } catch (e: IOException) {
                    if (home == null) throw e
                    WorkerLogger.w(context, "Wallify", "No second wallpaper (${e.message}), using the home one for both")
                    null
                } ?: home ?: return noWallpaperFound(context, isStopped, "lock")
            }

            if (isStopped()) {
                WorkerLogger.w(context, "Wallify", "Stopped by the system before applying; WorkManager runs it again")
                return ChangeResult.SKIPPED
            }

            changeStatus = "Applying wallpaper…"
            WorkerLogger.i(context, "Wallify", "Home: ${home?.path}, Lock: ${lock?.path}")
            val applied = applyWallpapers(context, wallpaperManager, home, lock)
            if (applied.isEmpty()) return ChangeResult.FAILED
            // Straight away: a run repeated after this point must see the change.
            updateLastChangeTime(context)
            ShownWallpapers.record(context, applied.flatMap { it.keys })

            for (picked in applied) {
                trackWallpaperChange(context, picked.path)
                markShown(context, picked.path)
            }
            // The home screen decides the app's Monet colours and the live wallpaper.
            home?.takeIf { it in applied }?.let {
                extractAndSaveWallpaperColors(context, it.bitmap)
                saveCurrentWallpaper(context, it.bitmap)
            }
            StatsWidget.triggerUpdate(context)
            QuickToggleWidget.triggerUpdate(context)
            ScheduleWidget.triggerUpdate(context)

            WorkerLogger.i(context, "Wallify", "Wallpaper change completed successfully (mode=$wallpaperLocation, source=$wallpaperSource)")
            Log.d("Wallify", "Wallpaper change completed (mode=$wallpaperLocation, source=$wallpaperSource)")
            showChangeNotification(context)
            return ChangeResult.CHANGED
        } catch (e: IOException) {
            WorkerLogger.e(context, "Wallify", "Network unavailable (${e.message}), keeping the wallpaper pool for next time")
            return ChangeResult.OFFLINE
        } catch (e: Exception) {
            WorkerLogger.e(context, "Wallify", "Error: ${e.message}")
            Log.e("Wallify", "Error setting wallpaper in background", e)
            return ChangeResult.FAILED
        } catch (e: Error) {
            WorkerLogger.e(context, "Wallify", "Fatal error: ${e.message}")
            Log.e("Wallify", "Fatal error setting wallpaper in background: ${e.message}", e)
            return ChangeResult.FAILED
        }
    }

    private class PickedWallpaper(val path: String, val bitmap: Bitmap, val keys: List<String>)

    /** Picks a wallpaper from [imageSources], other than [excludeKeys], and crops it to the screen. */
    private fun pickWallpaper(
        context: Context,
        imageSources: MutableList<String>,
        excludeKeys: Set<String>,
        screenW: Int,
        screenH: Int,
        isStopped: () -> Boolean,
    ): PickedWallpaper? {
        val picked = getOrFetchNonFaceImage(context, imageSources, excludeKeys, isStopped) ?: return null
        WorkerLogger.i(context, "Wallify", "Selected: ${picked.path}")
        changeStatus = "Cropping wallpaper…"
        focusLog(context, "Target screen ${screenW}x$screenH, source image ${picked.bitmap.width}x${picked.bitmap.height}")
        val cropped = detectAndCropMainObject(context, picked.bitmap, screenW, screenH)
        if (cropped !== picked.bitmap) picked.bitmap.recycle()
        focusLog(context, "Final wallpaper bitmap ${cropped.width}x${cropped.height}")
        return PickedWallpaper(picked.path, cropped, picked.keys)
    }

    private fun noWallpaperFound(context: Context, isStopped: () -> Boolean, screen: String): ChangeResult {
        if (isStopped()) {
            WorkerLogger.w(context, "Wallify", "Stopped by the system while picking a wallpaper")
            return ChangeResult.SKIPPED
        }
        WorkerLogger.e(context, "Wallify", "No suitable wallpapers found for $screen (all had faces or invalid, fetch failed).")
        Log.e("Wallify", "No suitable wallpapers found for $screen (all had faces or invalid, fetch failed).")
        return ChangeResult.FAILED
    }

    /**
     * Sets [home] and [lock] (either may be null) and returns the ones that were
     * applied. The same wallpaper on both screens goes in one call.
     */
    private fun applyWallpapers(
        context: Context,
        manager: WallpaperManager,
        home: PickedWallpaper?,
        lock: PickedWallpaper?,
    ): List<PickedWallpaper> {
        val applied = mutableListOf<PickedWallpaper>()
        fun apply(picked: PickedWallpaper, which: Int) {
            try {
                if (which != 0) manager.setBitmap(picked.bitmap, null, true, which)
                if (picked !in applied) applied.add(picked)
                Log.d("Wallify", "Wallpaper set successfully for flag=$which")
            } catch (e: Exception) {
                WorkerLogger.e(context, "Wallify", "Error setting wallpaper from ${picked.path}: ${e.message}")
                Log.e("Wallify", "Error setting wallpaper from ${picked.path}", e)
            }
        }

        // With Wallify's own live wallpaper on the home screen, the home image only
        // goes to it (saveCurrentWallpaper); a static one would replace it.
        val homeFlag = if (home != null && isOwnLiveWallpaperActive(context, manager)) 0 else WallpaperManager.FLAG_SYSTEM
        if (home != null && home === lock) {
            apply(home, homeFlag or WallpaperManager.FLAG_LOCK)
        } else {
            home?.let { apply(it, homeFlag) }
            lock?.let { apply(it, WallpaperManager.FLAG_LOCK) }
        }
        return applied
    }

    private fun isOwnLiveWallpaperActive(context: Context, manager: WallpaperManager): Boolean = try {
        manager.wallpaperInfo?.packageName == context.packageName
    } catch (_: Exception) {
        false
    }

    private fun showChangeNotification(context: Context) {
        val channelId = "wallpaper_changes"
        val channelName = "Wallpaper Changes"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, channelName, NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Notifications when wallpaper changes automatically"
            }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }

        val openIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val tryAnotherIntent = Intent(context, QuickToggleWidget::class.java).apply {
            action = QuickToggleWidget.ACTION_CHANGE_NOW
        }
        val tryAnotherPending = PendingIntent.getBroadcast(
            context, 0, tryAnotherIntent,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        )

        val openPending = openIntent?.let {
            PendingIntent.getActivity(
                context, 1, it,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            )
        }

        val keepIntent = Intent(context, QuickToggleWidget::class.java).apply {
            action = QuickToggleWidget.ACTION_DISMISS_NOTIFICATION
        }
        val keepPending = PendingIntent.getBroadcast(
            context, 2, keepIntent,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        )

        val notification = androidx.core.app.NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle("Wallpaper Changed")
            .setContentText("Your wallpaper has been updated")
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_edit, "Try Another", tryAnotherPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Keep", keepPending)
            .setAutoCancel(true)
            .build()

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(CHANGE_NOTIFICATION_ID, notification)
    }

    // Shares the lock with detectFocusPoint: MediaPipe detectors aren't thread-safe.
    @Synchronized
    internal fun imageHasFace(context: Context, bitmap: Bitmap): Boolean {
        val detector = getFaceDetector(context) ?: return false
        return try {
            val mpImage = BitmapImageBuilder(bitmap).build()
            val results = detector.detect(mpImage)
            val hasFace = results.detections().isNotEmpty()
            if (hasFace) {
                WorkerLogger.i(context, "Wallify", "Face detected - skipping")
                Log.d("Wallify", "Face detected - skipping this wallpaper.")
            } else {
                WorkerLogger.i(context, "Wallify", "No faces detected - safe")
                Log.d("Wallify", "No faces detected - safe to use.")
            }
            hasFace
        } catch (e: Exception) {
            WorkerLogger.e(context, "Wallify", "Face detection error: ${e.message}")
            Log.e("Wallify", "Error detecting faces: ${e.message}", e)
            false
        }
    }

    /**
     * Finds the point the wallpaper should be centred on: the largest face,
     * otherwise the most prominent object, otherwise the image centre.
     * Coordinates are in the original bitmap's pixel space.
     */
    @Synchronized
    internal fun detectFocusPoint(context: Context, bitmap: Bitmap): Map<String, Float> {
        val imgW = bitmap.width
        val imgH = bitmap.height
        focusLog(context, "Detecting focus on ${imgW}x$imgH image (config=${bitmap.config})")

        // Detect on a downscaled copy (much faster, same result), then map back.
        val factor = maxOf(imgW, imgH).toFloat() / DETECTION_MAX_DIM
        val scaled = if (factor > 1f) {
            bitmap.scale((imgW / factor).toInt(), (imgH / factor).toInt(), true)
        } else bitmap
        val input = if (scaled.config != Bitmap.Config.ARGB_8888) {
            scaled.copy(Bitmap.Config.ARGB_8888, false)
        } else scaled
        val boxFactor = if (factor > 1f) factor else 1f
        if (input !== bitmap) {
            focusLog(context, "Detection input downscaled to ${input.width}x${input.height}")
        }

        try {
            val mpImage = BitmapImageBuilder(input).build()

            val faceDetector = getFaceDetector(context)
            if (faceDetector == null) {
                focusLog(context, "Face detector unavailable, skipping face step")
            } else {
                try {
                    val faces = faceDetector.detect(mpImage).detections()
                    focusLog(context, "Face detection found ${faces.size} face(s)")
                    faces.forEachIndexed { i, d ->
                        val score = d.categories().firstOrNull()?.score() ?: 0f
                        focusLog(context, "  face[$i] score=${"%.2f".format(score)} box=${scaleBox(d.boundingBox(), boxFactor).toShortString()}")
                    }
                    val best = faces.maxByOrNull { it.boundingBox().width() * it.boundingBox().height() }
                    if (best != null) {
                        return focusResult(context, best.boundingBox(), boxFactor, imgW, imgH, "face", 1f)
                    }
                } catch (e: Exception) {
                    WorkerLogger.e(context, FOCUS_TAG, "Face detection failed: ${e.message}")
                    Log.e(FOCUS_TAG, "Face detection failed", e)
                }
            }

            val objDetector = getObjectDetector(context)
            if (objDetector == null) {
                focusLog(context, "Object detector unavailable, skipping object step")
            } else {
                try {
                    val objects = objDetector.detect(mpImage).detections()
                    focusLog(context, "Object detection found ${objects.size} object(s)")
                    val inputArea = (input.width * input.height).toFloat()
                    // Favour confident detections, with a boost for larger subjects.
                    fun rank(d: com.google.mediapipe.tasks.components.containers.Detection): Float {
                        val score = d.categories().firstOrNull()?.score() ?: 0f
                        val box = d.boundingBox()
                        val areaFraction = (box.width() * box.height() / inputArea).coerceIn(0f, 1f)
                        return score * (0.5f + 0.5f * areaFraction)
                    }
                    objects.forEachIndexed { i, d ->
                        val cat = d.categories().firstOrNull()
                        focusLog(
                            context,
                            "  object[$i] ${cat?.categoryName() ?: "?"} score=${"%.2f".format(cat?.score() ?: 0f)} " +
                                "rank=${"%.2f".format(rank(d))} box=${scaleBox(d.boundingBox(), boxFactor).toShortString()}"
                        )
                    }
                    val best = objects.maxByOrNull { rank(it) }
                    if (best != null) {
                        val label = best.categories().firstOrNull()?.categoryName() ?: "object"
                        return focusResult(context, best.boundingBox(), boxFactor, imgW, imgH, "object '$label'", 2f)
                    }
                } catch (e: Exception) {
                    WorkerLogger.e(context, FOCUS_TAG, "Object detection failed: ${e.message}")
                    Log.e(FOCUS_TAG, "Object detection failed", e)
                }
            }
        } catch (e: Error) {
            WorkerLogger.e(context, FOCUS_TAG, "Native error during detection: ${e.message}")
            Log.e(FOCUS_TAG, "Native error during detection", e)
        } finally {
            if (input !== bitmap) input.recycle()
            if (scaled !== bitmap && scaled !== input) scaled.recycle()
        }

        focusLog(context, "No face or object found, using image centre (${imgW / 2}, ${imgH / 2})")
        return mapOf("x" to imgW / 2f, "y" to imgH / 2f, "source" to 0f)
    }

    private fun scaleBox(box: RectF, factor: Float): RectF =
        RectF(box.left * factor, box.top * factor, box.right * factor, box.bottom * factor)

    private fun focusResult(
        context: Context,
        box: RectF,
        factor: Float,
        imgW: Int,
        imgH: Int,
        source: String,
        code: Float
    ): Map<String, Float> {
        val x = ((box.left + box.right) / 2f * factor).coerceIn(0f, imgW.toFloat())
        val y = ((box.top + box.bottom) / 2f * factor).coerceIn(0f, imgH.toFloat())
        focusLog(
            context,
            "Focus from $source at (${x.toInt()}, ${y.toInt()}) = " +
                "${(x / imgW * 100).toInt()}% across, ${(y / imgH * 100).toInt()}% down"
        )
        return mapOf("x" to x, "y" to y, "source" to code)
    }

    private fun getConfiguredFolderPaths(context: Context): List<String> {
        val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val folderPathsRaw = prefs.getString("flutter.folderPath", "[]") ?: "[]"
        return try {
            JSONArray(folderPathsRaw).let { arr ->
                (0 until arr.length()).map { arr.getString(it) }
            }
        } catch (_: Exception) {
            listOf(folderPathsRaw).filter { it.isNotEmpty() }
        }
    }

    private fun isFolderImagePath(context: Context, path: String): Boolean {
        if (path.startsWith("http://") || path.startsWith("https://")) return false
        if (!path.startsWith("/")) return false
        return getConfiguredFolderPaths(context).any { folder ->
            val normalized = if (folder.endsWith("/")) folder else "$folder/"
            path.startsWith(normalized)
        }
    }

    /** A pool entry seen two ways: the file or URL to load, and its keys in [ShownWallpapers]. */
    private class Candidate(val path: String, val keys: List<String>, val personal: Boolean)

    /**
     * Folder images and favorites are "personal": there are only so many, so they
     * are rotated instead of being shown once.
     */
    private fun describeCandidates(context: Context, paths: List<String>): List<Candidate> {
        val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val pool = parsePoolEntries(prefs.getString("flutter.imageUrls", "[]") ?: "[]")
        val byUrl = pool.associateBy { it.optString("url") }
        val byCacheName = pool
            .filter { it.optString("id").isNotEmpty() }
            .associateBy { cacheFileName(it.optString("id")) }
        val folders = getConfiguredFolderPaths(context).map { if (it.endsWith("/")) it else "$it/" }
        val favorites = ShownWallpapers.favoriteKeys(context)

        val seen = mutableSetOf<String>()
        return paths.mapNotNull { path ->
            val inFolder = !isRemote(path) && folders.any { path.startsWith(it) }
            val keys = when {
                isRemote(path) -> listOf(ShownWallpapers.keyFor(path, byUrl[path]?.optString("id")))
                inFolder -> listOf(ShownWallpapers.keyFor(path))
                // A cached copy, named after the id of the wallpaper it was downloaded from.
                else -> listOfNotNull(
                    byCacheName[File(path).nameWithoutExtension]?.let {
                        ShownWallpapers.keyFor(it.optString("url"), it.optString("id"))
                    },
                    ShownWallpapers.cacheKeyFor(path),
                )
            }
            // The same wallpaper as a cached file and as a URL is one candidate.
            if (keys.any { it in seen }) return@mapNotNull null
            seen.addAll(keys)
            Candidate(path, keys, inFolder || keys.any { it in favorites })
        }
    }

    /** Personal wallpapers this many changes back or newer are never picked while others remain. */
    private const val PERSONAL_RECENT_GUARD = 2

    /**
     * The candidates to try, in a random order: internet wallpapers never shown,
     * and personal ones never shown or, once they all have been, the half shown
     * longest ago.
     */
    private fun freshCandidates(candidates: List<Candidate>, ledger: ShownWallpapers.Ledger): List<Candidate> {
        val internet = candidates.filter { !it.personal && !ledger.wasShown(it.keys) }
        val (personalNew, personalShown) = candidates.filter { it.personal }.partition { !ledger.wasShown(it.keys) }
        val personal = personalNew.ifEmpty {
            val notRecent = personalShown.filter {
                (ledger.lastShown(it.keys) ?: -1) < ledger.size - PERSONAL_RECENT_GUARD
            }
            notRecent.sortedBy { ledger.lastShown(it.keys) ?: -1 }.take((notRecent.size + 1) / 2)
        }
        return (internet + personal).shuffled()
    }

    private fun wantsInternet(context: Context): Boolean {
        val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val sources = (prefs.getString("flutter.wallpaperSource", "toppicks") ?: "toppicks")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return sources.isEmpty() || "internet" in sources || "toppicks" in sources
    }

    /**
     * The first candidate in [ordered] that loads and fits, decoded. Unusable ones
     * are added to [rejected]; broken images and faces also leave the pool (and,
     * from the internet, count as shown so they aren't downloaded again), while
     * network failures leave it alone and, after a few in a row, throw IOException.
     */
    private fun getNonFaceImage(
        context: Context,
        ordered: List<Candidate>,
        rejected: MutableSet<String>,
        isStopped: () -> Boolean,
    ): PickedWallpaper? {
        val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val requiresNoFaces = prefs.getBoolean("flutter.constraint_no_faces", true)
        Log.d("Wallify", "getNonFaceImage: requiresNoFaces=$requiresNoFaces, candidates=${ordered.size}")

        var networkFailures = 0
        for (candidate in ordered) {
            if (isStopped()) return null
            val path = candidate.path
            if (path in rejected) continue

            if (isRemote(path)) changeStatus = "Downloading wallpaper…"
            val bitmap = try {
                loadBitmapFromSource(context, path)
            } catch (e: IOException) {
                // Offline or a server hiccup says nothing about the wallpaper: keep it.
                WorkerLogger.w(context, "Wallify", "Download failed (${e.message}): $path")
                rejected.add(path)
                if (++networkFailures >= MAX_NETWORK_FAILURES) throw e
                continue
            }
            networkFailures = 0

            val unusable = when {
                bitmap == null -> "invalid image"
                requiresNoFaces && imageHasFace(context, bitmap) -> "face"
                else -> null
            }
            if (unusable != null) {
                Log.d("Wallify", "Skipping $unusable: $path")
                bitmap?.recycle()
                rejected.add(path)
                forgetCandidate(context, path)
                if (!candidate.personal) ShownWallpapers.record(context, candidate.keys)
                continue
            }

            Log.d("Wallify", "Selected wallpaper: $path (${candidate.keys.first()})")
            return PickedWallpaper(path, bitmap!!, candidate.keys)
        }
        return null
    }

    /**
     * A wallpaper that was never shown: from the pool, else freshly fetched. Only
     * when there is none anywhere, the one shown longest ago, so the screen still
     * changes. Never one with a key in [excludeKeys].
     */
    private fun getOrFetchNonFaceImage(
        context: Context,
        imageSources: MutableList<String>,
        excludeKeys: Set<String>,
        isStopped: () -> Boolean,
    ): PickedWallpaper? {
        val rejected = mutableSetOf<String>()
        var fetched = false
        while (true) {
            val ledger = ShownWallpapers.load(context)
            val candidates = describeCandidates(context, imageSources.filterNot { it in rejected })
                .filter { c -> c.keys.none { it in excludeKeys } }
            val fresh = freshCandidates(candidates, ledger)
            WorkerLogger.i(
                context, "Wallify",
                "${fresh.size} of ${candidates.size} candidates not shown recently (${ledger.size} shown so far)",
            )
            val picked = getNonFaceImage(context, fresh, rejected, isStopped)
            if (picked != null || isStopped()) return picked

            if (!fetched && wantsInternet(context)) {
                fetched = true
                WorkerLogger.i(context, "Wallify", "No new wallpapers in the pool, fetching more")
                val more = fetchFreshWallpapers(context)
                if (more.isNotEmpty()) {
                    imageSources.addAll(more)
                    continue
                }
            }

            WorkerLogger.w(context, "Wallify", "Every available wallpaper was shown before, reusing the one shown longest ago")
            val oldestFirst = candidates
                .filterNot { it.path in rejected }
                .sortedBy { ledger.lastShown(it.keys) ?: -1 }
            return getNonFaceImage(context, oldestFirst, rejected, isStopped)
        }
    }

    /** Fetch pages tried in one run before giving up on finding new wallpapers. */
    private const val MAX_FETCH_PAGES = 5
    private const val FETCH_PAGE_KEY = "flutter.fetchPageCursor"
    private const val MAX_POOL_SIZE = 300

    /**
     * Wallpapers never shown, fetched from the APIs and added to the pool.
     * Toplists barely change between fetches, so this goes a page deeper when a
     * page holds nothing new, and remembers how deep it got for next time.
     */
    private fun fetchFreshWallpapers(context: Context): List<String> {
        val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val ledger = ShownWallpapers.load(context)
        var page = ((prefs.all[FETCH_PAGE_KEY] as? Number)?.toInt() ?: 1).coerceAtLeast(1)
        repeat(MAX_FETCH_PAGES) {
            changeStatus = "Finding wallpapers…"
            val fetched = fetchImagesFromAllSources(context, page)
            if (fetched.isEmpty()) {
                // Past the last page (or offline): go back to the first.
                if (page == 1) return emptyList()
                page = 1
                return@repeat
            }
            val fresh = fetched.filterNot { ledger.wasShown(listOf(ShownWallpapers.keyFor(it.url, it.id))) }
            WorkerLogger.i(context, "Wallify", "Fetch page $page: ${fresh.size} of ${fetched.size} never shown")
            page++
            if (fresh.isNotEmpty()) {
                prefs.edit().putLong(FETCH_PAGE_KEY, page.toLong()).apply()
                addToPool(prefs, fresh)
                return fresh.map { it.url }
            }
        }
        prefs.edit().putLong(FETCH_PAGE_KEY, page.toLong()).apply()
        return emptyList()
    }

    /** Puts [fresh] at the front of the pool, keeping what is already there. */
    private fun addToPool(prefs: android.content.SharedPreferences, fresh: List<FetchedWallpaper>) {
        val merged = JSONArray()
        val urls = mutableSetOf<String>()
        for (w in fresh) {
            if (!urls.add(w.url)) continue
            merged.put(JSONObject().put("url", w.url).apply { if (w.id != null) put("id", w.id) })
        }
        for (entry in parsePoolEntries(prefs.getString("flutter.imageUrls", "[]") ?: "[]")) {
            if (merged.length() >= MAX_POOL_SIZE) break
            if (urls.add(entry.optString("url"))) merged.put(entry)
        }
        prefs.edit().putString("flutter.imageUrls", merged.toString()).commit()
        Log.d("Wallify", "Pool: ${fresh.size} new, ${merged.length()} in all")
    }

    private class FetchedWallpaper(val url: String, val id: String? = null)

    /** One [page] of every selected source. Saves nothing: see [fetchFreshWallpapers]. */
    private fun fetchImagesFromAllSources(context: Context, page: Int): List<FetchedWallpaper> {
        val urls = mutableListOf<FetchedWallpaper>()
        try {
            val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            val selectedSources = (prefs.getString("flutter.wallpaperSource", "toppicks") ?: "toppicks")
                .split(",").map { it.trim() }.toSet()
            // "toppicks" = each source's best wallpapers for a period, ignoring tags.
            val wantTopPicks = "toppicks" in selectedSources
            val wantTags = "internet" in selectedSources || !wantTopPicks

            if (wantTopPicks) urls.addAll(fetchTopPicks(context, prefs, page))

            if (wantTags) {
            val tagsJson = prefs.getString("flutter.tags", null)
            val savedTags = if (!tagsJson.isNullOrEmpty()) {
                try {
                    // Flutter saves lists as a marker, "!" and the JSON.
                    val arr = org.json.JSONArray(tagsJson.substring(tagsJson.indexOf('[')))
                    (0 until arr.length()).map { arr.getString(it) }.filter { it.isNotBlank() }
                } catch (_: Exception) { emptyList() }
            } else emptyList()

            val tag = if (savedTags.isNotEmpty()) {
                savedTags.random()
            } else {
                prefs.getString("flutter.random_tag", "nature") ?: "nature"
            }

            val (deviceWidth, deviceHeight) = getScreenSize(context)

            WorkerLogger.i(context, "Wallify", "Fetching wallpapers tag=$tag, size=${deviceWidth}x$deviceHeight")
            Log.d("Wallify", "Fetching wallpapers with tag=$tag, size=${deviceWidth}x$deviceHeight")

            // Always pull the best-rated wallpapers.
            val q = java.net.URLEncoder.encode(tag, "UTF-8")

            val on = enabledSources(prefs)
            var wallhaven = if ("wallhaven" !in on) emptyList() else
                fetchFromWallhaven("https://wallhaven.cc/api/v1/search?q=$q&categories=100&purity=100&ratios=portrait&sorting=toplist&topRange=1M&order=desc&page=$page")
            if (wallhaven.isEmpty() && "wallhaven" in on) {
                // Niche tags may have nothing in the last month's toplist.
                wallhaven = fetchFromWallhaven("https://wallhaven.cc/api/v1/search?q=$q&categories=100&purity=100&ratios=portrait&sorting=toplist&topRange=1y&order=desc&page=$page")
            }
            WorkerLogger.i(context, "Wallify", "Wallhaven toplist: ${wallhaven.size} wallpapers")
            urls.addAll(wallhaven)

            val unsplash = if ("unsplash" !in on) emptyList() else
                fetchFromUnsplash(context, "https://api.unsplash.com/search/photos?query=$q&orientation=portrait&content_filter=high&order_by=relevant&per_page=30&page=$page")
            WorkerLogger.i(context, "Wallify", "Unsplash: ${unsplash.size} wallpapers")
            urls.addAll(unsplash)

            val pixabayApiKey = prefs.getString("flutter.pixabay_api_key", null)
            if (!pixabayApiKey.isNullOrEmpty() && "pixabay" in on) {
                val pixabay = fetchFromPixabay("https://pixabay.com/api/?key=$pixabayApiKey&q=$q&image_type=photo&orientation=vertical&safesearch=true&order=popular&per_page=30&page=$page")
                WorkerLogger.i(context, "Wallify", "Pixabay popular: ${pixabay.size} wallpapers")
                urls.addAll(pixabay)
            }

            val pexels = if ("pexels" !in on) emptyList() else
                fetchFromPexels(prefs, "https://api.pexels.com/v1/search?query=$q&orientation=portrait&per_page=30&page=$page")
            WorkerLogger.i(context, "Wallify", "Pexels: ${pexels.size} wallpapers")
            urls.addAll(pexels)

            val commons = if ("commons" !in on) emptyList() else fetchFromCommons(tag, page)
            WorkerLogger.i(context, "Wallify", "Wikimedia Commons: ${commons.size} wallpapers")
            urls.addAll(commons)
            }

            if (urls.isEmpty()) Log.w("Wallify", "No wallpapers found from any source (page $page)")
        } catch (e: Exception) {
            Log.e("Wallify", "Error fetching images: ${e.message}", e)
        }

        return urls
    }

    /**
     * The best portrait wallpapers of each source for the user's Top Picks period
     * (flutter.topPicksRange). Only Wallhaven ranks by period; Unsplash and
     * Pixabay contribute their popular / editor's choice feeds, Pexels its
     * curated one, Commons its featured pictures and Bing its images of the day.
     */
    private fun fetchTopPicks(
        context: Context,
        prefs: android.content.SharedPreferences,
        page: Int,
    ): List<FetchedWallpaper> {
        val range = when (val r = prefs.getString("flutter.topPicksRange", "1w")) {
            "1d", "1w", "1M", "1y" -> r
            else -> "1w"
        }
        val on = enabledSources(prefs)
        val wallhaven = if ("wallhaven" !in on) emptyList() else
            fetchFromWallhaven("https://wallhaven.cc/api/v1/search?purity=100&ratios=portrait&sorting=toplist&topRange=$range&order=desc&page=$page")
        WorkerLogger.i(context, "Wallify", "Top picks ($range) Wallhaven: ${wallhaven.size}")

        val unsplash = if ("unsplash" !in on) emptyList() else
            fetchFromUnsplash(context, "https://api.unsplash.com/photos?order_by=popular&per_page=30&page=$page")
        WorkerLogger.i(context, "Wallify", "Top picks Unsplash: ${unsplash.size}")

        val pixabayApiKey = prefs.getString("flutter.pixabay_api_key", null)
        val pixabay = if (pixabayApiKey.isNullOrEmpty() || "pixabay" !in on) emptyList() else
            fetchFromPixabay("https://pixabay.com/api/?key=$pixabayApiKey&image_type=photo&orientation=vertical&safesearch=true&editors_choice=true&order=popular&per_page=30&page=$page")
        WorkerLogger.i(context, "Wallify", "Top picks Pixabay: ${pixabay.size}")

        val pexels = if ("pexels" !in on) emptyList() else
            fetchFromPexels(prefs, "https://api.pexels.com/v1/curated?per_page=30&page=$page")
        WorkerLogger.i(context, "Wallify", "Top picks Pexels: ${pexels.size}")

        val commons = if ("commons" !in on) emptyList() else fetchFromCommons(null, page)
        WorkerLogger.i(context, "Wallify", "Top picks Commons: ${commons.size}")

        // Bing has only two pages, so cycle through them however deep the others
        // are. Skip it once they run out: an empty page is what restarts them.
        // With no other source on, let it run out itself.
        val others = listOf(wallhaven, unsplash, pixabay, pexels, commons)
        val bing = when {
            "bing" !in on -> emptyList()
            on.none { it != "bing" && it != "lorempicsum" } -> fetchFromBing(page)
            others.all { it.isEmpty() } -> emptyList()
            else -> fetchFromBing((page - 1) % 2 + 1)
        }
        WorkerLogger.i(context, "Wallify", "Top picks Bing: ${bing.size}")

        // Alternate sources so no single one dominates the pool.
        val merged = mutableListOf<FetchedWallpaper>()
        val urls = mutableSetOf<String>()
        val lists = others + listOf(bing)
        for (i in 0 until (lists.maxOfOrNull { it.size } ?: 0)) {
            lists.forEach { list -> list.getOrNull(i)?.let { if (urls.add(it.url)) merged.add(it) } }
        }
        return merged
    }

    private fun fetchFromWallhaven(apiUrl: String): List<FetchedWallpaper> {
        val urls = mutableListOf<FetchedWallpaper>()
        try {
            val connection = URL(apiUrl).openConnection() as HttpURLConnection
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            val response = connection.inputStream.bufferedReader().readText()
            val data = org.json.JSONObject(response).getJSONArray("data")
            for (i in 0 until data.length()) {
                val item = data.getJSONObject(i)
                urls.add(FetchedWallpaper(item.getString("path"), item.optString("id").ifEmpty { null }))
            }
            connection.disconnect()
        } catch (e: Exception) {
            Log.e("Wallify", "Wallhaven fetch failed: ${e.message}")
        }
        return urls
    }

    private fun fetchFromUnsplash(context: Context, apiUrl: String): List<FetchedWallpaper> {
        val urls = mutableListOf<FetchedWallpaper>()
        try {
            val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            val key = prefs.getString("flutter.unsplash_api_key", null)
                ?: DEFAULT_UNSPLASH_KEY
            val connection = URL(apiUrl).openConnection() as HttpURLConnection
            connection.setRequestProperty("Authorization", "Client-ID $key")
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            val response = connection.inputStream.bufferedReader().readText()
            // Search returns {"results": [...]}; list endpoints return a bare array.
            val data = when (val json = org.json.JSONTokener(response).nextValue()) {
                is JSONObject -> json.optJSONArray("results") ?: JSONArray()
                is JSONArray -> json
                else -> JSONArray()
            }
            for (i in 0 until data.length()) {
                val item = data.getJSONObject(i)
                // The popular feed can't be limited to portrait.
                if (item.optInt("width") > item.optInt("height")) continue
                val urlsObj = item.getJSONObject("urls")
                urls.add(FetchedWallpaper(urlsObj.getString("regular"), item.optString("id").ifEmpty { null }))
            }
            connection.disconnect()
        } catch (e: Exception) {
            Log.e("Wallify", "Unsplash fetch failed: ${e.message}")
        }
        return urls
    }

    private fun fetchFromPixabay(apiUrl: String): List<FetchedWallpaper> {
        val urls = mutableListOf<FetchedWallpaper>()
        try {
            val connection = URL(apiUrl).openConnection() as HttpURLConnection
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            val response = connection.inputStream.bufferedReader().readText()
            val data = org.json.JSONObject(response).getJSONArray("hits")
            for (i in 0 until data.length()) {
                val item = data.getJSONObject(i)
                // The download URL changes every request; the id is what stays the same.
                urls.add(FetchedWallpaper(item.getString("largeImageURL"), item.optString("id").ifEmpty { null }))
            }
            connection.disconnect()
        } catch (e: Exception) {
            Log.e("Wallify", "Pixabay fetch failed: ${e.message}")
        }
        return urls
    }

    /** Same as UserSharedPrefs.defaultUnsplashKey, for when the user has none. */
    private const val DEFAULT_UNSPLASH_KEY = "yTBcYNAtnRHbrYMn2p4DrBiqzOAfdH9nyexQQtJWO-E"

    private val allSources = setOf("wallhaven", "unsplash", "pixabay", "pexels", "commons", "bing", "lorempicsum")

    /** Every source except those switched off in Settings. */
    private fun enabledSources(prefs: android.content.SharedPreferences): Set<String> =
        allSources - (prefs.getString("flutter.disabledSources", "") ?: "").split(",").toSet()

    /** Portrait photos from Pexels, which needs the user's own key. */
    private fun fetchFromPexels(prefs: android.content.SharedPreferences, apiUrl: String): List<FetchedWallpaper> {
        val urls = mutableListOf<FetchedWallpaper>()
        val key = prefs.getString("flutter.pexels_api_key", null)
        if (key.isNullOrEmpty()) return urls
        try {
            val photos = fetchJson(apiUrl, authorization = key).getJSONArray("photos")
            for (i in 0 until photos.length()) {
                val item = photos.getJSONObject(i)
                // The curated feed can't be limited to portrait.
                if (item.optInt("width") > item.optInt("height")) continue
                val original = item.optJSONObject("src")?.optString("original").orEmpty()
                if (original.isEmpty()) continue
                // Originals run to tens of MB.
                urls.add(FetchedWallpaper("$original?auto=compress&cs=tinysrgb&w=1920", item.optString("id").ifEmpty { null }))
            }
        } catch (e: Exception) {
            Log.e("Wallify", "Pexels fetch failed: ${e.message}")
        }
        return urls
    }

    private const val COMMONS_PAGE_SIZE = 50
    private const val COMMONS_WIDTH = 1920
    private val nonWord = Regex("[^\\p{L}\\p{M}\\p{N}]+")
    private val bingName = Regex("OHR\\.([^_&]+)_")

    /**
     * Portrait photos from Wikimedia Commons' reviewed collections. Keep the query
     * in step with commonsQuery in lib/services/wallpaper_api_service.dart.
     */
    private fun fetchFromCommons(tag: String?, page: Int): List<FetchedWallpaper> {
        val urls = mutableListOf<FetchedWallpaper>()
        try {
            // Punctuation would be read as search operators.
            val words = (tag ?: "").replace(nonWord, " ").trim()
            val featured = "Featured pictures on Wikimedia Commons"
            val prefix = if (words.isEmpty()) "incategory:\"$featured\"" else "$words incategory:\"$featured|Quality images\""
            val search = java.net.URLEncoder.encode("$prefix filemime:jpeg fileheight:>1919 -nude -nudity", "UTF-8")
            val apiUrl = "https://commons.wikimedia.org/w/api.php?action=query&format=json&formatversion=2" +
                "&generator=search&gsrnamespace=6&gsrsearch=$search&gsrlimit=$COMMONS_PAGE_SIZE" +
                "&gsroffset=${(page - 1) * COMMONS_PAGE_SIZE}&gsrsort=relevance" +
                "&prop=imageinfo&iiprop=url%7Csize&iiurlwidth=$COMMONS_WIDTH"

            var json = fetchJson(apiUrl)
            // Commons often answers "search is too busy" and works moments later.
            for (retry in 1..2) {
                if (!json.has("error")) break
                Thread.sleep(retry * 1000L)
                json = fetchJson(apiUrl)
            }
            json.optJSONObject("error")?.let { throw IOException(it.optString("code")) }

            val pages = json.optJSONObject("query")?.optJSONArray("pages") ?: return urls
            // Pages arrive in no particular order; "index" is the search rank.
            val ranked = (0 until pages.length()).map { pages.getJSONObject(it) }.sortedBy { it.optInt("index") }
            for (item in ranked) {
                val info = item.optJSONArray("imageinfo")?.optJSONObject(0) ?: continue
                val width = info.optInt("width")
                // Search can't filter by orientation.
                if (width <= 0 || info.optInt("height") <= width) continue
                // Originals can be 50 MB, so use the resized copy.
                val url = info.optString(if (width > COMMONS_WIDTH) "thumburl" else "url").substringBefore('?')
                if (url.isNotEmpty()) urls.add(FetchedWallpaper(url, "commons_${item.optLong("pageid")}"))
            }
        } catch (e: Exception) {
            Log.e("Wallify", "Commons fetch failed: ${e.message}")
        }
        return urls
    }

    /** Bing's image of the day for the last two weeks, in its portrait crop. */
    private fun fetchFromBing(page: Int): List<FetchedWallpaper> {
        val urls = mutableListOf<FetchedWallpaper>()
        if (page > 2) return urls
        try {
            val images = fetchJson("https://www.bing.com/HPImageArchive.aspx?format=js&idx=${(page - 1) * 8}&n=8&mkt=en-US")
                .getJSONArray("images")
            for (i in 0 until images.length()) {
                val base = images.getJSONObject(i).optString("urlbase")
                val name = bingName.find(base)?.groupValues?.get(1) ?: continue
                urls.add(FetchedWallpaper("https://www.bing.com${base}_1080x1920.jpg", "bing_$name"))
            }
        } catch (e: Exception) {
            Log.e("Wallify", "Bing fetch failed: ${e.message}")
        }
        return urls
    }

    private fun fetchJson(apiUrl: String, authorization: String? = null): JSONObject {
        val connection = URL(apiUrl).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            connection.setRequestProperty("User-Agent", "Wallify-App")
            if (authorization != null) connection.setRequestProperty("Authorization", authorization)
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    private fun isRemote(path: String) = path.startsWith("http://") || path.startsWith("https://")

    /**
     * Null when the image is broken or gone for good; throws IOException when it
     * just couldn't be downloaded right now.
     */
    private fun loadBitmapFromSource(context: Context, path: String): Bitmap? {
        if (!isRemote(path)) return decodeForScreen(context, path)
        val tempFile = downloadImage(context, path) ?: return null
        return try {
            decodeForScreen(context, tempFile.absolutePath)
        } finally {
            tempFile.delete()
        }
    }

    /**
     * Decodes at the smallest size that still covers the screen, so the crop never
     * upscales. Wallhaven originals reach 8K, hundreds of MB at full size.
     */
    private fun decodeForScreen(context: Context, file: String): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val (screenW, screenH) = getScreenSize(context)
        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= screenW && bounds.outHeight / (sampleSize * 2) >= screenH) {
            sampleSize *= 2
        }
        return BitmapFactory.decodeFile(file, BitmapFactory.Options().apply { inSampleSize = sampleSize })
    }

    /** See [loadBitmapFromSource] for null versus IOException. */
    private fun downloadImage(context: Context, imageUrl: String): File? {
        val connection = try {
            URL(imageUrl).openConnection() as HttpURLConnection
        } catch (e: MalformedURLException) {
            Log.e("Wallify", "Invalid image URL: $imageUrl")
            return null
        }
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 10000
            connection.readTimeout = 10000
            connection.setRequestProperty("User-Agent", "Wallify-App")

            val responseCode = connection.responseCode
            if (responseCode != HttpURLConnection.HTTP_OK) {
                Log.e("Wallify", "Failed to download image: HTTP $responseCode for $imageUrl")
                // Server errors, timeouts and rate limits pass; other codes mean it's gone.
                if (responseCode >= 500 || responseCode == 408 || responseCode == 429) {
                    throw IOException("HTTP $responseCode")
                }
                return null
            }

            val file = File(context.cacheDir, "wallpaper_bg_${Random.nextInt()}.jpg")
            try {
                connection.inputStream.use { input -> file.outputStream().use { input.copyTo(it) } }
            } catch (e: IOException) {
                file.delete()
                throw e
            }
            return file
        } finally {
            connection.disconnect()
        }
    }

    private fun getCachedLocalPaths(context: Context): MutableList<String> {
        val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val cachedRaw = prefs.getString(CACHED_PATHS_KEY, null)
            ?: prefs.getString(LEGACY_CACHED_PATHS_KEY, null)
            ?: return mutableListOf()
        return try {
            val arr = org.json.JSONArray(cachedRaw)
            val paths = (0 until arr.length()).map { arr.getString(it) }.toMutableList()
            paths.removeAll { path -> !File(path).exists() }
            paths
        } catch (e: Exception) {
            Log.e("Wallify", "Error parsing cachedWallpaperPaths JSON", e)
            mutableListOf()
        }
    }

    fun extractAndSaveWallpaperColors(context: Context, bitmap: Bitmap) {
        try {
            val palette = Palette.from(bitmap).generate()
            val dominantColor = palette?.dominantSwatch?.rgb
            val lightVibrant = palette?.lightVibrantSwatch?.rgb
            val darkVibrant = palette?.darkVibrantSwatch?.rgb

            if (dominantColor != null) {
                val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
                val editor = prefs.edit()
                editor.putInt("wallpaperSeedColor", dominantColor)
                // Flutter's SharedPreferences only sees "flutter."-prefixed keys (ints stored as Long).
                editor.putLong("flutter.wallpaperSeedColor", dominantColor.toLong())
                if (lightVibrant != null) editor.putInt("wallpaperLightVibrant", lightVibrant)
                if (darkVibrant != null) editor.putInt("wallpaperDarkVibrant", darkVibrant)
                editor.apply()
                Log.d("Wallify", "Wallpaper dominant color: #${dominantColor.toString(16)}")
            }
        } catch (e: Exception) {
            Log.e("Wallify", "Failed to extract wallpaper colors: ${e.message}")
        }
    }

    fun extractColorsFromFile(context: Context, filePath: String): Map<String, Int> {
        val bitmap = BitmapFactory.decodeFile(filePath) ?: return emptyMap()
        extractAndSaveWallpaperColors(context, bitmap)
        val palette = Palette.from(bitmap).generate()
        val result = mutableMapOf<String, Int>()
        palette?.dominantSwatch?.rgb?.let { result["dominant"] = it }
        palette?.lightVibrantSwatch?.rgb?.let { result["lightVibrant"] = it }
        palette?.darkVibrantSwatch?.rgb?.let { result["darkVibrant"] = it }
        palette?.lightMutedSwatch?.rgb?.let { result["lightMuted"] = it }
        palette?.darkMutedSwatch?.rgb?.let { result["darkMuted"] = it }
        return result
    }

    private fun updateLastChangeTime(context: Context) {
        val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val editor = prefs.edit()

        // Locale.US: Dart and the widgets parse this, and some locales (Nepali,
        // Arabic, ...) would write the digits in their own script.
        val date = Date()
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(date)

        editor.putString("flutter.lastWallpaperChange", now)
        editor.putLong(LAST_CHANGE_MILLIS_KEY, date.time)
        // commit, not apply: a run repeated in a new process must see this.
        editor.commit()

        Log.d("Wallify", "Updated lastWallpaperChange = $now")
    }

    private fun lastChangeMillis(context: Context): Long =
        context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            .getLong(LAST_CHANGE_MILLIS_KEY, 0L)

    /**
     * An automatic run within half an interval of the last change repeats it:
     * WorkManager re-running work the system stopped, or a run that queued up
     * while another trigger changed the wallpaper.
     */
    private fun changedRecently(context: Context, isPlugIn: Boolean): Boolean {
        val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val last = lastChangeMillis(context)
        if (last <= 0L) return false
        val elapsed = System.currentTimeMillis() - last
        val quietMillis = if (isPlugIn) PLUG_IN_QUIET_MILLIS else WorkManagerExt.intervalMinutes(prefs) * 60_000L / 2
        if (elapsed !in 0 until quietMillis) return false
        WorkerLogger.i(context, "Wallify", "Skipping wallpaper change: it changed ${elapsed / 60_000} min ago")
        return true
    }

    private fun removeUsedUrl(context: Context, usedUrl: String, addToHistory: Boolean = true) {
        try {
            val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)

            var imageJsonString = prefs.getString("flutter.imageUrls", "[]") ?: "[]"
            if (imageJsonString.contains("![")) {
                imageJsonString = imageJsonString.substringAfter("!")
            }
            val imageList = JSONArray(imageJsonString)

            Log.d("Wallify", "Removing wallpaper URL (addToHistory=$addToHistory): $usedUrl")

            val newImageList = JSONArray()
            var movedObject: JSONObject? = null

            for (i in 0 until imageList.length()) {
                val rawItem = imageList.get(i)
                val item = when (rawItem) {
                    is JSONObject -> rawItem
                    is String -> try { JSONObject(rawItem) } catch (_: Exception) { JSONObject().put("url", rawItem) }
                    else -> JSONObject()
                }
                val url = item.optString("url", "")

                if (url == usedUrl && movedObject == null) {
                    movedObject = item
                    Log.d("Wallify", "Removed from imageUrls: $usedUrl")
                } else {
                    newImageList.put(item)
                }
            }

            prefs.edit().putString("flutter.imageUrls", newImageList.toString()).apply()

            if (addToHistory) {
                val historyJsonString = prefs.getString("flutter.wallpaperHistory", "[]") ?: "[]"
                val historyList = JSONArray(historyJsonString)

                val movedEntry = movedObject ?: JSONObject().put("url", usedUrl)
                val movedUrl = movedEntry.optString("url", usedUrl)

                val newHistory = JSONArray()
                newHistory.put(movedEntry)
                for (i in 0 until historyList.length()) {
                    val existing = historyList.optJSONObject(i) ?: continue
                    if (existing.optString("url", "") == movedUrl) continue
                    newHistory.put(existing)
                }

                val maxHistory = 100
                val cappedHistory = if (newHistory.length() > maxHistory) {
                    JSONArray().apply {
                        for (i in 0 until maxHistory) put(newHistory.get(i))
                    }
                } else {
                    newHistory
                }

                prefs.edit().putString("flutter.wallpaperHistory", cappedHistory.toString()).apply()
                Log.d("Wallify", "History size: ${cappedHistory.length()}")
            }

            Log.d("Wallify", "Remaining imageUrls: ${newImageList.length()}")
            val remainingUrls = (0 until newImageList.length()).map { i ->
                val item = newImageList.get(i)
                when (item) {
                    is JSONObject -> item.optString("url", item.toString())
                    is String -> item
                    else -> ""
                }
            }
            Log.d("Wallify", "Remaining imageUrls contents (${remainingUrls.size}): ${remainingUrls.joinToString()}")

        } catch (e: Exception) {
            Log.e("Wallify", "Error updating history: ${e.message}", e)
        }
    }

    private fun parseImageUrlsJson(jsonStr: String): MutableList<String> {
        var imageJsonString = jsonStr
        if (imageJsonString.contains("![")) {
            imageJsonString = imageJsonString.substringAfter("!")
        }
        val urls = mutableListOf<String>()
        try {
            val jsonArray = org.json.JSONArray(imageJsonString)
            for (i in 0 until jsonArray.length()) {
                val rawObj = jsonArray.get(i)
                val url = when (rawObj) {
                    is JSONObject -> rawObj.optString("url", "")
                    is String -> try { JSONObject(rawObj).optString("url", rawObj) } catch (_: Exception) { rawObj }
                    else -> ""
                }
                if (url.isNotEmpty()) urls.add(url)
            }
        } catch (e: Exception) {
            Log.e("Wallify", "Error parsing imageUrls JSON: ${e.message}")
        }
        return urls
    }

    private fun removeUsedCachedPath(context: Context, usedPath: String) {
        try {
            val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            val key = if (prefs.contains(CACHED_PATHS_KEY)) CACHED_PATHS_KEY else LEGACY_CACHED_PATHS_KEY
            val cachedRaw = prefs.getString(key, null) ?: return
            val arr = org.json.JSONArray(cachedRaw)
            val newArr = org.json.JSONArray()
            for (i in 0 until arr.length()) {
                val path = arr.optString(i, "")
                if (path != usedPath) newArr.put(path)
            }
            if (newArr.length() < arr.length()) {
                prefs.edit().putString(key, newArr.toString()).apply()
                Log.d("Wallify", "Removed used cached path, ${newArr.length()} remaining")
            }
        } catch (e: Exception) {
            Log.e("Wallify", "Error removing used cached path: ${e.message}", e)
        }
    }

    /** Moves a wallpaper that was just applied out of the pool and into History. */
    private fun markShown(context: Context, path: String) {
        if (isFolderImagePath(context, path)) return
        // A cached copy goes into History as the wallpaper it was downloaded from:
        // History can't show a private file path.
        val poolUrl = if (isRemote(path)) path else poolUrlForCachedFile(context, path)
        if (poolUrl != null) removeUsedUrl(context, poolUrl)
        removeUsedCachedPath(context, path)
    }

    /** Drops a wallpaper that can't be used: a broken image, or a face with No Faces on. */
    private fun forgetCandidate(context: Context, path: String) {
        if (isFolderImagePath(context, path)) return
        val poolUrl = if (isRemote(path)) path else poolUrlForCachedFile(context, path)
        if (poolUrl != null) removeUsedUrl(context, poolUrl, addToHistory = false)
        removeUsedCachedPath(context, path)
    }

    /** The pool URL a cached file was downloaded from; WallpaperCacheManager names it by id. */
    private fun poolUrlForCachedFile(context: Context, path: String): String? {
        val name = File(path).nameWithoutExtension
        val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        return parsePoolEntries(prefs.getString("flutter.imageUrls", "[]") ?: "[]")
            .firstOrNull { entry -> entry.optString("id").let { it.isNotEmpty() && cacheFileName(it) == name } }
            ?.optString("url")
            ?.takeIf { it.isNotEmpty() }
    }

    // Same as WallpaperCacheManager._safeName on the Dart side.
    private fun cacheFileName(id: String) = id.replace(Regex("[^A-Za-z0-9_-]"), "_")

    private fun parsePoolEntries(jsonStr: String): List<JSONObject> {
        // Dart writes string lists with a "<prefix>!" marker in front of the JSON.
        val json = if (jsonStr.contains("![")) jsonStr.substringAfter("!") else jsonStr
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                when (val raw = arr.get(i)) {
                    is JSONObject -> raw
                    is String -> try { JSONObject(raw) } catch (_: Exception) { null }
                    else -> null
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    internal fun detectAndCropMainObject(
        context: Context,
        bitmap: Bitmap,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap {
        return try {
            val focus = detectFocusPoint(context, bitmap)
            cropAroundPoint(
                context, bitmap,
                focus["x"] ?: (bitmap.width / 2f),
                focus["y"] ?: (bitmap.height / 2f),
                targetWidth, targetHeight
            )
        } catch (e: Exception) {
            WorkerLogger.e(context, FOCUS_TAG, "Smart crop failed, centre-cropping: ${e.message}")
            Log.e(FOCUS_TAG, "Smart crop failed", e)
            cropAroundPoint(context, bitmap, bitmap.width / 2f, bitmap.height / 2f, targetWidth, targetHeight)
        } catch (e: Error) {
            WorkerLogger.e(context, FOCUS_TAG, "Native error in smart crop, centre-cropping: ${e.message}")
            Log.e(FOCUS_TAG, "Native error in smart crop", e)
            cropAroundPoint(context, bitmap, bitmap.width / 2f, bitmap.height / 2f, targetWidth, targetHeight)
        }
    }

    private fun saveCurrentWallpaper(context: Context, bitmap: android.graphics.Bitmap) {
        try {
            val dir = context.filesDir
            val target = java.io.File(dir, "live_wallpaper.jpg")
            val temp = java.io.File(dir, "live_wallpaper.jpg.tmp")
            val stream = java.io.FileOutputStream(temp)
            bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, stream)
            stream.close()
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            Log.d("Wallify", "Saved wallpaper to ${target.absolutePath}")
            val intent = android.content.Intent("com.rk.wallify.LIVE_WALLPAPER_UPDATED")
            intent.setPackage(context.packageName)
            context.sendBroadcast(intent)
        } catch (e: Exception) {
            Log.e("Wallify", "Failed to save wallpaper bitmap", e)
        }
    }

    /** Crops the largest screen-aspect region centred as close to (focusX, focusY) as the image allows. */
    private fun cropAroundPoint(
        context: Context,
        bitmap: Bitmap,
        focusX: Float,
        focusY: Float,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap {
        val targetAspect = targetWidth.toDouble() / targetHeight.toDouble()
        val imgW = bitmap.width
        val imgH = bitmap.height
        val imgAspect = imgW.toDouble() / imgH.toDouble()

        val cropW: Int
        val cropH: Int
        if (imgAspect > targetAspect) {
            cropH = imgH
            cropW = (imgH * targetAspect).toInt().coerceIn(1, imgW)
        } else {
            cropW = imgW
            cropH = (imgW / targetAspect).toInt().coerceIn(1, imgH)
        }

        val cropLeft = (focusX - cropW / 2f).toInt().coerceIn(0, imgW - cropW)
        val cropTop = (focusY - cropH / 2f).toInt().coerceIn(0, imgH - cropH)

        val panRoom = when {
            imgW - cropW > 0 -> "horizontal pan room ${imgW - cropW}px"
            imgH - cropH > 0 -> "vertical pan room ${imgH - cropH}px"
            else -> "image already matches screen aspect, no pan room"
        }
        focusLog(
            context,
            "Crop ${cropW}x$cropH at ($cropLeft, $cropTop) from ${imgW}x$imgH " +
                "(image aspect ${"%.3f".format(imgAspect)}, screen aspect ${"%.3f".format(targetAspect)}, $panRoom) " +
                "-> scaled to ${targetWidth}x$targetHeight"
        )

        val cropped = Bitmap.createBitmap(bitmap, cropLeft, cropTop, cropW, cropH)
        val scaled = cropped.scale(targetWidth, targetHeight, true)
        if (cropped !== scaled && cropped !== bitmap) cropped.recycle()
        return scaled
    }

    private fun trackWallpaperChange(context: Context, imagePath: String) {
        try {
            val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)

            val count = prefs.getInt("flutter.totalWallpaperChanges", 0) + 1
            prefs.edit().putInt("flutter.totalWallpaperChanges", count).apply()

            val recentRaw = prefs.getString("flutter.recentWallpaperInfo", "[]") ?: "[]"
            val recentArr = JSONArray(recentRaw)
            val entry = JSONObject().apply {
                put("path", imagePath)
                put("time", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            }
            recentArr.put(entry)
            while (recentArr.length() > 10) {
                recentArr.remove(0)
            }
            prefs.edit().putString("flutter.recentWallpaperInfo", recentArr.toString()).apply()
        } catch (_: Exception) { }
    }
}
