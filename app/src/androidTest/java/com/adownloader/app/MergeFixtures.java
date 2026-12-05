package com.adownloader.app;

import static org.junit.Assert.*;

import android.content.*;
import android.graphics.Bitmap;
import android.media.*;
import android.net.Uri;
import android.provider.MediaStore;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.*;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.*;

/** Test media for merges: fixture copies, colour order checks, sample hashes and sync facts. */
final class MergeFixtures {
  /** Colours of fixtures/merge/c0..c9.mp4 (RGB). */
  static final int[] COLORS = {0xE02020, 0x20C020, 0x2040E0, 0xE0E020, 0xE020E0, 0x20E0E0, 0xF08020, 0x808080, 0x8020C0, 0xFFFFFF};

  static Context target() {
    return InstrumentationRegistry.getInstrumentation().getTargetContext();
  }

  /** Copies a fixture asset to the app's files (once) and returns its file:// address. */
  static Uri file(String name) throws IOException {
    File dir = new File(target().getFilesDir(), "merge-fixtures");
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("dir");
    File out = new File(dir, name);
    if (!out.isFile() || out.length() == 0) {
      try (InputStream in = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("fixtures/merge/" + name);
          OutputStream o = new FileOutputStream(out)) {
        in.transferTo(o);
      }
    }
    return Uri.fromFile(out);
  }

  static List<Uri> colours(int count) throws IOException {
    List<Uri> out = new ArrayList<>();
    for (int i = 0; i < count; i++) out.add(file("c" + (i % 10) + ".mp4"));
    return out;
  }

