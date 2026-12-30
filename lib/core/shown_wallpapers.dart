import 'dart:convert';

import 'package:shared_preferences/shared_preferences.dart';
import 'package:wallify/model/wallpaper_model.dart';

/// Every wallpaper Wallify has set, so the pool never offers one again.
///
/// The background worker keeps this list (ShownWallpapers.kt); keys identify
/// the image rather than its URL, which for Pixabay changes on every request.
/// [keyFor] must give the same key as the Kotlin version.
class ShownWallpapers {
  static const _prefKey = "shownWallpaperKeys";
  static const _maxEntries = 4000;

  static final _wallhavenId = RegExp(r'wallhaven-([A-Za-z0-9]+)\.');
  static final _pexelsId = RegExp(r'^/photos/(\d+)/');
  /// The file name, whichever size the url is for.
  static final _commonsName =
      RegExp(r'^/wikipedia/commons/(?:thumb/)?\w/\w\w/([^/]+)');

  /// Bing keeps the image name in the query: /th?id=OHR.Name_EN-US123_UHD.jpg
  static final _bingName = RegExp(r'[?&]id=OHR\.([^_&]+)_');
  static final _picsumId = RegExp(r'^/id/([^/]+)/');
  static final _pixabayCdnId = RegExp(r'-(\d+)_\d+\.\w+$');

  static String keyFor(String url, [String? id]) {
    final trimmed = url.trim();
    final lower = trimmed.toLowerCase();
    final String rest;
    if (lower.startsWith("https://")) {
      rest = trimmed.substring(8);
    } else if (lower.startsWith("http://")) {
      rest = trimmed.substring(7);
    } else {
      return "file:$trimmed";
    }
    final slash = rest.indexOf('/');
    final host = (slash < 0 ? rest : rest.substring(0, slash)).toLowerCase();
    final path = slash < 0 ? "/" : rest.substring(slash).split('?').first.split('#').first;
    final trimmedId = id?.trim();
    final sourceId = trimmedId != null &&
            trimmedId.isNotEmpty &&
            trimmedId != trimmed &&
            !trimmedId.contains('/')
        ? trimmedId
        : null;

    String? match(RegExp re, String prefix) {
      final m = re.firstMatch(path);
      return m == null ? null : "$prefix:${m[1]}";
    }

    if (host.endsWith("wallhaven.cc")) {
      return match(_wallhavenId, "wallhaven") ?? "$host$path";
    }
    if (host.endsWith("unsplash.com")) return "unsplash:$path";
    if (host.endsWith("pixabay.com")) {
      return (sourceId != null ? "pixabay:$sourceId" : null) ??
          match(_pixabayCdnId, "pixabay") ??
          "$host$path";
    }
    if (host.endsWith("pexels.com")) return match(_pexelsId, "pexels") ?? "$host$path";
    if (host.endsWith("wikimedia.org")) return match(_commonsName, "commons") ?? "$host$path";
    if (host.endsWith("bing.com")) {
      final name = _bingName.firstMatch(rest)?[1];
      return name != null ? "bing:$name" : rest;
    }
    if (host.endsWith("picsum.photos")) return match(_picsumId, "picsum") ?? "$host$path";
    return "$host$path";
  }

  /// Keys [w] may have been recorded under: its own, and its cached copy's.
  static List<String> keysOf(Wallpaper w) => [
        keyFor(w.url, w.id),
        "cache:${w.id.replaceAll(RegExp(r'[^A-Za-z0-9_-]'), '_')}",
      ];

  /// The shown keys, as the worker last saved them.
  static Future<Set<String>> load() async {
    final prefs = await SharedPreferences.getInstance();
    // The worker writes this from another isolate (or process).
    await prefs.reload();
    return _read(prefs).toSet();
  }

  static bool wasShown(Set<String> shown, Wallpaper w) =>
      keysOf(w).any(shown.contains);

  /// Records [w], set by hand, so automatic changes don't bring it back.
  static Future<void> record(Wallpaper w) async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.reload();
    final keys = _read(prefs);
    for (final key in keysOf(w)) {
      keys.remove(key);
      keys.add(key);
    }
    final kept = keys.length > _maxEntries
        ? keys.sublist(keys.length - _maxEntries)
        : keys;
    await prefs.setString(_prefKey, jsonEncode(kept));
  }

  static List<String> _read(SharedPreferences prefs) {
    final raw = prefs.getString(_prefKey);
    if (raw == null) return [];
    try {
      return (jsonDecode(raw) as List).map((e) => e.toString()).toList();
    } catch (_) {
      return [];
    }
  }
}
