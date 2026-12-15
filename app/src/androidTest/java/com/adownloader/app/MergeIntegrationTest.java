package com.adownloader.app;

import static org.junit.Assert.*;

import android.content.Context;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.*;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.UiDevice;
import com.adownloader.app.download.TransferControl;
import com.adownloader.app.merge.*;
import com.adownloader.app.tasks.*;
import java.io.File;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.json.JSONObject;
import org.junit.*;
import org.junit.runner.RunWith;

/**
 * The merge engine on the device's real extractor, codecs and MP4 writer, with self-generated
 * media only. Every result is checked independently of the engine's own verification: colour of a
 * frame in every clip (order), sample hashes (lossless), tracks, length, audio/video alignment.
 * Facts are logged as MERGE_FACTS for the report.
 */
@RunWith(AndroidJUnit4.class)
public class MergeIntegrationTest {
  static final String FOLDER = "Movies/AdownloaderTest/";
  private final Context context = MergeFixtures.target();

  @Before
  @After
  public void clean() {
    MergeFixtures.deleteFolder(FOLDER);
    MergeFixtures.deleteFolder(FOLDER + "src/");
  }

  private MergeEngine.Request request(List<Uri> inputs, MergePlanner.Mode mode, String name) {
    MergeEngine.Request r = new MergeEngine.Request();
    r.inputs.addAll(inputs);
    r.mode = mode;
    r.fileName = name;
    r.destination = MergeEngine.Destination.mediaStore(FOLDER);
    r.workDirectory = new File(context.getCacheDir(), "merge-test-work");
    return r;
  }

  private MergeEngine.Result run(MergeEngine engine, MergeEngine.Request r) throws Exception {
    long started = SystemClock.elapsedRealtime();
    MergeEngine.Result result = engine.run(r, (stage, phase, percent) -> {}, new TransferControl());
    Log.i(
        "Adownloader",
        "MERGE_FACTS name=" + r.fileName
            + " inputs=" + r.inputs.size()
            + " mode=" + r.mode
            + " method=" + result.method
            + " durationMs=" + result.durationMs
            + " bytes=" + result.bytes
            + " elapsedMs=" + (SystemClock.elapsedRealtime() - started)
            + " verification=" + engine.report.optJSONObject("verification")
            + " plan=" + engine.report.optJSONObject("plan"));
    assertTrue(engine.report.getJSONObject("verification").getBoolean("passed"));
    return result;
  }

