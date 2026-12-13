package com.adownloader.app.merge;

import static org.junit.Assert.*;

import java.util.*;
import org.junit.Test;

public class MergePlannerTest {
  private static ClipInfo clip(String video, int w, int h, boolean audio) {
    ClipInfo c = new ClipInfo();
    c.hasVideo = true;
    c.videoMime = video;
    c.width = w;
    c.height = h;
    c.frameRate = 30;
    c.videoConfig = video + w + "x" + h;
    c.durationUs = 10_000_000;
    c.videoDurationUs = 10_000_000;
    c.firstVideoUs = 0;
    c.fileBytes = 1_000_000;
    if (audio) {
      c.hasAudio = true;
      c.audioMime = "audio/mp4a-latm";
      c.sampleRate = 48000;
      c.channels = 2;
      c.audioConfig = "aac48k2";
      c.audioDurationUs = 10_000_000;
      c.firstAudioUs = 0;
    }
    return c;
  }

  private static List<ClipInfo> same(int n) {
    List<ClipInfo> out = new ArrayList<>();
    for (int i = 0; i < n; i++) out.add(clip("video/avc", 1280, 720, true));
    return out;
  }

  @Test
  public void identicalClipsAreStreamCopiedInEveryMode() {
    for (MergePlanner.Mode mode : MergePlanner.Mode.values()) {
      if (mode == MergePlanner.Mode.REPAIR) continue; // always re-encodes (one file, on purpose)
      MergePlanner.Plan plan = MergePlanner.plan(same(200), mode);
      assertFalse(plan.refused);
      assertEquals(MergePlanner.Method.STREAM_COPY, plan.method);
      assertTrue(plan.incompatibilities.isEmpty());
      assertEquals(200 * 10_000_000L, plan.totalDurationUs);
      assertEquals(200 * 1_000_000L, plan.estimatedBytes);
    }
  }

  @Test
  public void differentCodecNeedsReencodeAndLosslessRefuses() {
    List<ClipInfo> clips = same(2);
    clips.add(clip("video/hevc", 1280, 720, true));
    MergePlanner.Plan auto = MergePlanner.plan(clips, MergePlanner.Mode.AUTO);
    assertEquals(MergePlanner.Method.TRANSCODE, auto.method);
    assertTrue(auto.incompatibilities.contains("VIDEO_CODEC_DIFFERS"));
    MergePlanner.Plan lossless = MergePlanner.plan(clips, MergePlanner.Mode.LOSSLESS);
    assertTrue(lossless.refused);
    assertEquals("LOSSLESS_NOT_POSSIBLE", lossless.refusal);
  }

  @Test
  public void repairReencodesOneVideoAndAutoNeverFallsBackToAPlainJoin() {
    MergePlanner.Plan repair = MergePlanner.plan(same(1), MergePlanner.Mode.REPAIR);
    assertFalse(repair.refused);
    assertEquals(MergePlanner.Method.TRANSCODE, repair.method);
    List<ClipInfo> clips = same(1);
    clips.add(clip("video/avc", 640, 360, true));
    MergePlanner.Plan auto = MergePlanner.plan(clips, MergePlanner.Mode.AUTO);
    assertFalse(auto.joinFallback);
  }

  @Test
  public void compatibleModeReencodesNonUniversalCodecsOnly() {
    List<ClipInfo> hevc = List.of(clip("video/hevc", 1920, 1080, true), clip("video/hevc", 1920, 1080, true));
    assertEquals(MergePlanner.Method.TRANSCODE, MergePlanner.plan(hevc, MergePlanner.Mode.COMPATIBLE).method);
    assertEquals(MergePlanner.Method.STREAM_COPY, MergePlanner.plan(hevc, MergePlanner.Mode.AUTO).method);
    assertEquals(MergePlanner.Method.STREAM_COPY, MergePlanner.plan(same(3), MergePlanner.Mode.COMPATIBLE).method);
  }

