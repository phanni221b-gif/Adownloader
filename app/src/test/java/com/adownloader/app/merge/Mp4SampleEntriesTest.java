package com.adownloader.app.merge;

import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.Test;

public class Mp4SampleEntriesTest {
  static byte[] box(String type, byte[]... parts) {
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    for (byte[] p : parts) body.write(p, 0, p.length);
    ByteBuffer b = ByteBuffer.allocate(8 + body.size());
    b.putInt(8 + body.size()).put(type.getBytes(StandardCharsets.ISO_8859_1)).put(body.toByteArray());
    return b.array();
  }

  static byte[] ints(long... values) {
    ByteBuffer b = ByteBuffer.allocate(values.length * 4);
    for (long v : values) b.putInt((int) v);
    return b.array();
  }

  static byte[] co64(long... offsets) {
    ByteBuffer b = ByteBuffer.allocate(8 + offsets.length * 8);
    b.putInt(0).putInt(offsets.length);
    for (long o : offsets) b.putLong(o);
    return box("co64", b.array());
  }

  static byte[] entry(String name, int marker) {
    return box(name, ints(marker));
  }

  /** A video track of six 10-byte samples in two chunks (100 and 130), plus a sound track. */
  static byte[] moov(byte[] stsdEntry) {
    byte[] hdlrVide = box("hdlr", ints(0, 0), "vide".getBytes(StandardCharsets.ISO_8859_1), ints(0, 0, 0));
    byte[] hdlrSoun = box("hdlr", ints(0, 0), "soun".getBytes(StandardCharsets.ISO_8859_1), ints(0, 0, 0));
    byte[] video =
        box(
            "trak",
            box("tkhd", ints(0)),
            box(
                "mdia",
                hdlrVide,
                box(
                    "minf",
                    box(
                        "stbl",
                        box("stsd", ints(0, 1), stsdEntry),
                        box("stts", ints(0, 1, 6, 1000)),
                        box("stss", ints(0, 1, 1)),
                        box("stsc", ints(0, 1, 1, 3, 1)),
                        box("stsz", ints(0, 0, 6, 10, 10, 10, 10, 10, 10)),
                        co64(100, 130)))));
    byte[] sound =
        box(
            "trak",
            box("mdia", hdlrSoun, box("minf", box("stbl", box("stsd", ints(0, 0)), box("stsc", ints(0, 0)), box("stsz", ints(0, 4, 0)), co64()))));
    return box("moov", box("mvhd", ints(0)), sound, video);
  }

  @Test
  public void chunksAreSplitAtClipBoundariesAndEachRunGetsItsEntry() throws Exception {
    byte[] a = entry("avc1", 1), b = entry("avc1", 2);
    byte[] out = Mp4SampleEntries.rewrite(moov(a), List.of(a, b), new long[] {1, 3, 5}, new int[] {1, 2, 1});
    var stbl = Mp4SampleEntries.videoStbl(out);
    assertArrayEquals(new long[] {100, 120, 130, 140}, Mp4SampleEntries.chunkOffsets(out, stbl));
    long[][] stsc = Mp4SampleEntries.stsc(out, Mp4SampleEntries.child(out, stbl, "stsc"));
    assertArrayEquals(new long[] {1, 2, 1}, stsc[0]);
    assertArrayEquals(new long[] {2, 1, 2}, stsc[1]);
    assertArrayEquals(new long[] {4, 2, 1}, stsc[2]);
    assertEquals(3, stsc.length);
    var stsd = Mp4SampleEntries.child(out, stbl, "stsd");
    assertEquals(2, ByteBuffer.wrap(out, stsd.body() + 4, 4).getInt());
    // Sizes of every container on the way are right: the whole tree parses to the end.
    assertEquals(out.length, ByteBuffer.wrap(out, 0, 4).getInt());
    assertEquals(6, Mp4SampleEntries.sampleSizes(out, Mp4SampleEntries.child(out, stbl, "stsz")).length);
    assertNotNull(Mp4SampleEntries.child(out, stbl, "stss"));
  }

  @Test
  public void theFileKeepsItsSamplesAndGainsTheNewMovieBoxAtTheEnd() throws Exception {
    byte[] a = entry("hvc1", 1), b = entry("hvc1", 2);
    File f = File.createTempFile("entries", ".mp4");
    try {
      byte[] ftyp = box("ftyp", "isom".getBytes(StandardCharsets.ISO_8859_1));
      byte[] moov = moov(a);
      byte[] mdat = box("mdat", new byte[100]);
      try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
        raf.write(ftyp);
        raf.write(moov);
        raf.write(mdat);
      }
      try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
        FileChannel ch = raf.getChannel();
        Mp4SampleEntries.apply(ch, ch, List.of(a, b), new long[] {1, 4}, new int[] {1, 2});
        assertEquals(2, Mp4SampleEntries.videoSampleEntryCount(ch));
        assertArrayEquals(new int[] {1, 2}, Mp4SampleEntries.videoChunkEntries(ch));
        long[] at = Mp4SampleEntries.findMoov(ch);
        assertEquals(ftyp.length + moov.length + mdat.length, at[0]);
        byte[] type = new byte[4];
        raf.seek(ftyp.length + 4);
        raf.readFully(type);
        assertEquals("free", new String(type, StandardCharsets.ISO_8859_1));
        assertEquals(at[0] + at[1], ch.size());
      }
    } finally {
      f.delete();
    }
  }

  @Test
  public void oneRunLeavesTheChunksAsTheyAre() throws Exception {
    byte[] a = entry("avc1", 1);
    byte[] out = Mp4SampleEntries.rewrite(moov(a), List.of(a), new long[] {1}, new int[] {1});
    var stbl = Mp4SampleEntries.videoStbl(out);
    assertArrayEquals(new long[] {100, 130}, Mp4SampleEntries.chunkOffsets(out, stbl));
    assertEquals(1, Mp4SampleEntries.stsc(out, Mp4SampleEntries.child(out, stbl, "stsc")).length);
  }
}