  /** Palette index of the centre of a frame at each time, with one retriever. */
  private static List<Integer> coloursAt(Uri uri, List<Long> times) throws Exception {
    List<Integer> out = new ArrayList<>();
    try (MediaMetadataRetriever r = new MediaMetadataRetriever()) {
      r.setDataSource(MergeFixtures.target(), uri);
      for (long at : times) {
        android.graphics.Bitmap frame = r.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST);
        assertNotNull("frame at " + at, frame);
        out.add(MergeFixtures.nearest(frame.getPixel(frame.getWidth() / 2, frame.getHeight() / 2)));
        frame.recycle();
      }
    }
    return out;
  }

  private static List<Long> midpoints(int clips, long clipUs) {
    List<Long> out = new ArrayList<>();
    for (int i = 0; i < clips; i++) out.add(i * clipUs + clipUs / 2);
    return out;
  }

  @Test
  public void twoClipsAreJoinedLosslesslyInOrderWithSync() throws Exception {
    List<Uri> inputs = List.of(MergeFixtures.file("c0.mp4"), MergeFixtures.file("c1.mp4"));
    MergeEngine engine = new MergeEngine(context);
    MergeEngine.Result result = run(engine, request(inputs, MergePlanner.Mode.AUTO, "two"));
    assertEquals(MergePlanner.Method.STREAM_COPY, result.method);
    // Lossless: the output's encoded video and audio samples are exactly the inputs', in order.
    assertEquals(MergeFixtures.sampleHash(inputs, "video"), MergeFixtures.sampleHash(List.of(result.output), "video"));
    assertEquals(MergeFixtures.sampleHash(inputs, "audio"), MergeFixtures.sampleHash(List.of(result.output), "audio"));
    assertEquals(List.of(0, 1), coloursAt(result.output, midpoints(2, 2_000_000)));
    long[] facts = MergeFixtures.facts(result.output);
    assertEquals(4_000_000, facts[0], 200_000);
    assertEquals(1, facts[1]);
    long skew = MergeFixtures.maxClipStartSkew(result.output, List.of(0L, 2_000_000L), List.of(2_000_000L, 2_000_000L));
    Log.i("Adownloader", "MERGE_FACTS sync two-clips maxClipStartSkewMs=" + skew / 1000);
    assertTrue("audio/video start skew " + skew, skew <= 100_000);
  }

  @Test
  public void tenFiftyHundredAndTwoHundredClipsKeepTheChosenOrder() throws Exception {
    for (int count : new int[] {10, 50, 100, 200}) {
      List<Uri> inputs = new ArrayList<>();
      List<Integer> expected = new ArrayList<>();
      for (int i = 0; i < count; i++) {
        int colour = (i * 7 + count) % 10; // not the file order 0..9: proves the given order is used
        inputs.add(MergeFixtures.file("c" + colour + ".mp4"));
        expected.add(colour);
      }
      MergeEngine engine = new MergeEngine(context);
      MergeEngine.Result result = run(engine, request(inputs, MergePlanner.Mode.AUTO, "clips-" + count));
      assertEquals(MergePlanner.Method.STREAM_COPY, result.method);
      assertEquals(count, engine.report.getJSONObject("verification").getInt("clipsFound"));
      assertEquals(count * 2_000L, result.durationMs, 300 + count * 40L);
      // Each clip lasts its longer track (AAC ends a few ms after the video), so sample at the real
      // clip length: a fixed 2 s step drifts into the next clip after ~190 clips.
      long clipUs = result.durationMs * 1000 / count;
      assertEquals("clip order for " + count, expected, coloursAt(result.output, midpoints(count, clipUs)));
      assertTrue(engine.report.getJSONObject("verification").getLong("maxClipStartAvSkewMs") <= 100);
      context.getContentResolver().delete(result.output, null, null);
    }
  }

  @Test
  public void differentCodecsAndContainersAreReencodedToH264InOrder() throws Exception {
    List<Uri> inputs = List.of(MergeFixtures.file("c2.mp4"), MergeFixtures.file("hevc.mp4"), MergeFixtures.file("vp9.webm"));
    MergeEngine lossless = new MergeEngine(context);
    try {
      lossless.run(request(inputs, MergePlanner.Mode.LOSSLESS, "lossless-refused"), (s, p, x) -> {}, new TransferControl());
      fail("lossless must refuse different codecs");
    } catch (MergeException refused) {
      assertEquals(MergeException.Stage.PLAN, refused.stage);
      assertEquals("LOSSLESS_NOT_POSSIBLE", refused.code);
    }
    assertEquals("nothing is written when the merge is refused", 0, MergeFixtures.rowsIn(FOLDER));
    MergeEngine engine = new MergeEngine(context);
    MergeEngine.Result result = run(engine, request(inputs, MergePlanner.Mode.AUTO, "codecs"));
    assertEquals(MergePlanner.Method.TRANSCODE, result.method);
    assertEquals("video/avc", MergeFixtures.videoMime(result.output));
    assertEquals(List.of(2, 0, 1), coloursAt(result.output, midpoints(3, 2_000_000)));
    long[] facts = MergeFixtures.facts(result.output);
    assertEquals(6_000_000, facts[0], 400_000);
    assertEquals(1, facts[1]);
  }

  /**
   * A phone's HDR recording (HEVC 10-bit, BT.2020/HLG) between ordinary SDR clips: the compatibility
   * merge tone maps it to SDR H.264 instead of failing in frame processing, and keeps the order.
   */
  @Test
  public void hdrClipBetweenSdrClipsIsToneMappedIntoTheMerge() throws Exception {
    List<Uri> inputs = List.of(MergeFixtures.file("c0.mp4"), MergeFixtures.file("hdr-hlg.mp4"), MergeFixtures.file("c1.mp4"));
    // Phones decode their own 10-bit HEVC; the emulator's software decoder may not.
    android.media.MediaFormat main10 = android.media.MediaFormat.createVideoFormat("video/hevc", 320, 180);
    main10.setInteger(android.media.MediaFormat.KEY_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10);
    boolean decodable = new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).findDecoderForFormat(main10) != null;
    android.util.Log.i("MERGE_FACTS", "hdr-mix main10 decoder available=" + decodable);
    MergeEngine engine = new MergeEngine(context);
    MergeEngine.Result result;
    try {
      result = run(engine, request(inputs, MergePlanner.Mode.AUTO, "hdr-mix"));
    } catch (MergeException failed) {
      if (decodable) throw failed;
      // No 10-bit decoder here: the merge stops cleanly and names the clip it cannot read.
      assertEquals(MergeException.Stage.MERGE, failed.stage);
      assertEquals("HDR_DECODER_UNAVAILABLE_CLIPS_2", failed.code);
      assertEquals("nothing is written", 0, MergeFixtures.rowsIn(FOLDER));
      android.util.Log.i("MERGE_FACTS", "hdr-mix without a 10-bit decoder: " + failed.code + " report=" + engine.report);
      return;
    } finally {
      android.util.Log.i("MERGE_FACTS", "hdr-mix report=" + engine.report);
    }
    assertEquals(MergePlanner.Method.TRANSCODE, result.method);
    assertEquals("video/avc", MergeFixtures.videoMime(result.output));
    JSONObject transcode = engine.report.getJSONObject("transcode");
    assertEquals("the HDR clip is recognised", 1, transcode.getInt("hdrClips"));
    assertNotEquals("tone mapped, not kept as HDR", "KEEP", transcode.getString("hdrMode"));
    List<Integer> colours = coloursAt(result.output, midpoints(3, 2_000_000));
    assertEquals("order kept: first clip", 0, (int) colours.get(0));
    assertEquals("order kept: last clip", 1, (int) colours.get(2));
    long[] facts = MergeFixtures.facts(result.output);
    assertEquals(6_000_000, facts[0], 400_000);
  }

  /** When the device's own codecs stall, the re-encode runs again with Android's software codecs. */
  @Test
  public void aStalledReEncodeIsDoneAgainWithSoftwareCodecs() throws Exception {
    List<Uri> inputs = List.of(MergeFixtures.file("c0.mp4"), MergeFixtures.file("wide.mp4"));
    MergeEngine.Request r = request(inputs, MergePlanner.Mode.AUTO, "software");
    r.stallDeviceCodecs = true;
    MergeEngine engine = new MergeEngine(context);
    MergeEngine.Result result = run(engine, r);
    assertEquals(MergePlanner.Method.TRANSCODE, result.method);
    org.json.JSONArray attempts = engine.report.getJSONObject("transcode").getJSONArray("attempts");
    JSONObject last = attempts.getJSONObject(attempts.length() - 1);
    assertEquals("SOFTWARE", last.getString("codecs"));
    assertEquals("OK", last.getString("result"));
    assertTrue(last.toString(), last.getJSONArray("decoders").length() > 0);
    assertEquals(List.of(0, 2), coloursAt(result.output, midpoints(2, 2_000_000)));
  }

  @Test
  public void differentResolutionsBecomeOneSizeWithoutUpscalingTheResult() throws Exception {
    List<Uri> inputs = List.of(MergeFixtures.file("c0.mp4"), MergeFixtures.file("wide.mp4"));
    MergeEngine engine = new MergeEngine(context);
    MergeEngine.Result result = run(engine, request(inputs, MergePlanner.Mode.AUTO, "sizes"));
    assertEquals(MergePlanner.Method.TRANSCODE, result.method);
    long[] facts = MergeFixtures.facts(result.output);
    // Equal running time: the larger of the two input sizes, never larger than any input.
    assertTrue(facts[2] * facts[3] <= 640L * 360);
    assertEquals(640 * 360, facts[2] * facts[3]);
    assertEquals(List.of(0, 2), coloursAt(result.output, midpoints(2, 2_000_000)));
  }

  @Test
  public void clipWithoutAudioGetsSilenceAndAudioStaysInSync() throws Exception {
    List<Uri> inputs = List.of(MergeFixtures.file("c0.mp4"), MergeFixtures.file("noaudio.mp4"), MergeFixtures.file("c1.mp4"));
    MergeEngine engine = new MergeEngine(context);
    MergeEngine.Result result = run(engine, request(inputs, MergePlanner.Mode.AUTO, "silent"));
    assertEquals(MergePlanner.Method.TRANSCODE, result.method);
    assertEquals(1, MergeFixtures.facts(result.output)[1]);
    List<Long> starts = List.of(0L, 2_000_000L, 4_000_000L), lengths = List.of(2_000_000L, 2_000_000L, 2_000_000L);
    long skew = MergeFixtures.maxClipStartSkew(result.output, starts, lengths);
    Log.i("Adownloader", "MERGE_FACTS sync no-audio-transcode maxClipStartSkewMs=" + skew / 1000);
    assertTrue("skew " + skew, skew <= 250_000);
    assertEquals(List.of(0, 3, 1), coloursAt(result.output, midpoints(3, 2_000_000)));
  }

  @Test
  public void portraitAndLandscapeKeepTheirAspectRatio() throws Exception {
    List<Uri> inputs = List.of(MergeFixtures.file("c0.mp4"), MergeFixtures.file("c1.mp4"), MergeFixtures.file("portrait.mp4"));
    MergeEngine engine = new MergeEngine(context);
    MergeEngine.Result result = run(engine, request(inputs, MergePlanner.Mode.AUTO, "orientation"));
    assertEquals(MergePlanner.Method.TRANSCODE, result.method);
    long[] facts = MergeFixtures.facts(result.output);
    assertEquals("landscape footage is longer: landscape output", 320 * 180, facts[2] * facts[3]);
    try (MediaMetadataRetriever r = new MediaMetadataRetriever()) {
      r.setDataSource(context, result.output);
      android.graphics.Bitmap frame = r.getFrameAtTime(5_000_000, MediaMetadataRetriever.OPTION_CLOSEST);
      assertNotNull(frame);
      assertEquals("portrait clip shown in the middle", 4, MergeFixtures.nearest(frame.getPixel(frame.getWidth() / 2, frame.getHeight() / 2)));
      int edge = frame.getPixel(2, frame.getHeight() / 2);
      int luminance = (((edge >> 16) & 255) + ((edge >> 8) & 255) + (edge & 255)) / 3;
      assertTrue("pillarbox, not stretched: edge luminance " + luminance, luminance < 48);
      frame.recycle();
    }
  }

  @Test
  public void differentAudioFormatIsUnified() throws Exception {
    List<Uri> inputs = List.of(MergeFixtures.file("mono44.mp4"), MergeFixtures.file("c0.mp4"));
    MergeEngine engine = new MergeEngine(context);
    MergeEngine.Result result = run(engine, request(inputs, MergePlanner.Mode.AUTO, "audio-format"));
    assertEquals(MergePlanner.Method.TRANSCODE, result.method);
    assertTrue(engine.report.getJSONObject("plan").getJSONArray("incompatibilities").toString().contains("AUDIO_FORMAT_DIFFERS"));
    long skew = MergeFixtures.maxClipStartSkew(result.output, List.of(0L, 2_000_000L), List.of(2_000_000L, 2_000_000L));
    assertTrue("skew " + skew, skew <= 250_000);
  }

  /** Published (not pending) display name of a result, or null when it is missing or still pending. */
  private String publishedName(Uri uri) {
    try (android.database.Cursor c =
        context
            .getContentResolver()
            .query(uri, new String[] {android.provider.MediaStore.MediaColumns.DISPLAY_NAME, android.provider.MediaStore.MediaColumns.IS_PENDING}, null, null, null)) {
      return c != null && c.moveToFirst() && c.getInt(1) == 0 ? c.getString(0) : null;
    }
  }

  private static int utf8(String s) {
    return s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
  }

  @Test
  public void longKoreanNameAndTheSameNameTwiceAreSavedAndVisible() throws Exception {
    // A page title as a merge name: 120 Korean characters (360 bytes) and an emoji.
    String title = "가나다라마바사아자차카타파하".repeat(9).substring(0, 120) + " 🎬";
    // What the provider does with such a name when nothing shortens it (logged, not asserted).
    android.content.ContentValues values = new android.content.ContentValues();
    values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, title + ".mp4");
    values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
    values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, FOLDER);
    values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
    String probe;
    try {
      Uri raw = context.getContentResolver().insert(android.provider.MediaStore.Video.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
      try (java.io.InputStream in = context.getContentResolver().openInputStream(MergeFixtures.file("c0.mp4"));
          java.io.OutputStream out = context.getContentResolver().openOutputStream(raw, "w")) {
        in.transferTo(out);
      }
      android.content.ContentValues done = new android.content.ContentValues();
      done.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
      context.getContentResolver().update(raw, done, null, null);
      probe = "published bytes=" + (publishedName(raw) == null ? -1 : utf8(publishedName(raw)));
    } catch (Exception e) {
      probe = MergeEngine.describe(e, title);
    }
    Log.i("Adownloader", "MERGE_FACTS long-name provider probe (360+ byte name): " + probe);
    MergeFixtures.deleteFolder(FOLDER);

    List<Uri> inputs = List.of(MergeFixtures.file("c0.mp4"), MergeFixtures.file("wide.mp4"));
    MergeEngine first = new MergeEngine(context);
    MergeEngine.Result a = run(first, request(inputs, MergePlanner.Mode.AUTO, title));
    MergeEngine second = new MergeEngine(context);
    MergeEngine.Result b = run(second, request(inputs, MergePlanner.Mode.AUTO, title));
    String nameA = publishedName(a.output), nameB = publishedName(b.output);
    Log.i("Adownloader", "MERGE_FACTS long-name bytes=" + (nameA == null ? -1 : utf8(nameA)) + "," + (nameB == null ? -1 : utf8(nameB)));
    assertNotNull("first result is published", nameA);
    assertNotNull("second result with the same name is published", nameB);
    assertNotEquals(nameA, nameB);
    assertTrue(utf8(nameA) <= 200 && utf8(nameB) <= 200);
    assertTrue("the name keeps the title's start", nameA.startsWith("가나다라마바사아자차카타파하"));
    assertEquals("NAME", first.report.getString("publishedAs"));
    assertEquals(2, MergeFixtures.rowsIn(FOLDER));
  }

  @Test
  public void whenTheProviderRefusesToPublishTheVerifiedResultIsSavedUnderAShortName() throws Exception {
    List<Uri> inputs = List.of(MergeFixtures.file("c0.mp4"), MergeFixtures.file("wide.mp4"));
    String name = "게시 실패 시험 영상 이름";
    // The provider's rename fails once: the same entry is published under a short name.
    MergeEngine.Request once = request(inputs, MergePlanner.Mode.AUTO, name);
    once.beforePublish = attempt -> {
      if (attempt == 1) throw new IllegalStateException("Failed to build unique file: /storage/emulated/0/" + FOLDER + name + ".mp4");
    };
    MergeEngine e1 = new MergeEngine(context);
    MergeEngine.Result r1 = run(e1, once);
    Log.i("Adownloader", "PUBLISH_TEST once attempts=" + e1.report.optJSONArray("publishAttempts") + " as=" + e1.report.optString("publishedAs"));
    assertEquals("SHORT_NAME", e1.report.getString("publishedAs"));
    String n1 = publishedName(r1.output);
    assertNotNull(n1);
    assertTrue(n1, n1.startsWith(name));
    String detail = e1.report.getJSONArray("publishAttempts").getJSONObject(0).getString("result");
    assertTrue(detail, detail.startsWith("IllegalStateException"));
    assertFalse("no path or name in the diagnostic: " + detail, detail.contains("/storage") || detail.contains(name));
    assertEquals(1, MergeFixtures.rowsIn(FOLDER));
    MergeFixtures.deleteFolder(FOLDER);

    // It fails twice: the verified file is written again as a new entry; the first copy is removed.
    MergeEngine.Request twice = request(inputs, MergePlanner.Mode.AUTO, name);
    twice.beforePublish = attempt -> {
      if (attempt < 3) throw new IllegalStateException("rename failed");
    };
    MergeEngine e2 = new MergeEngine(context);
    Log.i("Adownloader", "PUBLISH_TEST once checked");
    MergeEngine.Result r2 = run(e2, twice);
    Log.i("Adownloader", "PUBLISH_TEST twice attempts=" + e2.report.optJSONArray("publishAttempts") + " as=" + e2.report.optString("publishedAs"));
    assertEquals("NEW_ENTRY", e2.report.getString("publishedAs"));
    assertNotNull(publishedName(r2.output));
    assertEquals(1, MergeFixtures.rowsIn(FOLDER));
    assertEquals(List.of(0, 2), coloursAt(r2.output, midpoints(2, 2_000_000)));
    MergeFixtures.deleteFolder(FOLDER);

    // Every attempt fails: a clear failure, nothing left behind.
    MergeEngine.Request always = request(inputs, MergePlanner.Mode.AUTO, name);
    always.beforePublish = attempt -> {
      throw new IllegalStateException("rename failed");
    };
    MergeEngine e3 = new MergeEngine(context);
    try {
      e3.run(always, (s, p, x) -> {}, new TransferControl());
      fail();
    } catch (MergeException e) {
      assertEquals(MergeException.Stage.SAVE, e.stage);
      assertEquals("PUBLISH_FAILED", e.code);
    }
    assertEquals(3, e3.report.getJSONArray("publishAttempts").length());
    assertEquals(0, MergeFixtures.rowsIn(FOLDER));
  }

  /** Width x height of the decoded frame at each time (one retriever). */
  private static List<String> sizesAt(Uri uri, List<Long> times) throws Exception {
    List<String> out = new ArrayList<>();
    try (MediaMetadataRetriever r = new MediaMetadataRetriever()) {
      r.setDataSource(MergeFixtures.target(), uri);
      for (long at : times) {
        android.graphics.Bitmap frame = r.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST);
        out.add(frame == null ? "none" : frame.getWidth() + "x" + frame.getHeight());
        if (frame != null) frame.recycle();
      }
    }
    return out;
  }

  /** Frame sizes a MediaCodec decoder reports while playing the whole file (output format changes). */
  private static List<String> decoderSizes(Uri uri) throws Exception {
    List<String> sizes = new ArrayList<>();
    android.media.MediaExtractor ex = new android.media.MediaExtractor();
    ex.setDataSource(MergeFixtures.target(), uri, null);
    int track = -1;
    for (int t = 0; t < ex.getTrackCount(); t++)
      if (ex.getTrackFormat(t).getString(android.media.MediaFormat.KEY_MIME).startsWith("video/")) track = t;
    ex.selectTrack(track);
    android.media.MediaFormat format = ex.getTrackFormat(track);
    android.media.MediaCodec codec = android.media.MediaCodec.createDecoderByType(format.getString(android.media.MediaFormat.KEY_MIME));
    codec.configure(format, null, null, 0);
    codec.start();
    android.media.MediaCodec.BufferInfo info = new android.media.MediaCodec.BufferInfo();
    boolean inputDone = false;
    long deadline = SystemClock.elapsedRealtime() + 60_000;
    try {
      while (SystemClock.elapsedRealtime() < deadline) {
        if (!inputDone) {
          int in = codec.dequeueInputBuffer(10_000);
          if (in >= 0) {
            int n = ex.readSampleData(codec.getInputBuffer(in), 0);
            if (n < 0) {
              codec.queueInputBuffer(in, 0, 0, 0, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM);
              inputDone = true;
            } else {
              codec.queueInputBuffer(in, 0, n, ex.getSampleTime(), 0);
              ex.advance();
            }
          }
        }
        int out = codec.dequeueOutputBuffer(info, 10_000);
        if (out == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
          android.media.MediaFormat f = codec.getOutputFormat();
          int w = f.containsKey("crop-right") ? f.getInteger("crop-right") - f.getInteger("crop-left") + 1 : f.getInteger(android.media.MediaFormat.KEY_WIDTH);
          int h = f.containsKey("crop-bottom") ? f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1 : f.getInteger(android.media.MediaFormat.KEY_HEIGHT);
          String size = w + "x" + h;
          if (sizes.isEmpty() || !sizes.get(sizes.size() - 1).equals(size)) sizes.add(size);
        } else if (out >= 0) {
          codec.releaseOutputBuffer(out, false);
          if ((info.flags & android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
        }
      }
    } finally {
      codec.stop();
      codec.release();
      ex.release();
    }
    return sizes;
  }

  @Test
  public void clipsOfDifferentSizesAreJoinedPlainlyWithoutReencoding() throws Exception {
    // 320x180, 640x360 and portrait 180x320: the same codec and sound format, different sizes.
    List<Uri> inputs = List.of(MergeFixtures.file("c0.mp4"), MergeFixtures.file("wide.mp4"), MergeFixtures.file("portrait.mp4"));
    MergeEngine engine = new MergeEngine(context);
    MergeEngine.Result result = run(engine, request(inputs, MergePlanner.Mode.JOIN, "plain-join"));
    assertEquals(MergePlanner.Method.JOIN, result.method);
    // Sound is copied as it is: the output's audio samples are exactly the inputs', in order.
    assertEquals(MergeFixtures.sampleHash(inputs, "audio"), MergeFixtures.sampleHash(List.of(result.output), "audio"));
    assertEquals(List.of(0, 2, 4), coloursAt(result.output, midpoints(3, 2_000_000)));
    List<String> frames = sizesAt(result.output, midpoints(3, 2_000_000));
    List<String> decoder = decoderSizes(result.output);
    Log.i("Adownloader", "MERGE_FACTS plain-join retrieverFrames=" + frames + " decoderOutputSizes=" + decoder);
    assertEquals("a decoder switches to each clip's own size", List.of("320x180", "640x360", "180x320"), decoder);
    // Each clip is also described by its own sample entry (as 'avc1' / 'hvc1' require), so players
    // that do not read in-band parameter sets switch too.
    assertEquals(3, engine.report.getInt("sampleEntries"));
    try (android.os.ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(result.output, "r")) {
      java.nio.channels.FileChannel ch = new java.io.FileInputStream(fd.getFileDescriptor()).getChannel();
      assertEquals(3, com.adownloader.app.merge.Mp4SampleEntries.videoSampleEntryCount(ch));
      int[] chunks = com.adownloader.app.merge.Mp4SampleEntries.videoChunkEntries(ch);
      List<Integer> order = new java.util.ArrayList<>();
      for (int e : chunks) if (order.isEmpty() || order.get(order.size() - 1) != e) order.add(e);
      // The first clip's entry is last (Android's reader configures the decoder from the last).
      assertEquals("each clip uses its own entry, in clip order", List.of(3, 1, 2), order);
    }
    long[] facts = MergeFixtures.facts(result.output);
    assertEquals(6_000_000, facts[0], 300_000);
    long skew = MergeFixtures.maxClipStartSkew(result.output, List.of(0L, 2_000_000L, 4_000_000L), List.of(2_000_000L, 2_000_000L, 2_000_000L));
    assertTrue("skew " + skew, skew <= 100_000);
  }

  @Test
  public void whenTheReencodeFailsTheMergeStopsAndKeepsTheOriginals() throws Exception {
    List<Uri> inputs = List.of(MergeFixtures.file("c0.mp4"), MergeFixtures.file("wide.mp4"));
    MergeEngine.Request r = request(inputs, MergePlanner.Mode.AUTO, "fallback-join");
    r.beforeTranscode = () -> {
      throw new MergeException(MergeException.Stage.MERGE, "TRANSCODE_ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED");
    };
    MergeEngine engine = new MergeEngine(context);
    try {
      engine.run(r, (s, p, x) -> {}, new TransferControl());
      fail("no plain join behind a failed re-encode");
    } catch (MergeException e) {
      assertEquals("TRANSCODE_ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED", e.code);
    }
    assertFalse(engine.report.has("fallback"));
    assertEquals(0, MergeFixtures.rowsIn(FOLDER));

    // A plain join (chosen explicitly) is repaired into one ordinary file: one sample entry.
    MergeEngine joinEngine = new MergeEngine(context);
    MergeEngine.Result joined = run(joinEngine, request(inputs, MergePlanner.Mode.JOIN, "to-repair"));
    assertEquals(MergePlanner.Method.JOIN, joined.method);
    MergeEngine repairEngine = new MergeEngine(context);
    MergeEngine.Result repaired = run(repairEngine, request(List.of(joined.output), MergePlanner.Mode.REPAIR, "repaired"));
    assertEquals(MergePlanner.Method.TRANSCODE, repaired.method);
    try (android.os.ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(repaired.output, "r")) {
      java.nio.channels.FileChannel ch = new java.io.FileInputStream(fd.getFileDescriptor()).getChannel();
      assertEquals(1, com.adownloader.app.merge.Mp4SampleEntries.videoSampleEntryCount(ch));
    }
    assertEquals(List.of(0, 2), coloursAt(repaired.output, midpoints(2, 2_000_000)));
    assertTrue("the file being repaired stays", MergeFixtures.exists(joined.output));
    MergeFixtures.deleteFolder(FOLDER);

    // Not for a full disk: that stops as before.
    MergeFixtures.deleteFolder(FOLDER);
    MergeEngine.Request full = request(inputs, MergePlanner.Mode.AUTO, "fallback-full");
    full.beforeTranscode = () -> {
      throw new MergeException(MergeException.Stage.MERGE, "STORAGE_FULL");
    };
    try {
      new MergeEngine(context).run(full, (s, p, x) -> {}, new TransferControl());
      fail();
    } catch (MergeException e) {
      assertEquals("STORAGE_FULL", e.code);
    }
    assertEquals(0, MergeFixtures.rowsIn(FOLDER));
  }

  @Test
  public void notEnoughSpaceIsRefusedBeforeWritingAndOriginalsStayIntact() throws Exception {
    List<Uri> inputs = MergeFixtures.colours(10);
    String before = MergeFixtures.sha256(inputs.get(0));
    MergeEngine.Request r = request(inputs, MergePlanner.Mode.AUTO, "no-space");
    r.freeSpace = () -> 1024 * 1024;
    MergeEngine engine = new MergeEngine(context);
    try {
      engine.run(r, (s, p, x) -> {}, new TransferControl());
      fail();
    } catch (MergeException e) {
      assertEquals(MergeException.Stage.STORAGE_CHECK, e.stage);
      assertEquals("STORAGE_INSUFFICIENT", e.code);
    }
    assertTrue(engine.report.getJSONObject("storage").getLong("requiredBytes") > 1024 * 1024);
    assertEquals(0, MergeFixtures.rowsIn(FOLDER));
    assertEquals(before, MergeFixtures.sha256(inputs.get(0)));
  }

  @Test
  public void spaceRunningOutDuringTheMergeStopsSafely() throws Exception {
    List<Uri> inputs = MergeFixtures.colours(20);
    MergeEngine.Request r = request(inputs, MergePlanner.Mode.AUTO, "space-runs-out");
    AtomicInteger reads = new AtomicInteger();
    r.freeSpace = () -> reads.getAndIncrement() == 0 ? Long.MAX_VALUE / 4 : 1024 * 1024;
    try {
      new MergeEngine(context).run(r, (s, p, x) -> {}, new TransferControl());
      fail();
    } catch (MergeException e) {
      assertEquals(MergeException.Stage.MERGE, e.stage);
      assertEquals("STORAGE_LOW_DURING_MERGE", e.code);
    }
    assertEquals("the incomplete output is removed", 0, MergeFixtures.rowsIn(FOLDER));
  }

  @Test
  public void cancelLeavesNothingAndTheMergeCanBeRunAgain() throws Exception {
    List<Uri> inputs = MergeFixtures.colours(200);
    TransferControl control = new TransferControl();
    try {
      new MergeEngine(context)
          .run(
              request(inputs, MergePlanner.Mode.AUTO, "cancel"),
              (stage, phase, percent) -> {
                if (percent >= 30) control.userStop(TransferControl.Stop.CANCEL);
              },
              control);
      fail("cancel must stop the merge");
    } catch (TransferControl.Stopped stopped) {
      assertEquals(TransferControl.Stop.CANCEL, stopped.reason);
    }
    assertEquals(0, MergeFixtures.rowsIn(FOLDER));
    MergeEngine again = new MergeEngine(context);
    MergeEngine.Result result = run(again, request(inputs, MergePlanner.Mode.AUTO, "cancel-again"));
    assertEquals(200, again.report.getJSONObject("verification").getInt("clipsFound"));
    assertTrue(MergeFixtures.exists(result.output));
  }

  @Test
  public void originalsAreDeletedOnlyWhenAskedAndOnlyAfterVerification() throws Exception {
    Uri a = MergeFixtures.mediaStoreCopy("c0.mp4", FOLDER + "src/", "src-a.mp4");
    Uri hevc = MergeFixtures.mediaStoreCopy("hevc.mp4", FOLDER + "src/", "src-hevc.mp4");
    MergeEngine.Request refused = request(List.of(a, hevc), MergePlanner.Mode.LOSSLESS, "refused");
    refused.deleteSources = true;
    try {
      new MergeEngine(context).run(refused, (s, p, x) -> {}, new TransferControl());
      fail();
    } catch (MergeException expected) {
      assertEquals("LOSSLESS_NOT_POSSIBLE", expected.code);
    }
    assertTrue("a failed merge never deletes originals", MergeFixtures.exists(a) && MergeFixtures.exists(hevc));
    Uri b = MergeFixtures.mediaStoreCopy("c1.mp4", FOLDER + "src/", "src-b.mp4");
    MergeEngine.Request keep = request(List.of(a, b), MergePlanner.Mode.AUTO, "keep");
    MergeEngine.Result kept = run(new MergeEngine(context), keep);
    assertEquals(0, kept.deletedSources);
    assertTrue("originals kept by default", MergeFixtures.exists(a) && MergeFixtures.exists(b));
    MergeEngine.Request delete = request(List.of(a, b), MergePlanner.Mode.AUTO, "delete");
    delete.deleteSources = true;
    MergeEngine.Result deleted = run(new MergeEngine(context), delete);
    assertEquals(2, deleted.deletedSources);
    assertFalse(MergeFixtures.exists(a));
    assertFalse(MergeFixtures.exists(b));
    assertTrue(MergeFixtures.exists(deleted.output));
    assertEquals(List.of(0, 1), coloursAt(deleted.output, midpoints(2, 2_000_000)));
  }

  /**
   * The result is named after the first clip in the same folder, so the media index first calls it
   * "… (1)". It is checked again (size on disk, index size, readable) before the originals go, and
   * then takes the plain name; file apps must see its real size.
   */
  @Test
  public void aResultNamedAfterItsFirstClipTakesThePlainNameOnceTheOriginalsAreGone() throws Exception {
    Uri a = MergeFixtures.mediaStoreCopy("c0.mp4", FOLDER, "same-name.mp4");
    Uri b = MergeFixtures.mediaStoreCopy("c1.mp4", FOLDER, "same-name-2.mp4");
    MergeEngine.Request r = request(List.of(a, b), MergePlanner.Mode.AUTO, "same-name.mp4");
    r.deleteSources = true;
    MergeEngine engine = new MergeEngine(context);
    MergeEngine.Result result = run(engine, r);
    assertEquals("OK", engine.report.getString("outputConfirmed"));
    assertEquals(2, result.deletedSources);
    assertFalse(MergeFixtures.exists(a) || MergeFixtures.exists(b));
    assertEquals("same-name.mp4", result.name);
    long indexed;
    long onDisk;
    try (android.database.Cursor c =
        context
            .getContentResolver()
            .query(result.output, new String[] {android.provider.MediaStore.MediaColumns.SIZE, android.provider.MediaStore.MediaColumns.DATA}, null, null, null)) {
      assertTrue(c != null && c.moveToFirst());
      indexed = c.getLong(0);
      onDisk = new File(c.getString(1)).length();
      assertTrue(c.getString(1), c.getString(1).endsWith("/same-name.mp4"));
    }
    assertTrue("indexed size " + indexed, indexed > 0);
    assertEquals(onDisk, indexed);
    assertEquals(List.of(0, 1), coloursAt(result.output, midpoints(2, 2_000_000)));
  }

  /** A pending output left by an earlier merge is removed later; a published file is never touched. */
  @Test
  public void leftoverPendingOutputsAreSweptButPublishedFilesStay() throws Exception {
    android.content.ContentValues values = new android.content.ContentValues();
    values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "leftover.mp4");
    values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
    values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, FOLDER);
    values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
    Uri leftover =
        context
            .getContentResolver()
            .insert(android.provider.MediaStore.Video.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
    assertNotNull(leftover);
    Uri kept = MergeFixtures.mediaStoreCopy("c0.mp4", FOLDER, "published.mp4");
    MergeEngine.remember(context, leftover);
    MergeEngine.remember(context, kept);
    assertEquals(0, MergeEngine.sweepLeftovers(context, MergeEngine.LEFTOVER_AGE_MS));
    assertTrue(MergeEngine.rowExists(context, leftover));
    assertTrue(MergeEngine.sweepLeftovers(context, 0) >= 1);
    assertFalse(MergeEngine.rowExists(context, leftover));
    assertTrue(MergeFixtures.exists(kept));
  }

  @Test
  public void aPlainJoinNeverDeletesTheOriginals() throws Exception {
    Uri a = MergeFixtures.mediaStoreCopy("c0.mp4", FOLDER + "src/", "join-a.mp4");
    Uri b = MergeFixtures.mediaStoreCopy("wide.mp4", FOLDER + "src/", "join-b.mp4");
    MergeEngine.Request join = request(List.of(a, b), MergePlanner.Mode.JOIN, "join-delete");
    join.deleteSources = true;
    MergeEngine engine = new MergeEngine(context);
    MergeEngine.Result result = run(engine, join);
    assertEquals(MergePlanner.Method.JOIN, result.method);
    assertEquals(0, result.deletedSources);
    assertEquals("JOIN_MAY_NOT_PLAY_EVERYWHERE", engine.report.getString("sourcesKept"));
    assertTrue(MergeFixtures.exists(a) && MergeFixtures.exists(b));
  }

  /** A real, decodable result larger than 4 GiB (64-bit offsets), read back past the 4 GiB mark. */
  @Test
  public void resultLargerThanFourGibIsValid() throws Exception {
    Uri noise = MergeFixtures.file("noise.mp4");
    long size = new File(noise.getPath()).length();
    assertTrue("noise fixture present: " + size, size > 20L * 1024 * 1024);
    long target = (long) (4.4 * 1024 * 1024 * 1024);
    int copies = (int) Math.min(250, (target + size - 1) / size);
    long free = new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes();
    Log.i("Adownloader", "MERGE_FACTS large fixtureBytes=" + size + " copies=" + copies + " freeBytes=" + free);
    assertTrue("emulator needs free space for a 4 GiB result: " + free, free > (long) copies * size + 512L * 1024 * 1024);
    List<Uri> inputs = new ArrayList<>(Collections.nCopies(copies, noise));
    MergeEngine engine = new MergeEngine(context);
    MergeEngine.Result result = run(engine, request(inputs, MergePlanner.Mode.LOSSLESS, "over-4gib"));
    try {
      assertEquals(MergePlanner.Method.STREAM_COPY, result.method);
      assertTrue("result is larger than 4 GiB: " + result.bytes, result.bytes > 4L * 1024 * 1024 * 1024);
      assertEquals(copies, engine.report.getJSONObject("verification").getInt("clipsFound"));
      // Read the very last video sample: its data lies beyond the 32-bit offset range.
      android.media.MediaExtractor e = new android.media.MediaExtractor();
      try {
        e.setDataSource(context, result.output, null);
        e.selectTrack(0);
        e.seekTo(result.durationMs * 1000, android.media.MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        assertTrue(e.getSampleTime() > (result.durationMs - 2000) * 1000);
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(4 * 1024 * 1024);
        assertTrue(e.readSampleData(buffer, 0) > 0);
      } finally {
        e.release();
      }
    } finally {
      context.getContentResolver().delete(result.output, null, null);
    }
  }

  /** Through the task system: the merge service keeps working with the screen off. */
  @Test
  public void mergeServiceFinishesWithTheScreenOffAndWritesADiagnostic() throws Exception {
    UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
    device.wakeUp();
    // Started from the visible app, as a user would; the screen is then turned off.
    InstrumentationRegistry.getInstrumentation()
        .startActivitySync(
            new android.content.Intent(context, MainActivity.class)
                .setData(Uri.parse("http://127.0.0.1:9/"))
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
    TaskManager tasks = TaskManager.get(context);
    assertTrue(tasks.waitReady(30_000));
    List<TaskManager.MergeSource> sources = new ArrayList<>();
    for (int i = 0; i < 100; i++) sources.add(new TaskManager.MergeSource(MergeFixtures.file("c" + (i % 10) + ".mp4"), "c" + i, 2000));
    JSONObject settings = new JSONObject().put("mode", "AUTO").put("name", "service-screen-off").put("relativePath", FOLDER);
    long[] id = {-1};
    java.util.concurrent.CountDownLatch created = new java.util.concurrent.CountDownLatch(1);
    InstrumentationRegistry.getInstrumentation()
        .runOnMainSync(() -> tasks.createMerge("service-screen-off", sources, settings, value -> {
          id[0] = value;
          created.countDown();
        }));
    assertTrue(created.await(30, java.util.concurrent.TimeUnit.SECONDS));
    assertTrue(id[0] > 0);
    device.sleep();
    try {
      long end = SystemClock.elapsedRealtime() + 240_000;
      TaskStore.Task task = tasks.store.task(id[0]);
      while (SystemClock.elapsedRealtime() < end && !(TaskManager.COMPLETED.equals(task.state) || TaskManager.FAILED.equals(task.state))) {
        Thread.sleep(250);
        task = tasks.store.task(id[0]);
      }
      Log.i("Adownloader", "MERGE_FACTS service state=" + task.state + " error=" + task.error + " screenOn=" + context.getSystemService(PowerManager.class).isInteractive());
      assertEquals(TaskManager.COMPLETED, task.state);
      assertEquals("STREAM_COPY", task.settings.getString("method"));
      Uri output = Uri.parse(task.settings.getString("output"));
      assertTrue(MergeFixtures.exists(output));
      File report = TaskDiagnostics.export(context, id[0]);
      String text = new String(java.nio.file.Files.readAllBytes(report.toPath()), java.nio.charset.StandardCharsets.UTF_8);
      assertTrue(text.contains("\"stageMs\""));
      assertTrue(text.contains("\"codecCompatibility\""));
      assertTrue(text.contains("\"integrity\""));
      assertFalse("no file paths in diagnostics", text.contains("merge-fixtures") || text.contains("file:"));
      tasks.delete(id[0]);
    } finally {
      device.wakeUp();
    }
  }
}
