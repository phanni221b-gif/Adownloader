package com.adownloader.app.capture;

/** Minimal ISO-BMFF box reading for captured fragments: box lookup and the moof's tfdt. */
final class Fmp4 {
  private Fmp4() {}

  static boolean startsWithInit(byte[] b) {
    String t = type(b, 0);
    return "ftyp".equals(t) || "moov".equals(t);
  }

  /** Offset of the first top-level box of {@code type}, or -1. */
  static int firstBox(byte[] b, String type) {
    return find(b, 0, b.length, type);
  }

  /** baseMediaDecodeTime of the first moof/traf/tfdt, or -1 when absent. */
  static long tfdt(byte[] b) {
    int moof = find(b, 0, b.length, "moof");
    if (moof < 0) return -1;
    long moofSize = size(b, moof, b.length);
    int moofEnd = (int) Math.min(b.length, moof + moofSize);
    int traf = find(b, moof + header(b, moof), moofEnd, "traf");
    if (traf < 0) return -1;
    int trafEnd = (int) Math.min(moofEnd, traf + size(b, traf, moofEnd));
    int tfdt = find(b, traf + header(b, traf), trafEnd, "tfdt");
    if (tfdt < 0) return -1;
    int p = tfdt + header(b, tfdt);
    if (p + 4 > b.length) return -1;
    int version = b[p] & 0xFF;
    p += 4;
    if (version == 1) {
      if (p + 8 > b.length) return -1;
      long v = 0;
      for (int i = 0; i < 8; i++) v = (v << 8) | (b[p + i] & 0xFF);
      return v;
    }
    if (p + 4 > b.length) return -1;
    return u32(b, p);
  }

  /** Timescale of the first track's media header (moov/trak/mdia/mdhd), or 0. */
  static long timescale(byte[] b) {
    int moov = find(b, 0, b.length, "moov");
    if (moov < 0) return 0;
    int moovEnd = (int) Math.min(b.length, moov + size(b, moov, b.length));
    int trak = find(b, moov + header(b, moov), moovEnd, "trak");
    if (trak < 0) return 0;
    int trakEnd = (int) Math.min(moovEnd, trak + size(b, trak, moovEnd));
    int mdia = find(b, trak + header(b, trak), trakEnd, "mdia");
    if (mdia < 0) return 0;
    int mdiaEnd = (int) Math.min(trakEnd, mdia + size(b, mdia, trakEnd));
    int mdhd = find(b, mdia + header(b, mdia), mdiaEnd, "mdhd");
    if (mdhd < 0) return 0;
    int c = mdhd + header(b, mdhd);
    int at = c + ((b[c] & 0xFF) == 1 ? 20 : 12);
    return at + 4 <= mdiaEnd ? u32(b, at) : 0;
  }

  /** Largest track height (tkhd, 16.16) in an init segment's moov, or 0. */
  static int height(byte[] b) {
    int moov = find(b, 0, b.length, "moov");
    if (moov < 0) return 0;
    int moovEnd = (int) Math.min(b.length, moov + size(b, moov, b.length));
    int best = 0;
    int p = moov + header(b, moov);
    while (p + 8 <= moovEnd) {
      long s = size(b, p, moovEnd);
      if (s < 8 || p + s > moovEnd) break;
      if ("trak".equals(type(b, p))) {
        int trakEnd = (int) (p + s);
        int tkhd = find(b, p + header(b, p), trakEnd, "tkhd");
        if (tkhd >= 0) {
          int c = tkhd + header(b, tkhd);
          int at = c + ((b[c] & 0xFF) == 1 ? 88 : 80);
          if (at + 4 <= trakEnd) best = Math.max(best, (int) (u32(b, at) >>> 16));
        }
      }
      p += (int) s;
    }
    return best;
  }

  private static int find(byte[] b, int from, int to, String type) {
    int p = from;
    while (p + 8 <= to) {
      long s = size(b, p, to);
      if (s < 8) return -1;
      if (type.equals(type(b, p))) return p;
      if (p + s > to) return -1;
      p += (int) s;
    }
    return -1;
  }

  private static long size(byte[] b, int p, int end) {
    long s = u32(b, p);
    if (s == 1 && p + 16 <= b.length) {
      long v = 0;
      for (int i = 0; i < 8; i++) v = (v << 8) | (b[p + 8 + i] & 0xFF);
      return v;
    }
    if (s == 0) return end - p;
    return s;
  }

  private static int header(byte[] b, int p) {
    return u32(b, p) == 1 ? 16 : 8;
  }

  private static String type(byte[] b, int p) {
    if (p + 8 > b.length) return "";
    return new String(b, p + 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
  }

  private static long u32(byte[] b, int p) {
    return ((long) (b[p] & 0xFF) << 24)
        | ((b[p + 1] & 0xFF) << 16)
        | ((b[p + 2] & 0xFF) << 8)
        | (b[p + 3] & 0xFF);
  }
}
