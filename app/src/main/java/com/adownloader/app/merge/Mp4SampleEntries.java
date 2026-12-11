package com.adownloader.app.merge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;

/**
 * Gives the video track of a finished MP4 one sample entry per encoder configuration, so every clip
 * of a plain join is described by its own parameter sets (SPS/PPS, or VPS/SPS/PPS) as the 'avc1' and
 * 'hvc1' sample entry types require. Players that follow the file format (Apple's, for example)
 * switch configuration where the samples' entry changes; the in-band parameter sets stay for
 * decoders that read only the first entry.
 *
 * <p>Only the movie box changes: the old one becomes a 'free' box and the new one is appended at the
 * end of the file, so no sample moves and every chunk offset stays valid. Plain Java (no Android
 * types), so the box work is testable on the JVM.
 */
public final class Mp4SampleEntries {
  private Mp4SampleEntries() {}

  /** Largest movie box handled; a real one for hours of video is a few MiB. */
  static final long MAX_MOOV = 64L * 1024 * 1024;

  /** A box inside a byte array: type, where it starts and its whole size (header included). */
  static final class Box {
    final String type;
    final int start, size, header;

    Box(String type, int start, int size, int header) {
      this.type = type;
      this.start = start;
      this.size = size;
      this.header = header;
    }

    int body() {
      return start + header;
    }

    int end() {
      return start + size;
    }
  }

  /** Where the top-level movie box is in the file: {offset, size}. */
  static long[] findMoov(FileChannel in) throws IOException {
    long at = 0, length = in.size();
    ByteBuffer head = ByteBuffer.allocate(16);
    while (at + 8 <= length) {
      head.clear();
      read(in, head, at);
      head.flip();
      long size = head.getInt() & 0xffffffffL;
      byte[] type = new byte[4];
      head.get(type);
      if (size == 1) size = head.getLong();
      else if (size == 0) size = length - at;
      if (size < 8 || at + size > length) throw new IOException("MP4_BOX_INVALID");
      if (new String(type, java.nio.charset.StandardCharsets.ISO_8859_1).equals("moov")) {
        if (size > MAX_MOOV) throw new IOException("MP4_MOOV_TOO_LARGE");
        return new long[] {at, size};
      }
      at += size;
    }
    throw new IOException("MP4_MOOV_MISSING");
  }

  static byte[] readMoov(FileChannel in) throws IOException {
    long[] moov = findMoov(in);
    ByteBuffer bytes = ByteBuffer.allocate((int) moov[1]);
    read(in, bytes, moov[0]);
    return bytes.array();
  }

  /** The first sample entry of the first video track (the whole entry box, header included). */
  static byte[] firstVideoSampleEntry(FileChannel in) throws IOException {
    byte[] moov = readMoov(in);
    Box stsd = child(moov, videoStbl(moov), "stsd");
    List<Box> entries = boxes(moov, stsd.body() + 8, stsd.end());
    if (entries.isEmpty()) throw new IOException("MP4_STSD_EMPTY");
    Box e = entries.get(0);
    return java.util.Arrays.copyOfRange(moov, e.start, e.end());
  }

  /** Number of sample entries of the first video track. */
  public static int videoSampleEntryCount(FileChannel in) throws IOException {
    byte[] moov = readMoov(in);
    Box stsd = child(moov, videoStbl(moov), "stsd");
    return ByteBuffer.wrap(moov, stsd.body() + 4, 4).getInt();
  }

  /** The sample description index (1-based) of every chunk of the first video track. */
  public static int[] videoChunkEntries(FileChannel in) throws IOException {
    byte[] moov = readMoov(in);
    Box stbl = videoStbl(moov);
    long[] offsets = chunkOffsets(moov, stbl);
    long[][] stsc = stsc(moov, child(moov, stbl, "stsc"));
    int[] out = new int[offsets.length];
    for (int r = 0; r < stsc.length; r++) {
      int from = (int) stsc[r][0] - 1;
      int to = r + 1 < stsc.length ? (int) stsc[r + 1][0] - 1 : offsets.length;
      for (int c = from; c < to && c < out.length; c++) out[c] = (int) stsc[r][2];
    }
    return out;
  }

