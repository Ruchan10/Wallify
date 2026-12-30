import 'package:flutter_test/flutter_test.dart';
import 'package:wallify/core/shown_wallpapers.dart';
import 'package:wallify/model/wallpaper_model.dart';

// Keep in step with ShownWallpapers.kt: the worker records these keys.
void main() {
  test('keys identify the image, not the URL', () {
    expect(
      ShownWallpapers.keyFor('https://w.wallhaven.cc/full/9d/wallhaven-9dkeqd.jpg', '9dkeqd'),
      'wallhaven:9dkeqd',
    );
    expect(
      ShownWallpapers.keyFor('https://images.unsplash.com/photo-1500-abc?ixid=one&w=1080'),
      ShownWallpapers.keyFor('https://images.unsplash.com/photo-1500-abc?ixid=two&q=80'),
    );
    // Pixabay's download URL changes per request; the id doesn't.
    expect(ShownWallpapers.keyFor('https://pixabay.com/get/gabc_1280.jpg', '195893'), 'pixabay:195893');
    expect(ShownWallpapers.keyFor('https://pixabay.com/get/gxyz_1280.jpg', '195893'), 'pixabay:195893');
    expect(
      ShownWallpapers.keyFor('https://cdn.pixabay.com/photo/2013/10/15/09/12/flower-195893_1280.jpg'),
      'pixabay:195893',
    );
    expect(
      ShownWallpapers.keyFor('https://images.pexels.com/photos/3408744/pexels-photo-3408744.jpeg?auto=compress'),
      'pexels:3408744',
    );
    // Any size of a Commons file, and every Bing size, is the same image.
    for (final url in [
      'https://thumb.wikimedia.org/wikipedia/commons/thumb/b/b9/Space_needle.jpg/1920px-Space_needle.jpg',
      'https://upload.wikimedia.org/wikipedia/commons/b/b9/Space_needle.jpg?utm_source=x',
    ]) {
      expect(ShownWallpapers.keyFor(url), 'commons:Space_needle.jpg');
    }
    expect(
      ShownWallpapers.keyFor('https://www.bing.com/th?id=OHR.CapeNeddick_EN-US2663088849_1080x1920.jpg'),
      'bing:CapeNeddick',
    );
    expect(
      ShownWallpapers.keyFor('https://www.bing.com/th?id=OHR.Edinburgh_EN-US6050853867_UHD.jpg'),
      'bing:Edinburgh',
    );
    expect(ShownWallpapers.keyFor('https://picsum.photos/id/10/2500/1667'), 'picsum:10');
    expect(ShownWallpapers.keyFor('/storage/emulated/0/Pictures/a.jpg'), 'file:/storage/emulated/0/Pictures/a.jpg');
    // An id that is really the url (old entries) is ignored.
    expect(
      ShownWallpapers.keyFor('https://example.com/a.jpg?x=1', 'https://example.com/a.jpg?x=1'),
      'example.com/a.jpg',
    );
  });

  test('a wallpaper counts as shown under its cached copy too', () {
    final w = Wallpaper(id: 'ab:c', url: 'https://w.wallhaven.cc/full/ab/wallhaven-abc123.png');
    expect(ShownWallpapers.keysOf(w), ['wallhaven:abc123', 'cache:ab_c']);
    expect(ShownWallpapers.wasShown({'cache:ab_c'}, w), isTrue);
    expect(ShownWallpapers.wasShown({'wallhaven:zzz'}, w), isFalse);
  });
}
