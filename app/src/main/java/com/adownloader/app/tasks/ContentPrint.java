package com.adownloader.app.tasks;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import org.json.JSONObject;

/**
 * Content fingerprints of finished batch items, kept with the item so each file is read once: a quick
 * one (size and three sampled 1 MiB blocks) to find candidates, and the SHA-256 of the whole file to
 * confirm that two items really hold the same bytes.
 */
final class ContentPrint {
  private static final int BLOCK = 1 << 20;

  private ContentPrint() {}

  static String quick(Context context, TaskStore.Item item, TaskStore store) {
    return cached(context, item, store, "contentQuick", true);
  }

  static String full(Context context, TaskStore.Item item, TaskStore store) {
    return cached(context, item, store, "contentSha256", false);
  }

  private static String cached(Context context, TaskStore.Item item, TaskStore store, String field, boolean quick) {
    JSONObject secret;
    try {
      secret = store.secret(item.id);
    } catch (Exception unreadable) {
      secret = new JSONObject();
    }
    String key = item.uri + "|" + field;
    if (key.equals(secret.optString(field + "For")) && !secret.optString(field).isEmpty())
      return secret.optString(field);
    String value = compute(context, Uri.parse(item.uri), quick);
    if (value == null) return null;
    try {
      secret.put(field, value).put(field + "For", key);
      store.secret(item.id, secret);
    } catch (Exception ignored) {
      // Computed again next time.
    }
    return value;
  }

  /**
   * The SHA-256 of every track's encoded samples with their times and flags, in file order. Two
   * files that hold the same video and sound but differ in container bytes (a creation time, a box
   * the server writes per request) have the same media print.
   */
  static String media(Context context, TaskStore.Item item, TaskStore store) {
    JSONObject secret;
    try {
      secret = store.secret(item.id);
    } catch (Exception unreadable) {
      secret = new JSONObject();
    }
    String key = item.uri + "|contentMedia";
    if (key.equals(secret.optString("contentMediaFor")) && !secret.optString("contentMedia").isEmpty())
      return secret.optString("contentMedia");
    String value = samples(context, Uri.parse(item.uri));
    if (value == null) return null;
    try {
      secret.put("contentMedia", value).put("contentMediaFor", key);
      store.secret(item.id, secret);
    } catch (Exception ignored) {
      // Computed again next time.
    }
    return value;
  }

  static String samples(Context context, Uri uri) {
    android.media.MediaExtractor extractor = new android.media.MediaExtractor();
    try {
      extractor.setDataSource(context, uri, null);
      int tracks = extractor.getTrackCount();
      if (tracks == 0) return null;
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      for (int t = 0; t < tracks; t++) {
        extractor.selectTrack(t);
        String mime = extractor.getTrackFormat(t).getString(android.media.MediaFormat.KEY_MIME);
        digest.update((t + ":" + mime + ";").getBytes(java.nio.charset.StandardCharsets.UTF_8));
      }
      ByteBuffer buffer = ByteBuffer.allocate(4 << 20);
      ByteBuffer meta = ByteBuffer.allocate(20);
      long count = 0;
      for (int n; (n = extractor.readSampleData(buffer, 0)) >= 0; extractor.advance()) {
        meta.clear();
        meta.putInt(extractor.getSampleTrackIndex()).putLong(extractor.getSampleTime()).putInt(extractor.getSampleFlags()).putInt(n);
        meta.flip();
        digest.update(meta);
        buffer.limit(n).position(0);
        digest.update(buffer);
        buffer.clear();
        count++;
      }
      return count == 0 ? null : count + ":" + hex(digest.digest());
    } catch (Exception unreadable) {
      return null;
    } finally {
      extractor.release();
    }
  }

  static String compute(Context context, Uri uri, boolean quick) {
    try (ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "r")) {
      if (fd == null) return null;
      try (FileInputStream in = new FileInputStream(fd.getFileDescriptor())) {
        FileChannel channel = in.getChannel();
        long size = channel.size();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        ByteBuffer buffer = ByteBuffer.allocate(BLOCK);
        if (quick) {
          for (long at : new long[] {0, Math.max(0, size / 2 - BLOCK / 2), Math.max(0, size - BLOCK)}) {
            buffer.clear();
            long position = at;
            while (buffer.hasRemaining() && position < size) {
              int n = channel.read(buffer, position);
              if (n <= 0) break;
              position += n;
            }
            buffer.flip();
            digest.update(buffer);
          }
          return size + ":" + hex(digest.digest());
        }
        long position = 0;
        while (position < size) {
          buffer.clear();
          int n = channel.read(buffer, position);
          if (n <= 0) break;
          position += n;
          buffer.flip();
          digest.update(buffer);
        }
        return size + ":" + hex(digest.digest());
      }
    } catch (Exception unreadable) {
      return null;
    }
  }

  private static String hex(byte[] bytes) {
    StringBuilder out = new StringBuilder();
    for (byte b : bytes) out.append(String.format("%02x", b));
    return out.toString();
  }
}
