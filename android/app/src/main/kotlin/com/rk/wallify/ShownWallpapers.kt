package com.rk.wallify

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Every wallpaper Wallify has set, oldest first, so it isn't shown again.
 *
 * Entries are keys for the image itself rather than its URL: Pixabay hands out
 * a new download URL on every request and Unsplash adds tracking parameters,
 * so the same picture rarely has the same URL twice. The Dart side
 * (lib/core/shown_wallpapers.dart) computes the same keys to leave shown
 * wallpapers out when it refreshes the pool; keep [keyFor] in step with it.
 */
internal object ShownWallpapers {
    const val PREF_KEY = "flutter.shownWallpaperKeys"

    /** About two months of changes every 15 minutes on both screens. */
    private const val MAX_ENTRIES = 4000

    private const val LEGACY_USED_URLS_KEY = "usedWallpaperUrls"
    private const val LEGACY_USED_FOLDER_KEY = "usedFolderPaths"

    private val wallhavenId = Regex("wallhaven-([A-Za-z0-9]+)\\.")
    private val pexelsId = Regex("^/photos/(\\d+)/")
    /** The file name, whichever size the url is for. */
    private val commonsName = Regex("^/wikipedia/commons/(?:thumb/)?\\w/\\w\\w/([^/]+)")

    /** Bing keeps the image name in the query: /th?id=OHR.Name_EN-US123_UHD.jpg */
    private val bingName = Regex("[?&]id=OHR\\.([^_&]+)_")
    private val picsumId = Regex("^/id/([^/]+)/")
    private val pixabayCdnId = Regex("-(\\d+)_\\d+\\.\\w+$")

    /** The image's key; [id] is the source's own id, when known. */
    fun keyFor(url: String, id: String? = null): String {
        val trimmed = url.trim()
        val rest = when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed.substring(8)
            trimmed.startsWith("http://", ignoreCase = true) -> trimmed.substring(7)
            else -> return "file:$trimmed"
        }
        val slash = rest.indexOf('/')
        val host = (if (slash < 0) rest else rest.substring(0, slash)).lowercase()
        val path = if (slash < 0) "/" else rest.substring(slash).substringBefore('?').substringBefore('#')
        val sourceId = id?.trim()?.takeIf { it.isNotEmpty() && it != trimmed && '/' !in it }

