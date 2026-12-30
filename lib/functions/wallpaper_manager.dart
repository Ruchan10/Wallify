import 'dart:async';

import 'dart:math';

import 'package:flutter/material.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:wallify/core/shown_wallpapers.dart';
import 'package:wallify/core/user_shared_prefs.dart';
import 'package:wallify/functions/wallpaper_cache_manager.dart';
import 'package:wallify/model/wallpaper_model.dart';
import 'package:wallify/services/wallpaper_api_service.dart';

class WallpaperManager {
  /// Favorites and one [page] of the internet sources in [sources].
  static Future<List<Wallpaper>> fetchImagesFromAllSources({
    List<String>? sources,
    int page = 1,
    bool includeFavorites = true,
  }) async {
    final selected = sources ?? ["internet", "favorites"];
    final urls = <Wallpaper>[];
    final seen = <String>{};

    try {
      if (includeFavorites && selected.contains("favorites")) {
        for (final w in await UserSharedPrefs.getFavWallpapers()) {
          if (seen.add(w.url)) urls.add(w);
        }
      }

      if (selected.contains("internet")) {
        final tag = await UserSharedPrefs.getRandomTag();
        final internetSources = WallpaperApiService.searchableSources;
        final results = await WallpaperApiService.fetchAll(
          sources: internetSources,
          optionsFor: (source) => FetchOptions(
            query: tag,
            page: page,
            perPage: 15,
            // Auto-change always uses the best-rated wallpapers, regardless
            // of the sort picked in Discover.
            sorting: "toplist",
            purity: "SFW",
            orientation: "portrait",
          ),
        );

        for (final w in results) {
          if (seen.add(w.url)) urls.add(w);
        }
      }

      if (selected.contains("toppicks")) {
        for (final w in await fetchTopPicks(page: page)) {
          if (seen.add(w.url)) urls.add(w);
        }
      }
    } catch (e) {
      debugPrint("Error fetching images: $e");
    }
    return urls;
  }

  /// Every source's best portrait wallpapers for the saved Top Picks period,
  /// alternating between sources. Ignores tags.
  static Future<List<Wallpaper>> fetchTopPicks({int page = 1}) async {
    final range = await UserSharedPrefs.getTopPicksRange();
    final results = await WallpaperApiService.fetchEach(
      sources: WallpaperApiService.curatedSources,
      optionsFor: (source) => FetchOptions(
        // Bing has only two pages: cycle through them however deep the
        // others are.
        page: source == "bing" ? (page - 1) % 2 + 1 : page,
        perPage: 15,
        sorting: "toplist",
        range: range,
        purity: "SFW",
        orientation: "portrait",
        bestOf: true,
      ),
    );
    // An empty page is what sends the caller back to page 1, so don't let Bing
    // hide that the others have run out.
    // With no other source on, it runs out after its own two pages.
    final onlyBing = results.length == 1 && results.containsKey("bing");
    if (onlyBing
        ? page > 2
        : results.entries.every(
            (e) => e.key == "bing" || (e.value ?? []).isEmpty)) {
      return [];
    }
    // Unsplash's popular and Pexels' curated feeds can't be limited to
    // portrait, so drop the landscape images here.
    bool portrait(Wallpaper w) => (w.aspectRatio ?? 0) <= 1;
    return WallpaperApiService.interleave([
      for (final list in results.values)
        if (list != null) list.where(portrait).toList(),
    ]);
  }

  static Future<bool?> validateTag(String tag) {
    return WallpaperApiService.validateTag(tag);
  }

  static Timer? _refreshTimer;
  static int _refreshGeneration = 0;

  /// Tags or sources changed since the last refresh (see [scheduleRefresh]).
  static bool _settingsChanged = false;

  /// Refreshes the pool the background worker picks from, after settings
  /// stop changing for a moment. Several quick edits (adding three tags,
  /// toggling sources) cost one fetch, and a run still in progress is
  /// abandoned when a newer one starts.
  static void scheduleRefresh({
    Duration delay = const Duration(milliseconds: 1200),
  }) {
    _settingsChanged = true;
    _refreshTimer?.cancel();
    _refreshTimer = Timer(delay, () => refreshPool());
  }

  /// Never-shown wallpapers a refresh tries to gather.
  static const _wantedFresh = 30;

  /// Pages a refresh looks through for them.
  static const _maxPages = 4;

  /// How deep the toplists have been used up; shared with the worker.
  static const _fetchPageKey = "fetchPageCursor";

  /// Fetches a new pool now and saves it. Local caching continues in the
  /// background after this returns. Wallpapers already shown are left out:
  /// toplists barely change, so this reads deeper pages until it finds
  /// enough new ones, and remembers how deep it got.
  static Future<void> refreshPool() async {
    _refreshTimer?.cancel();
    final generation = ++_refreshGeneration;
    bool stale() => generation != _refreshGeneration;

    try {
      final sources = await UserSharedPrefs.getWallpaperSources();
      if (!sources.any(const {"internet", "favorites", "toppicks"}.contains)) {
        return;
      }
      final shown = await ShownWallpapers.load();
      final urls = <String>{};
      final favorites = <Wallpaper>[];
      if (sources.contains("favorites")) {
        for (final w in await UserSharedPrefs.getFavWallpapers()) {
          if (urls.add(w.url)) favorites.add(w);
        }
      }

      final fresh = <Wallpaper>[];
      if (sources.contains("internet") || sources.contains("toppicks")) {
        final prefs = await SharedPreferences.getInstance();
        var page = max(1, prefs.getInt(_fetchPageKey) ?? 1);
        var foundAny = false;
        for (var i = 0; i < _maxPages && fresh.length < _wantedFresh; i++) {
          final fetched = await fetchImagesFromAllSources(
            sources: sources,
            page: page,
            includeFavorites: false,
          );
          if (stale()) return;
          if (fetched.isEmpty) {
            // Past the last page, or offline: back to the first.
            if (page == 1) break;
            page = 1;
            continue;
          }
          foundAny = true;
          for (final w in fetched) {
            if (!ShownWallpapers.wasShown(shown, w) && urls.add(w.url)) {
              fresh.add(w);
            }
          }
          page++;
        }
        if (foundAny) await prefs.setInt(_fetchPageKey, page);
      }

      // Offline, rate limited or nothing new: keep the previous pool rather
      // than emptying it. The worker looks further itself when it runs out.
      if (stale() || (fresh.isEmpty && favorites.isEmpty)) return;

      // After a settings change, stop offering the worker files cached for the
      // old settings now, not once the new pool has cached. Otherwise keep
      // the ones not shown yet, and their pool entries: the worker finds out
      // which wallpaper a cached file is from the pool.
      final keep = <Wallpaper>[];
      if (!_settingsChanged) {
        final dir = await WallpaperCacheManager.cacheDirPath();
        final cached = (await WallpaperCacheManager.getCachedPaths()).toSet();
        for (final w in await UserSharedPrefs.getImageUrls()) {
          if (cached.contains(WallpaperCacheManager.pathFor(dir, w)) &&
              !ShownWallpapers.wasShown(shown, w) &&
              urls.add(w.url)) {
            keep.add(w);
          }
        }
      }
      final pool = [...favorites, ...fresh, ...keep];

      await UserSharedPrefs.saveWallpapers(pool);
      if (_settingsChanged) {
        _settingsChanged = false;
        await WallpaperCacheManager.retainOnly(pool);
      }
      unawaited(
        WallpaperCacheManager.cacheWallpapers(pool, isCancelled: stale),
      );
    } catch (e) {
      debugPrint("Wallpaper pool refresh failed: $e");
    }
  }
}
