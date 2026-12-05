package com.adownloader.app.merge;

import android.content.Context;
import android.database.Cursor;
import android.media.*;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.*;

/**
 * Reads codec, format, timing and rotation of one input with the platform extractor. Only sample
 * times and sizes are scanned (a bounded number); sample data is never loaded into memory.
 */
public final class MediaAnalyzer {
  private MediaAnalyzer() {}

  /** Samples per track scanned for timestamps and frame rate. */
  static final int SCAN = 600;

  public static ClipInfo analyze(Context context, Uri uri, int index) throws Exception {
    ClipInfo info = new ClipInfo();
    info.index = index;
    info.fileBytes = size(context, uri);
    MediaExtractor extractor = new MediaExtractor();
    try {
      extractor.setDataSource(context, uri, null);
      if (extractor.getPsshInfo() != null && !extractor.getPsshInfo().isEmpty()) info.encrypted = true;
      int video = -1, audio = -1;
      for (int t = 0; t < extractor.getTrackCount(); t++) {
        MediaFormat f = extractor.getTrackFormat(t);
        String mime = f.getString(MediaFormat.KEY_MIME);
        if (mime == null) continue;
        if (mime.startsWith("video/")) {
          info.videoTracks++;
          if (video < 0) video = t;
        } else if (mime.startsWith("audio/")) {
          info.audioTracks++;
          if (audio < 0) audio = t;
        }
      }
      if (video >= 0) {
        MediaFormat f = extractor.getTrackFormat(video);
        info.hasVideo = true;
        info.videoMime = f.getString(MediaFormat.KEY_MIME);
        info.width = integer(f, MediaFormat.KEY_WIDTH);
        info.height = integer(f, MediaFormat.KEY_HEIGHT);
        info.rotation = ((integer(f, MediaFormat.KEY_ROTATION) % 360) + 360) % 360;
        info.videoBitrate = integer(f, MediaFormat.KEY_BIT_RATE);
        info.videoDurationUs = duration(f);
        info.videoConfig = config(f);
        info.pixelFormat = pixelFormat(f);
        if (f.containsKey(MediaFormat.KEY_FRAME_RATE))
          try {
            info.frameRate = f.getInteger(MediaFormat.KEY_FRAME_RATE);
          } catch (ClassCastException floating) {
            info.frameRate = f.getFloat(MediaFormat.KEY_FRAME_RATE);
          }
      }
      if (audio >= 0) {
        MediaFormat f = extractor.getTrackFormat(audio);
        info.hasAudio = true;
        info.audioMime = f.getString(MediaFormat.KEY_MIME);
        info.sampleRate = integer(f, MediaFormat.KEY_SAMPLE_RATE);
        info.channels = integer(f, MediaFormat.KEY_CHANNEL_COUNT);
        info.audioBitrate = integer(f, MediaFormat.KEY_BIT_RATE);
        info.audioDurationUs = duration(f);
        info.audioConfig = config(f);
      }
      if (video >= 0) scan(extractor, video, info, true);
      if (audio >= 0) scan(extractor, audio, info, false);
    } finally {
      extractor.release();
    }
    try (MediaMetadataRetriever retriever = new MediaMetadataRetriever()) {
      retriever.setDataSource(context, uri);
      String mime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE);
      if (mime != null) info.container = mime;
      String rotation =
          retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
      if (rotation != null && info.rotation == 0)
        info.rotation = ((Integer.parseInt(rotation.trim()) % 360) + 360) % 360;
      String bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE);
      if (bitrate != null) info.bitrate = Long.parseLong(bitrate.trim());
      String ms = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
      if (ms != null) info.durationUs = Long.parseLong(ms.trim()) * 1000;
    } catch (RuntimeException unavailable) {
      // The extractor facts above are enough to plan; the retriever only adds container details.
    }
    info.durationUs = Math.max(info.durationUs, Math.max(info.videoDurationUs, info.audioDurationUs));
    if (info.bitrate <= 0 && info.fileBytes > 0 && info.durationUs > 0)
      info.bitrate = info.fileBytes * 8_000_000L / info.durationUs;
    return info;
  }

  /** First timestamp, frame rate (when the format has none) and anomalies from sample times. */
  private static void scan(MediaExtractor extractor, int track, ClipInfo info, boolean video) {
    for (int t = 0; t < extractor.getTrackCount(); t++) extractor.unselectTrack(t);
    extractor.selectTrack(track);
    extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
    List<Long> times = new ArrayList<>();
    while (times.size() < SCAN) {
      long time = extractor.getSampleTime();
      if (time < 0 && extractor.getSampleTrackIndex() < 0) break;
      if ((extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) info.encrypted = true;
      times.add(time);
      if (!extractor.advance()) break;
    }
    extractor.unselectTrack(track);
    if (times.isEmpty()) {
      info.timestampIssues.add(video ? "NO_VIDEO_SAMPLES" : "NO_AUDIO_SAMPLES");
      return;
    }
    List<Long> sorted = new ArrayList<>(times);
    Collections.sort(sorted);
    long first = sorted.get(0);
    if (first < 0) info.timestampIssues.add("NEGATIVE_TIMESTAMP");
    if (video) info.firstVideoUs = first;
    else info.firstAudioUs = first;
    if (first > 0 && video) info.timestampIssues.add("START_OFFSET");
    for (int i = 1; i < sorted.size(); i++)
      if (sorted.get(i) - sorted.get(i - 1) > 2_000_000L) {
        info.timestampIssues.add("LARGE_GAP");
        break;
      }
    boolean decreasing = false;
    for (int i = 1; i < times.size() && !video; i++)
      if (times.get(i) < times.get(i - 1)) decreasing = true;
    if (decreasing) info.timestampIssues.add("AUDIO_NOT_MONOTONIC");
    if (video && info.frameRate <= 0 && sorted.size() > 2) {
      long span = sorted.get(sorted.size() - 1) - first;
      if (span > 0) info.frameRate = (sorted.size() - 1) * 1_000_000f / span;
    }
  }

  static int integer(MediaFormat format, String key) {
    try {
      return format.containsKey(key) ? format.getInteger(key) : 0;
    } catch (ClassCastException other) {
      return 0;
    }
  }

  static long duration(MediaFormat format) {
    return format.containsKey(MediaFormat.KEY_DURATION) ? format.getLong(MediaFormat.KEY_DURATION) : 0;
  }

  /** A short hash of the codec configuration buffers, equal only for identical stream setups. */
  static String config(MediaFormat format) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      for (String key : List.of("csd-0", "csd-1", "csd-2")) {
        if (!format.containsKey(key)) continue;
        ByteBuffer b = format.getByteBuffer(key);
        if (b == null) continue;
        ByteBuffer copy = b.duplicate();
        copy.rewind();
        byte[] bytes = new byte[copy.remaining()];
        copy.get(bytes);
        digest.update(key.getBytes());
        digest.update(bytes);
      }
      for (String key :
          List.of(MediaFormat.KEY_WIDTH, MediaFormat.KEY_HEIGHT, MediaFormat.KEY_SAMPLE_RATE, MediaFormat.KEY_CHANNEL_COUNT))
        digest.update((key + "=" + integer(format, key) + ";").getBytes());
      byte[] hash = digest.digest();
      StringBuilder out = new StringBuilder();
      for (int i = 0; i < 8; i++) out.append(String.format(Locale.ROOT, "%02x", hash[i]));
      return out.toString();
    } catch (Exception unavailable) {
      return "";
    }
  }

  static String pixelFormat(MediaFormat f) {
    List<String> parts = new ArrayList<>();
    if (f.containsKey(MediaFormat.KEY_PROFILE)) parts.add("profile=" + integer(f, MediaFormat.KEY_PROFILE));
    if (f.containsKey(MediaFormat.KEY_LEVEL)) parts.add("level=" + integer(f, MediaFormat.KEY_LEVEL));
    int transfer = integer(f, MediaFormat.KEY_COLOR_TRANSFER);
    boolean hdr =
        transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG;
    boolean tenBit = hdr;
    String mime = f.getString(MediaFormat.KEY_MIME);
    int profile = integer(f, MediaFormat.KEY_PROFILE);
    if ("video/hevc".equals(mime)
        && (profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
            || profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
            || profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)) tenBit = true;
    if ("video/avc".equals(mime) && profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10)
      tenBit = true;
    parts.add(tenBit ? "yuv420p10" : "yuv420p");
    if (f.containsKey(MediaFormat.KEY_COLOR_STANDARD))
      parts.add("standard=" + integer(f, MediaFormat.KEY_COLOR_STANDARD));
    if (f.containsKey(MediaFormat.KEY_COLOR_RANGE)) parts.add("range=" + integer(f, MediaFormat.KEY_COLOR_RANGE));
    if (hdr) parts.add("HDR");
    return String.join(",", parts);
  }

  public static long size(Context context, Uri uri) {
    try {
      if ("file".equals(uri.getScheme())) return new java.io.File(uri.getPath()).length();
      try (Cursor c =
          context.getContentResolver().query(uri, new String[] {OpenableColumns.SIZE}, null, null, null)) {
        if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
      }
      try (var fd = context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
        return fd == null ? -1 : fd.getLength();
      }
    } catch (Exception unavailable) {
      return -1;
    }
  }
}