  /**
   * Rewrites the movie box so the first video track has the given sample entries, and the samples
   * from {@code runFirstSample[k]} (1-based) up to the next run use entry {@code runEntry[k]}
   * (1-based into {@code entries}). Chunks that cross a run boundary are split there.
   *
   * @param in and {@code out} are positional views of the same file
   */
  static void apply(FileChannel in, FileChannel out, List<byte[]> entries, long[] runFirstSample, int[] runEntry)
      throws IOException {
    if (runFirstSample.length == 0 || runFirstSample[0] != 1 || runFirstSample.length != runEntry.length)
      throw new IllegalArgumentException("runs");
    long[] moovAt = findMoov(in);
    byte[] moov = readMoov(in);
    byte[] rebuilt = rewrite(moov, entries, runFirstSample, runEntry);
    long end = in.size();
    // The new movie box goes after everything else, then the old one stops counting.
    try {
      write(out, ByteBuffer.wrap(rebuilt), end);
      out.force(true);
    } catch (IOException | RuntimeException failed) {
      // Nothing points at the partial box yet; cut it off and leave the file as it was.
      out.truncate(end);
      throw failed;
    }
    write(out, ByteBuffer.wrap("free".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)), moovAt[0] + 4);
    out.force(true);
  }

  /** The new movie box bytes (pure function of its inputs; see {@link #apply}). */
  static byte[] rewrite(byte[] moov, List<byte[]> entries, long[] runFirstSample, int[] runEntry) throws IOException {
    for (int e : runEntry)
      if (e < 1 || e > entries.size()) throw new IllegalArgumentException("entry " + e);
    Box stbl = videoStbl(moov);
    Box stsd = child(moov, stbl, "stsd");
    long[] offsets = chunkOffsets(moov, stbl);
    long[][] stsc = stsc(moov, child(moov, stbl, "stsc"));
    long[] sizes = sampleSizes(moov, child(moov, stbl, "stsz"));
    long sampleCount = sizes.length;

    // Walk the chunks, cutting each at run boundaries.
    List<long[]> chunks = new ArrayList<>(); // {offset, samples, entry}
    long sample = 1;
    int run = 0;
    for (int c = 0; c < offsets.length; c++) {
      long perChunk = samplesInChunk(stsc, c + 1);
      long offset = offsets[c];
      long left = perChunk;
      while (left > 0) {
        while (run + 1 < runFirstSample.length && runFirstSample[run + 1] <= sample) run++;
        long nextBoundary = run + 1 < runFirstSample.length ? runFirstSample[run + 1] : Long.MAX_VALUE;
        long take = Math.min(left, nextBoundary - sample);
        chunks.add(new long[] {offset, take, runEntry[run]});
        for (long s = 0; s < take; s++) {
          if (sample - 1 >= sampleCount) throw new IOException("MP4_CHUNK_SAMPLES_EXCEED_STSZ");
          offset += sizes[(int) (sample - 1)];
          sample++;
        }
        left -= take;
      }
    }
    if (sample - 1 != sampleCount) throw new IOException("MP4_CHUNK_SAMPLES_MISMATCH");

    // stsc: one row whenever samples-per-chunk or entry changes.
    ByteArrayOutputStream rows = new ByteArrayOutputStream();
    int rowCount = 0;
    long lastPer = -1, lastEntry = -1;
    for (int c = 0; c < chunks.size(); c++) {
      long[] k = chunks.get(c);
      if (k[1] == lastPer && k[2] == lastEntry) continue;
      putInt(rows, c + 1);
      putInt(rows, k[1]);
      putInt(rows, k[2]);
      lastPer = k[1];
      lastEntry = k[2];
      rowCount++;
    }
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    putInt(body, 0);
    putInt(body, rowCount);
    body.write(rows.toByteArray());
    byte[] newStsc = box("stsc", body.toByteArray());

    body = new ByteArrayOutputStream();
    putInt(body, 0);
    putInt(body, chunks.size());
    for (long[] k : chunks) putLong(body, k[0]);
    byte[] newCo64 = box("co64", body.toByteArray());

    body = new ByteArrayOutputStream();
    body.write(moov, stsd.body(), 4); // version and flags
    putInt(body, entries.size());
    for (byte[] e : entries) body.write(e);
    byte[] newStsd = box("stsd", body.toByteArray());

    // Rebuild stbl with the three replaced, other children kept in order.
    body = new ByteArrayOutputStream();
    for (Box b : boxes(moov, stbl.body(), stbl.end())) {
      switch (b.type) {
        case "stsd":
          body.write(newStsd);
          break;
        case "stsc":
          body.write(newStsc);
          break;
        case "stco":
        case "co64":
          body.write(newCo64);
          break;
        default:
          body.write(moov, b.start, b.size);
      }
    }
    byte[] newStbl = box("stbl", body.toByteArray());
    return replace(moov, stbl, newStbl);
  }

  /** moov with one nested box replaced; every enclosing container's size is corrected. */
  private static byte[] replace(byte[] moov, Box target, byte[] replacement) throws IOException {
    int delta = replacement.length - target.size;
    ByteArrayOutputStream out = new ByteArrayOutputStream(moov.length + delta);
    out.write(moov, 0, target.start);
    out.write(replacement);
    out.write(moov, target.end(), moov.length - target.end());
    byte[] bytes = out.toByteArray();
    // Containers on the path from moov to the target start before it and end after it.
    for (Box b : path(moov, target)) {
      if (b.header != 8) throw new IOException("MP4_LARGE_CONTAINER");
      ByteBuffer.wrap(bytes, b.start, 4).putInt(b.size + delta);
    }
    return bytes;
  }

  private static List<Box> path(byte[] moov, Box target) throws IOException {
    List<Box> path = new ArrayList<>();
    Box at = boxes(moov, 0, moov.length).get(0);
    while (at.start != target.start) {
      path.add(at);
      Box next = null;
      for (Box b : boxes(moov, at.body(), at.end()))
        if (b.start <= target.start && b.end() >= target.end()) next = b;
      if (next == null) throw new IOException("MP4_PATH");
      at = next;
    }
    return path;
  }

  /** stbl of the first track whose handler is 'vide'. */
  static Box videoStbl(byte[] moov) throws IOException {
    Box root = boxes(moov, 0, moov.length).get(0);
    if (!root.type.equals("moov")) throw new IOException("MP4_NOT_MOOV");
    for (Box trak : boxes(moov, root.body(), root.end())) {
      if (!trak.type.equals("trak")) continue;
      Box mdia = child(moov, trak, "mdia");
      Box hdlr = child(moov, mdia, "hdlr");
      String handler = new String(moov, hdlr.body() + 8, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
      if (!handler.equals("vide")) continue;
      return child(moov, child(moov, mdia, "minf"), "stbl");
    }
    throw new IOException("MP4_NO_VIDEO_TRACK");
  }

  static Box child(byte[] data, Box parent, String type) throws IOException {
    for (Box b : boxes(data, parent.body(), parent.end())) if (b.type.equals(type)) return b;
    throw new IOException("MP4_MISSING_" + type);
  }

  static List<Box> boxes(byte[] data, int from, int to) throws IOException {
    List<Box> out = new ArrayList<>();
    int at = from;
    while (at + 8 <= to) {
      ByteBuffer b = ByteBuffer.wrap(data, at, to - at);
      long size = b.getInt() & 0xffffffffL;
      String type = new String(data, at + 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
      int header = 8;
      if (size == 1) {
        size = b.getLong(at + 8);
        header = 16;
      } else if (size == 0) size = to - at;
      if (size < header || at + size > to) throw new IOException("MP4_BOX_INVALID_" + type);
      out.add(new Box(type, at, (int) size, header));
      at += (int) size;
    }
    return out;
  }

  static long[] chunkOffsets(byte[] moov, Box stbl) throws IOException {
    for (Box b : boxes(moov, stbl.body(), stbl.end())) {
      if (!b.type.equals("stco") && !b.type.equals("co64")) continue;
      ByteBuffer buf = ByteBuffer.wrap(moov, b.body() + 4, b.size - b.header - 4);
      int n = buf.getInt();
      long[] out = new long[n];
      for (int i = 0; i < n; i++) out[i] = b.type.equals("co64") ? buf.getLong() : buf.getInt() & 0xffffffffL;
      return out;
    }
    throw new IOException("MP4_MISSING_CHUNK_OFFSETS");
  }

  /** Rows of {first_chunk, samples_per_chunk, sample_description_index}. */
  static long[][] stsc(byte[] moov, Box stsc) {
    ByteBuffer buf = ByteBuffer.wrap(moov, stsc.body() + 4, stsc.size - stsc.header - 4);
    int n = buf.getInt();
    long[][] rows = new long[n][3];
    for (int i = 0; i < n; i++)
      for (int j = 0; j < 3; j++) rows[i][j] = buf.getInt() & 0xffffffffL;
    return rows;
  }

  static long[] sampleSizes(byte[] moov, Box stsz) {
    ByteBuffer buf = ByteBuffer.wrap(moov, stsz.body() + 4, stsz.size - stsz.header - 4);
    long fixed = buf.getInt() & 0xffffffffL;
    int n = buf.getInt();
    long[] out = new long[n];
    for (int i = 0; i < n; i++) out[i] = fixed != 0 ? fixed : buf.getInt() & 0xffffffffL;
    return out;
  }

  private static long samplesInChunk(long[][] stsc, long chunk) {
    long per = 0;
    for (long[] row : stsc) if (row[0] <= chunk) per = row[1];
    return per;
  }

  private static byte[] box(String type, byte[] body) {
    ByteBuffer b = ByteBuffer.allocate(8 + body.length);
    b.putInt(8 + body.length).put(type.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)).put(body);
    return b.array();
  }

  private static void putInt(ByteArrayOutputStream out, long v) {
    out.write((int) (v >>> 24));
    out.write((int) (v >>> 16));
    out.write((int) (v >>> 8));
    out.write((int) v);
  }

  private static void putLong(ByteArrayOutputStream out, long v) {
    putInt(out, v >>> 32);
    putInt(out, v);
  }

  private static void read(FileChannel in, ByteBuffer dst, long at) throws IOException {
    while (dst.hasRemaining()) {
      int n = in.read(dst, at);
      if (n < 0) break;
      at += n;
    }
  }

  private static void write(FileChannel out, ByteBuffer src, long at) throws IOException {
    while (src.hasRemaining()) at += out.write(src, at);
  }
}
