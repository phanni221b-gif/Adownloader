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