  @Test
  public void resolutionRotationAndAudioPresenceDifferences() {
    List<ClipInfo> clips = new ArrayList<>(same(1));
    clips.add(clip("video/avc", 640, 360, true));
    assertTrue(MergePlanner.incompatibilities(clips).contains("RESOLUTION_DIFFERS"));
    List<ClipInfo> silent = new ArrayList<>(same(1));
    silent.add(clip("video/avc", 1280, 720, false));
    MergePlanner.Plan plan = MergePlanner.plan(silent, MergePlanner.Mode.AUTO);
    assertTrue(plan.incompatibilities.contains("AUDIO_PRESENCE_DIFFERS"));
    assertEquals(MergePlanner.Method.TRANSCODE, plan.method);
    assertTrue("silence is generated for the clip without audio", plan.audio);
    assertEquals(2, plan.channels);
    List<ClipInfo> rotated = new ArrayList<>(same(1));
    ClipInfo r = clip("video/avc", 1280, 720, true);
    r.rotation = 90;
    rotated.add(r);
    assertTrue(MergePlanner.incompatibilities(rotated).contains("ROTATION_DIFFERS"));
  }

  @Test
  public void targetFollowsTheLongestFootageAndNeverUpscalesBeyondInputs() {
    ClipInfo portrait = clip("video/avc", 1080, 1920, true);
    portrait.durationUs = 60_000_000;
    ClipInfo landscape = clip("video/hevc", 1280, 720, true);
    landscape.durationUs = 10_000_000;
    MergePlanner.Plan plan = MergePlanner.plan(List.of(landscape, portrait), MergePlanner.Mode.AUTO);
    assertEquals(MergePlanner.Method.TRANSCODE, plan.method);
    assertEquals(1080, plan.width);
    assertEquals(1920, plan.height);
    // Mostly 720p footage with one short 1080p clip: the output stays 720p.
    List<ClipInfo> mostly720 = new ArrayList<>();
    for (int i = 0; i < 9; i++) mostly720.add(clip("video/avc", 1280, 720, true));
    mostly720.add(clip("video/avc", 1920, 1080, true));
    MergePlanner.Plan p = MergePlanner.plan(mostly720, MergePlanner.Mode.AUTO);
    assertEquals(1280, p.width);
    assertEquals(720, p.height);
    // A rotated (display-portrait) stored-landscape clip counts by its displayed size.
    ClipInfo rotated = clip("video/avc", 1920, 1080, true);
    rotated.rotation = 90;
    assertTrue(rotated.portrait());
    assertEquals(1080, rotated.displayWidth());
  }

  @Test
  public void frameRateIsCappedAndAudioFormatFollowsTheLongestAudio() {
    ClipInfo fast = clip("video/avc", 1280, 720, true);
    fast.frameRate = 120;
    ClipInfo slow = clip("video/hevc", 1280, 720, true);
    slow.sampleRate = 44100;
    slow.channels = 1;
    slow.durationUs = 50_000_000;
    MergePlanner.Plan plan = MergePlanner.plan(List.of(fast, slow), MergePlanner.Mode.AUTO);
    assertEquals(60f, plan.frameRate, 0.01);
    assertEquals(44100, plan.sampleRate);
    assertEquals(2, plan.channels);
    assertTrue(plan.notes.contains("FRAME_RATE_DIFFERS"));
  }

  @Test
  public void protectedOrSingleOrVideolessInputsAreRefused() {
    List<ClipInfo> drm = same(2);
    drm.get(1).encrypted = true;
    assertEquals("DRM_PROTECTED_INPUT", MergePlanner.plan(drm, MergePlanner.Mode.AUTO).refusal);
    assertEquals("NEED_TWO_OR_MORE", MergePlanner.plan(same(1), MergePlanner.Mode.AUTO).refusal);
    List<ClipInfo> audioOnly = same(2);
    audioOnly.get(0).hasVideo = false;
    assertTrue(MergePlanner.plan(audioOnly, MergePlanner.Mode.AUTO).refused);
  }

  @Test
  public void syncRisksBlockLosslessCopy() {
    List<ClipInfo> clips = same(2);
    clips.get(1).audioDurationUs = 8_000_000; // audio 2 s shorter than video
    MergePlanner.Plan lossless = MergePlanner.plan(clips, MergePlanner.Mode.LOSSLESS);
    assertTrue(lossless.refused);
    assertTrue(lossless.incompatibilities.contains("AUDIO_VIDEO_LENGTH_DIFFERS"));
    assertEquals(MergePlanner.Method.TRANSCODE, MergePlanner.plan(clips, MergePlanner.Mode.AUTO).method);
    List<ClipInfo> ok = same(2);
    ok.get(1).audioDurationUs = 9_950_000; // normal end rounding
    assertEquals(MergePlanner.Method.STREAM_COPY, MergePlanner.plan(ok, MergePlanner.Mode.LOSSLESS).method);
  }