        return when {
            host.endsWith("wallhaven.cc") ->
                wallhavenId.find(path)?.let { "wallhaven:${it.groupValues[1]}" } ?: "$host$path"
            host.endsWith("unsplash.com") -> "unsplash:$path"
            host.endsWith("pixabay.com") ->
                sourceId?.let { "pixabay:$it" }
                    ?: pixabayCdnId.find(path)?.let { "pixabay:${it.groupValues[1]}" }
                    ?: "$host$path"
            host.endsWith("pexels.com") ->
                pexelsId.find(path)?.let { "pexels:${it.groupValues[1]}" } ?: "$host$path"
            host.endsWith("wikimedia.org") ->
                commonsName.find(path)?.let { "commons:${it.groupValues[1]}" } ?: "$host$path"
            host.endsWith("bing.com") ->
                bingName.find(rest)?.let { "bing:${it.groupValues[1]}" } ?: rest
            host.endsWith("picsum.photos") ->
                picsumId.find(path)?.let { "picsum:${it.groupValues[1]}" } ?: "$host$path"
            else -> "$host$path"
        }
    }

    /** A file in the local wallpaper cache, which is named after the source's id. */
    fun cacheKeyFor(path: String) = "cache:${File(path).nameWithoutExtension}"

    /** The shown wallpapers, oldest first. Knows how recently each one was shown. */
    class Ledger(keys: List<String>) {
        private val order = HashMap<String, Int>(keys.size * 2)

        init {
            keys.forEachIndexed { i, key -> order[key] = i }
        }

        val size get() = order.size

        /** Higher is more recent; null when none of [keys] was ever shown. */
        fun lastShown(keys: List<String>): Int? = keys.mapNotNull { order[it] }.maxOrNull()

        fun wasShown(keys: List<String>) = keys.any { it in order }
    }

    fun load(context: Context): Ledger = Ledger(readKeys(context))

    /** Adds [keys] as the most recently shown. */
    fun record(context: Context, keys: Collection<String>) {
        if (keys.isEmpty()) return
        val all = LinkedHashSet(readKeys(context))
        for (key in keys) {
            all.remove(key)
            all.add(key)
        }
        val kept = all.toList().takeLast(MAX_ENTRIES)
        // commit: a run repeated in a new process must see this.
        prefs(context).edit().putString(PREF_KEY, JSONArray(kept).toString()).commit()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)

    private const val MIGRATED_KEY = "shownWallpapersMigrated"

    private fun readKeys(context: Context): List<String> {
        val prefs = prefs(context)
        val keys = try {
            JSONArray(prefs.getString(PREF_KEY, "[]") ?: "[]").let { arr ->
                (0 until arr.length()).map { arr.getString(it) }
            }
        } catch (_: Exception) {
            emptyList()
        }
        return if (prefs.getBoolean(MIGRATED_KEY, false)) keys else migrate(context, keys)
    }

    /**
     * Seeds the list from History and the old per-cycle "used" lists, which
     * were cleared every time the pool ran out and are no longer used.
     */
    private fun migrate(context: Context, existing: List<String>): List<String> {
        val prefs = prefs(context)
        val keys = LinkedHashSet<String>()

        // History is newest first.
        try {
            val history = JSONArray(prefs.getString("flutter.wallpaperHistory", "[]") ?: "[]")
            for (i in history.length() - 1 downTo 0) {
                val entry = history.optJSONObject(i) ?: continue
                val url = entry.optString("url", "")
                if (url.isNotEmpty()) keys.add(keyFor(url, entry.optString("id", "")))
            }
        } catch (_: Exception) {
        }
        for (legacyKey in listOf(LEGACY_USED_URLS_KEY, LEGACY_USED_FOLDER_KEY)) {
            try {
                val arr = JSONArray(prefs.getString(legacyKey, "[]") ?: "[]")
                for (i in 0 until arr.length()) {
                    val path = arr.optString(i, "")
                    if (path.isEmpty()) continue
                    keys.add(if (path.startsWith("/") && legacyKey == LEGACY_USED_URLS_KEY) cacheKeyFor(path) else keyFor(path))
                }
            } catch (_: Exception) {
            }
        }

        // Anything recorded before this ran is newer than History.
        for (key in existing) {
            keys.remove(key)
            keys.add(key)
        }
        val list = keys.toList().takeLast(MAX_ENTRIES)
        prefs.edit()
            .putString(PREF_KEY, JSONArray(list).toString())
            .putBoolean(MIGRATED_KEY, true)
            .remove(LEGACY_USED_URLS_KEY)
            .remove(LEGACY_USED_FOLDER_KEY)
            .commit()
        return list
    }

    /** Keys of the user's favorites, which are rotated rather than shown once. */
    fun favoriteKeys(context: Context): Set<String> {
        val prefs = prefs(context)
        val entries = mutableListOf<JSONObject>()
        try {
            when (val raw = prefs.all["flutter.favWallpaper"]) {
                is String -> {
                    // Dart writes string lists with a "<prefix>!" marker in front of the JSON.
                    val json = if (raw.contains("![")) raw.substringAfter("!") else raw
                    val arr = JSONArray(json)
                    for (i in 0 until arr.length()) {
                        when (val item = arr.get(i)) {
                            is JSONObject -> entries.add(item)
                            is String -> try { entries.add(JSONObject(item)) } catch (_: Exception) {}
                        }
                    }
                }
                is Set<*> -> raw.forEach { item ->
                    try { entries.add(JSONObject(item.toString())) } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
        }
        val keys = mutableSetOf<String>()
        for (entry in entries) {
            val url = entry.optString("url", "")
            if (url.isEmpty()) continue
            keys.add(keyFor(url, entry.optString("id", "")))
            entry.optString("id", "").takeIf { it.isNotEmpty() }?.let {
                keys.add("cache:" + it.replace(Regex("[^A-Za-z0-9_-]"), "_"))
            }
        }
        return keys
    }
}
