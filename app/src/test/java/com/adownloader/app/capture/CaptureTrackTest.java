package com.adownloader.app.capture;

import static org.junit.Assert.*;

import java.io.*;
import java.nio.file.Files;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

/** Rebuilding one SourceBuffer's track from the buffers the page player appended. */
public class CaptureTrackTest {
  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private static byte[] box(String type, byte[]... children) throws IOException {
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    for (byte[] c : children) body.write(c);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int size = 8 + body.size();
    out.write(new byte[] {(byte) (size >>> 24), (byte) (size >>> 16), (byte) (size >>> 8), (byte) size});
    out.write(type.getBytes("ISO-8859-1"));
    body.writeTo(out);
    return out.toByteArray();
  }

  private static byte[] tfdt(long t, boolean v1) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    b.write(new byte[] {(byte) (v1 ? 1 : 0), 0, 0, 0});
    int n = v1 ? 8 : 4;
    for (int i = n - 1; i >= 0; i--) b.write((int) (t >>> (8 * i)));
    return box("tfdt", b.toByteArray());
  }

  private static byte[] fragment(long t, String payload, boolean v1) throws IOException {
    byte[] moof = box("moof", box("mfhd", new byte[8]), box("traf", box("tfhd", new byte[8]), tfdt(t, v1)));
    byte[] mdat = box("mdat", payload.getBytes("UTF-8"));
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(moof);
    out.write(mdat);
    return out.toByteArray();
  }

  private static byte[] init(String tag) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(box("ftyp", "iso5".getBytes("ISO-8859-1")));
    out.write(box("moov", tag.getBytes("UTF-8")));
    return out.toByteArray();
  }

  private static byte[] concat(byte[]... parts) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) out.write(p);
    return out.toByteArray();
  }

  @Test
  public void readsTfdtVersion0And1() throws Exception {
    assertEquals(90000L, Fmp4.tfdt(fragment(90000, "a", false)));
    assertEquals(5_000_000_000L, Fmp4.tfdt(fragment(5_000_000_000L, "a", true)));
    assertEquals(-1L, Fmp4.tfdt(box("mdat", new byte[4])));
  }

  @Test
  public void fragmentsAreOrderedByDecodeTimeAndASeekRepeatKeepsOneCopy() throws Exception {
    MseCapture.Track track = new MseCapture.Track(tmp.newFile("v.bin"), "video/mp4; codecs=\"avc1.64001f\"");
    byte[] init = init("A"), f0 = fragment(0, "zero", false), f1 = fragment(1000, "one", false),
        f2 = fragment(2000, "two", false);
    track.add(init, true, 1);
    track.add(f2, false, 2);
    track.add(f0, false, 3);
    track.add(f1, false, 4);
    track.add(f1, false, 5);
    File out = track.build();
    assertArrayEquals(concat(init, f0, f1, f2), Files.readAllBytes(out.toPath()));
    assertTrue(track.video);
  }

  @Test
  public void anInitAppendedTogetherWithItsFirstFragmentIsSplit() throws Exception {
    MseCapture.Track track = new MseCapture.Track(tmp.newFile("v.bin"), "video/mp4");
    byte[] init = init("A"), f0 = fragment(0, "zero", false), f1 = fragment(1000, "one", false);
    track.add(concat(init, f0), true, 1);
    track.add(f1, false, 2);
    assertArrayEquals(concat(init, f0, f1), Files.readAllBytes(track.build().toPath()));
  }

  @Test
  public void aQualitySwitchKeepsTheInitWithTheMostData() throws Exception {
    MseCapture.Track track = new MseCapture.Track(tmp.newFile("v.bin"), "video/mp4");
    byte[] low = init("LOW"), high = init("HIGH");
    byte[] a = fragment(0, "a", false), b = fragment(1000, "bbbbbbbbbbbb", false),
        c = fragment(2000, "cccccccccccc", false);
    track.add(low, true, 1);
    track.add(a, false, 2);
    track.add(high, true, 3);
    track.add(b, false, 4);
    track.add(c, false, 5);
    assertArrayEquals(concat(high, b, c), Files.readAllBytes(track.build().toPath()));
  }

  @Test
  public void transportStreamAppendsKeepArrivalOrder() throws Exception {
    MseCapture.Track track = new MseCapture.Track(tmp.newFile("t.bin"), "video/mp2t");
    byte[] x = new byte[] {0x47, 1, 2}, y = new byte[] {0x47, 3, 4};
    track.add(x, false, 1);
    track.add(y, false, 2);
    assertArrayEquals(concat(x, y), Files.readAllBytes(track.build().toPath()));
  }

  @Test
  public void fileNamesAreSafeAndBounded() {
    String name = MseCapture.fileName("a/b:c*?\"<>| 제목".repeat(40));
    assertTrue(name.endsWith(".mp4"));
    assertFalse(name.matches(".*[\\\\/:*?\"<>|].*"));
    assertTrue(name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 200);
    assertTrue(MseCapture.fileName("https://x.test/a").startsWith("재생 저장_"));
    assertEquals("게시물 제목 01.mp4", MseCapture.fileName("  게시물 제목 01 "));
    assertTrue(MseCapture.fileName("").startsWith("재생 저장_"));
  }

  /** tkhd version 0 body with the given picture size (16.16 fixed point). */
  private static byte[] tkhd(int width, int height) throws IOException {
    byte[] body = new byte[84];
    int w = width << 16, h = height << 16;
    for (int i = 0; i < 4; i++) {
      body[76 + i] = (byte) (w >>> (24 - 8 * i));
      body[80 + i] = (byte) (h >>> (24 - 8 * i));
    }
    return box("tkhd", body);
  }

  @Test
  public void initSegmentGivesTheVideoHeight() throws IOException {
    byte[] init =
        concat(
            box("ftyp", "isom".getBytes("ISO-8859-1")),
            box("moov", box("mvhd", new byte[100]), box("trak", tkhd(0, 0)), box("trak", tkhd(1280, 720))));
    assertEquals(720, Fmp4.height(init));
    assertEquals(0, Fmp4.height(box("ftyp", new byte[4])));
  }


  @org.junit.Test
  public void takenNamesAreNumberedFromTwo() {
    org.junit.Assert.assertEquals("게시물 제목.mp4", MseCapture.numbered("게시물 제목.mp4", 1));
    org.junit.Assert.assertEquals("게시물 제목 (2).mp4", MseCapture.numbered("게시물 제목.mp4", 2));
    org.junit.Assert.assertEquals("게시물 제목 (3).mp4", MseCapture.numbered("게시물 제목.mp4", 3));
  }

  @Test
  public void aReopenedPageContinuesTheTrackOfTheSameType() throws Exception {
    String v = "video/mp4; codecs=\"avc1.64001f\"", a = "audio/mp4; codecs=\"mp4a.40.2\"";
    java.util.Map<String, MseCapture.Track> tracks = new java.util.LinkedHashMap<>();
    MseCapture.Track video = new MseCapture.Track(tmp.newFile("v.bin"), v);
    MseCapture.Track audio = new MseCapture.Track(tmp.newFile("a.bin"), a);
    video.add(init("A"), true, 1);
    video.add(fragment(0, "zero", false), false, 2);
    tracks.put("p1:1", video);
    tracks.put("p1:2", audio);
    java.util.Set<String> claimed = new java.util.HashSet<>();
    assertEquals("p1:2", MseCapture.continuing(tracks, claimed, a));
    assertEquals("p1:1", MseCapture.continuing(tracks, claimed, v));
    claimed.add("p1:1");
    // A second video buffer of the reopened page (an ad, say) does not take the same track.
    assertNull(MseCapture.continuing(tracks, claimed, v));
    assertNull(MseCapture.continuing(tracks, new java.util.HashSet<>(), "video/webm"));
  }

  @Test
  public void fragmentsReceivedAgainAfterResumingAreKeptOnce() throws Exception {
    MseCapture.Track track = new MseCapture.Track(tmp.newFile("v.bin"), "video/mp4");
    byte[] init = init("A"), f0 = fragment(0, "zero", false), f1 = fragment(1000, "one", false),
        f2 = fragment(2000, "two", false);
    track.add(init, true, 1);
    track.add(f0, false, 2);
    track.add(f1, false, 3);
    // The page was reopened: same init again, then from a little before where it stopped.
    track.add(init, true, 1);
    track.add(f1, false, 2);
    track.add(f2, false, 3);
    File out = track.build();
    assertArrayEquals(concat(init, f0, f1, f2), Files.readAllBytes(out.toPath()));
  }
}