  /** The palette index nearest to the frame's centre colour at {@code atUs}. */
  static int colourAt(Uri uri, long atUs) throws IOException {
    try (MediaMetadataRetriever r = new MediaMetadataRetriever()) {
      r.setDataSource(target(), uri);
      Bitmap frame = r.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST);
      assertNotNull("no frame at " + atUs, frame);
      int pixel = frame.getPixel(frame.getWidth() / 2, frame.getHeight() / 2);
      frame.recycle();
      return nearest(pixel);
    }
  }

  static int nearest(int pixel) {
    int best = -1;
    long bestDistance = Long.MAX_VALUE;
    for (int i = 0; i < COLORS.length; i++) {
      int c = COLORS[i];
      long dr = ((pixel >> 16) & 255) - ((c >> 16) & 255), dg = ((pixel >> 8) & 255) - ((c >> 8) & 255), db = (pixel & 255) - (c & 255);
      long d = dr * dr + dg * dg + db * db;
      if (d < bestDistance) {
        best = i;
        bestDistance = d;
      }
    }
    return best;
  }

  /** SHA-256 over every sample of the first track of {@code kind}, in order (bit-exactness). */
  static String sampleHash(List<Uri> inputs, String kind) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    ByteBuffer buffer = ByteBuffer.allocate(8 * 1024 * 1024);
    for (Uri input : inputs) {
      MediaExtractor e = new MediaExtractor();
      try {
        e.setDataSource(target(), input, null);
        int track = -1;
        for (int t = 0; t < e.getTrackCount() && track < 0; t++)
          if (String.valueOf(e.getTrackFormat(t).getString(MediaFormat.KEY_MIME)).startsWith(kind + "/")) track = t;
        assertTrue(track >= 0);
        e.selectTrack(track);
        while (true) {
          buffer.clear();
          int n = e.readSampleData(buffer, 0);
          if (n < 0) break;
          byte[] bytes = new byte[n];
          buffer.position(0);
          buffer.get(bytes, 0, n);
          digest.update(bytes);
          e.advance();
        }
      } finally {
        e.release();
      }
    }
    StringBuilder out = new StringBuilder();
    for (byte b : digest.digest()) out.append(String.format(Locale.ROOT, "%02x", b));
    return out.toString();
  }

  /** {durationUs, hasAudio(0/1), width, height} of a file's first video track. */
  static long[] facts(Uri uri) throws IOException {
    MediaExtractor e = new MediaExtractor();
    try {
      e.setDataSource(target(), uri, null);
      long duration = 0, audio = 0, w = 0, h = 0;
      for (int t = 0; t < e.getTrackCount(); t++) {
        MediaFormat f = e.getTrackFormat(t);
        String mime = f.getString(MediaFormat.KEY_MIME);
        if (f.containsKey(MediaFormat.KEY_DURATION)) duration = Math.max(duration, f.getLong(MediaFormat.KEY_DURATION));
        if (mime.startsWith("audio/")) audio = 1;
        if (mime.startsWith("video/") && w == 0) {
          w = f.getInteger(MediaFormat.KEY_WIDTH);
          h = f.getInteger(MediaFormat.KEY_HEIGHT);
        }
      }
      return new long[] {duration, audio, w, h};
    } finally {
      e.release();
    }
  }

  static String videoMime(Uri uri) throws IOException {
    MediaExtractor e = new MediaExtractor();
    try {
      e.setDataSource(target(), uri, null);
      for (int t = 0; t < e.getTrackCount(); t++) {
        String mime = e.getTrackFormat(t).getString(MediaFormat.KEY_MIME);
        if (mime.startsWith("video/")) return mime;
      }
      return "";
    } finally {
      e.release();
    }
  }

  /**
   * For each clip interval [start, start + length): |first video sample − first audio sample|, in
   * microseconds; the largest value.
   */
  static long maxClipStartSkew(Uri uri, List<Long> starts, List<Long> lengths) throws IOException {
    MediaExtractor e = new MediaExtractor();
    try {
      e.setDataSource(target(), uri, null);
      int video = -1, audio = -1;
      for (int t = 0; t < e.getTrackCount(); t++) {
        String mime = e.getTrackFormat(t).getString(MediaFormat.KEY_MIME);
        if (mime.startsWith("video/") && video < 0) video = t;
        if (mime.startsWith("audio/") && audio < 0) audio = t;
      }
      assertTrue(video >= 0 && audio >= 0);
      long[] firstV = new long[starts.size()], firstA = new long[starts.size()];
      Arrays.fill(firstV, -1);
      Arrays.fill(firstA, -1);
      e.selectTrack(video);
      e.selectTrack(audio);
      while (e.getSampleTrackIndex() >= 0) {
        long time = e.getSampleTime();
        for (int i = 0; i < starts.size(); i++)
          if (time >= starts.get(i) && time < starts.get(i) + lengths.get(i)) {
            long[] first = e.getSampleTrackIndex() == video ? firstV : firstA;
            if (first[i] < 0 || time < first[i]) first[i] = time;
            break;
          }
        e.advance();
      }
      long max = 0;
      for (int i = 0; i < starts.size(); i++) {
        assertTrue("clip " + (i + 1) + " has video and audio", firstV[i] >= 0 && firstA[i] >= 0);
        max = Math.max(max, Math.abs(firstV[i] - firstA[i]));
      }
      return max;
    } finally {
      e.release();
    }
  }

  static boolean exists(Uri uri) {
    try (android.database.Cursor c = target().getContentResolver().query(uri, new String[] {MediaStore.MediaColumns._ID}, null, null, null)) {
      return c != null && c.moveToFirst();
    } catch (RuntimeException gone) {
      return false;
    }
  }

  /** Rows (including unpublished ones) this app owns in a test folder. */
  static int rowsIn(String relativePath) {
    Uri collection = MediaStore.setIncludePending(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY));
    try (android.database.Cursor c =
        target()
            .getContentResolver()
            .query(collection, new String[] {MediaStore.MediaColumns._ID}, MediaStore.MediaColumns.RELATIVE_PATH + "=?", new String[] {relativePath}, null)) {
      return c == null ? 0 : c.getCount();
    }
  }

  static void deleteFolder(String relativePath) {
    Uri collection = MediaStore.setIncludePending(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY));
    target().getContentResolver().delete(collection, MediaStore.MediaColumns.RELATIVE_PATH + "=?", new String[] {relativePath});
  }

  /** A copy of a fixture as an app-owned MediaStore video (like a downloaded file). */
  static Uri mediaStoreCopy(String fixture, String relativePath, String name) throws IOException {
    ContentValues values = new ContentValues();
    values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
    values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
    values.put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath);
    Uri uri = target().getContentResolver().insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
    assertNotNull(uri);
    try (InputStream in = target().getContentResolver().openInputStream(file(fixture));
        OutputStream out = target().getContentResolver().openOutputStream(uri, "w")) {
      in.transferTo(out);
    }
    return uri;
  }

  static String sha256(Uri uri) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    try (InputStream in = target().getContentResolver().openInputStream(uri)) {
      byte[] buffer = new byte[1 << 16];
      for (int n; (n = in.read(buffer)) > 0; ) digest.update(buffer, 0, n);
    }
    StringBuilder out = new StringBuilder();
    for (byte b : digest.digest()) out.append(String.format(Locale.ROOT, "%02x", b));
    return out.toString();
  }
}