  @Test
  public void codecsOutsideMp4AreNotCopied() {
    List<ClipInfo> vp8 = List.of(clip("video/x-vnd.on2.vp8", 640, 360, false), clip("video/x-vnd.on2.vp8", 640, 360, false));
    MergePlanner.Plan plan = MergePlanner.plan(vp8, MergePlanner.Mode.AUTO);
    assertEquals(MergePlanner.Method.TRANSCODE, plan.method);
    assertTrue(plan.incompatibilities.contains("VIDEO_CODEC_NOT_MP4_COPYABLE"));
    assertFalse(plan.audio);
  }

  @Test
  public void fileNamesAreSafe() {
    assertEquals("a_b_c.mp4", MergeEngine.fileName("a/b:c"));
    assertEquals("clip.mp4", MergeEngine.fileName("clip.MP4"));
    assertTrue(MergeEngine.fileName("  ").startsWith("병합 영상 "));
  }

  @Test
  public void differentSizesAndSettingsCanBeJoinedPlainly() {
    List<ClipInfo> clips = new ArrayList<>(same(1));
    ClipInfo portrait = clip("video/avc", 720, 1280, true);
    portrait.videoConfig = "other-sps";
    clips.add(portrait);
    clips.add(clip("video/avc", 1920, 1080, true));
    MergePlanner.Plan join = MergePlanner.plan(clips, MergePlanner.Mode.JOIN);
    assertFalse(join.refused);
    assertEquals(MergePlanner.Method.JOIN, join.method);
    assertTrue(join.joinBlockers.isEmpty());
    // Automatic still re-encodes, and no longer falls back to the plain join.
    MergePlanner.Plan auto = MergePlanner.plan(clips, MergePlanner.Mode.AUTO);
    assertEquals(MergePlanner.Method.TRANSCODE, auto.method);
    assertFalse(auto.joinFallback);
    // Identical clips: a plain join is just a lossless join.
    assertEquals(MergePlanner.Method.STREAM_COPY, MergePlanner.plan(same(3), MergePlanner.Mode.JOIN).method);
  }

  @Test
  public void plainJoinNeedsOneVideoCodecAndOneSoundFormat() {
    List<ClipInfo> codecs = new ArrayList<>(same(1));
    codecs.add(clip("video/hevc", 1280, 720, true));
    MergePlanner.Plan a = MergePlanner.plan(codecs, MergePlanner.Mode.JOIN);
    assertTrue(a.refused);
    assertEquals("JOIN_NOT_POSSIBLE", a.refusal);
    assertTrue(a.joinBlockers.contains("VIDEO_CODEC_DIFFERS"));
    assertFalse(MergePlanner.plan(codecs, MergePlanner.Mode.AUTO).joinFallback);

    List<ClipInfo> sound = new ArrayList<>(same(1));
    ClipInfo mono = clip("video/avc", 640, 360, true);
    mono.channels = 1;
    sound.add(mono);
    assertTrue(MergePlanner.plan(sound, MergePlanner.Mode.JOIN).joinBlockers.contains("AUDIO_FORMAT_DIFFERS"));

    List<ClipInfo> silent = new ArrayList<>(same(1));
    silent.add(clip("video/avc", 640, 360, false));
    assertTrue(MergePlanner.plan(silent, MergePlanner.Mode.JOIN).joinBlockers.contains("AUDIO_PRESENCE_DIFFERS"));

    List<ClipInfo> vp9 = List.of(clip("video/x-vnd.on2.vp9", 1280, 720, true), clip("video/x-vnd.on2.vp9", 640, 360, true));
    assertTrue(MergePlanner.plan(vp9, MergePlanner.Mode.JOIN).joinBlockers.contains("JOIN_VIDEO_CODEC_UNSUPPORTED"));
  }
}
