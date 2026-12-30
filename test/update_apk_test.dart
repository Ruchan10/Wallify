import 'package:flutter_test/flutter_test.dart';
import 'package:wallify/core/update_manager.dart';

void main() {
  final assets = [
    {'name': 'Wallify.apk', 'browser_download_url': 'all'},
    {'name': 'Wallify-armeabi-v7a.apk', 'browser_download_url': 'arm'},
    {'name': 'Wallify-arm64-v8a.apk', 'browser_download_url': 'arm64'},
  ];

  test('picks the APK for the preferred processor', () {
    expect(UpdateManager.pickApk(assets, ['arm64-v8a', 'armeabi-v7a']), 'arm64');
    expect(UpdateManager.pickApk(assets, ['armeabi-v7a']), 'arm');
  });

  test('falls back when the release has no matching APK', () {
    expect(UpdateManager.pickApk(assets, ['x86_64']), isNull);
    expect(UpdateManager.pickApk(assets.take(1).toList(), ['arm64-v8a']), isNull);
    expect(UpdateManager.pickApk(null, ['arm64-v8a']), isNull);
  });
}
