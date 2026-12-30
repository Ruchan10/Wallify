import 'package:flutter_test/flutter_test.dart';
import 'package:wallify/services/wallpaper_api_service.dart';

Map<String, dynamic> _page(int index, int id, String name, int w, int h) => {
      'pageid': id,
      'index': index,
      'imageinfo': [
        {
          'width': w,
          'height': h,
          'url': 'https://upload.wikimedia.org/wikipedia/commons/a/ab/$name?utm_source=x',
          'thumburl':
              'https://thumb.wikimedia.org/wikipedia/commons/thumb/a/ab/$name/1920px-$name?utm_source=x',
        }
      ],
    };

void main() {
  final commons = {
    'query': {
      'pages': [
        _page(3, 30, 'small.jpg', 1500, 2000),
        _page(2, 20, 'wide.jpg', 6000, 4000),
        _page(1, 10, 'tall.jpg', 4000, 6000),
      ],
    },
  };

  test('commons results keep search order and use resized copies', () {
    final all = WallpaperApiService.parseCommons(commons);
    expect(all.map((w) => w.id), ['commons_10', 'commons_20', 'commons_30']);
    expect(all.map((w) => w.url.split('/').last),
        ['1920px-tall.jpg', '3840px-wide.jpg', 'small.jpg']);
    expect((all[0].width, all[0].height), (1920, 2880));
    expect((all[1].width, all[1].height), (3840, 2560));
  });

  test('commons results are filtered by orientation', () {
    final tall = WallpaperApiService.parseCommons(commons, orientation: 'portrait');
    expect(tall.map((w) => w.id), ['commons_10', 'commons_30']);
    final wide = WallpaperApiService.parseCommons(commons, orientation: 'landscape');
    expect(wide.map((w) => w.id), ['commons_20']);
  });

  test('commons answers without results are empty', () {
    expect(WallpaperApiService.parseCommons({'batchcomplete': true}), isEmpty);
  });

  test('search operators in a tag are dropped from the commons query', () {
    expect(
      WallpaperApiService.commonsQuery('night-city: "neon"'),
      startsWith('night city neon incategory:'),
    );
    expect(WallpaperApiService.commonsQuery(null), startsWith('incategory:'));
  });

  test('bing uses the portrait crop unless landscape is asked for', () {
    final data = {
      'images': [
        {'urlbase': '/th?id=OHR.Edinburgh_EN-US6050853867'},
        {'urlbase': null},
      ],
    };
    final w = WallpaperApiService.parseBing(data).single;
    expect(w.id, 'bing_Edinburgh');
    expect(w.url, 'https://www.bing.com/th?id=OHR.Edinburgh_EN-US6050853867_1080x1920.jpg');
    expect(
      WallpaperApiService.parseBing(data, orientation: 'landscape').single.url,
      endsWith('_UHD.jpg'),
    );
  });
}
