package com.adownloader.app.merge;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.*;
import android.net.Uri;
import java.util.*;
import org.json.*;

/**
 * Checks a merged file before it is published: the tracks that must be there, the total length, that
 * every clip is present at its place in the timeline (in the user's order), audio/video alignment at
 * each clip start, and that frames actually decode at the start, middle and end.
 */
final class MergeVerifier {
  private MergeVerifier() {}

  static final class Expectation {
    long durationUs;
    boolean audio;
    /** Output start of each clip (µs) and its length. */
    final List<Long> starts = new ArrayList<>(), lengths = new ArrayList<>();

    boolean streamCopy;
  }

  static JSONObject verify(Context context, Uri output, Expectation expected) throws Exception {
    JSONObject report = new JSONObject();
    report.put("passed", false);
    MediaExtractor extractor = new MediaExtractor();
    try {
      extractor.setDataSource(context, output, null);
      int[] tracks = StreamCopyMerger.tracks(extractor);
      report.put("videoTrack", tracks[0] >= 0).put("audioTrack", tracks[1] >= 0);
      if (tracks[0] < 0) throw fail(report, "VERIFY_NO_VIDEO_TRACK");
      if (expected.audio && tracks[1] < 0) throw fail(report, "VERIFY_AUDIO_TRACK_MISSING");
      long duration = 0;
      for (int t : tracks)
        if (t >= 0) duration = Math.max(duration, MediaAnalyzer.duration(extractor.getTrackFormat(t)));
      report.put("durationMs", duration / 1000).put("expectedDurationMs", expected.durationUs / 1000);
      int clips = expected.starts.size();
      long tolerance =
          expected.streamCopy
              ? 500_000L + 40_000L * clips
              : Math.max(1_000_000L, expected.durationUs * 3 / 100) + 40_000L * clips;
      if (duration <= 0 || Math.abs(duration - expected.durationUs) > tolerance)
        throw fail(report, "VERIFY_DURATION_MISMATCH");

      // One pass over sample times (no sample data is read): which clips have video and audio,
      // and where each clip's video and audio begin.
      long[] firstVideo = new long[clips], firstAudio = new long[clips];
      int[] videoCount = new int[clips], audioCount = new int[clips];
      Arrays.fill(firstVideo, -1);
      Arrays.fill(firstAudio, -1);
      extractor.selectTrack(tracks[0]);
      if (tracks[1] >= 0) extractor.selectTrack(tracks[1]);
      while (true) {
        int track = extractor.getSampleTrackIndex();
        if (track < 0) break;
        long time = extractor.getSampleTime();
        int clip = clipAt(expected, time);
        if (clip >= 0) {
          if (track == tracks[0]) {
            videoCount[clip]++;
            if (firstVideo[clip] < 0 || time < firstVideo[clip]) firstVideo[clip] = time;
          } else {
            audioCount[clip]++;
            if (firstAudio[clip] < 0 || time < firstAudio[clip]) firstAudio[clip] = time;
          }
        }
        if (!extractor.advance()) break;
      }
      int present = 0;
      long maxSkew = 0;
      JSONArray missing = new JSONArray();
      for (int i = 0; i < clips; i++) {
        if (videoCount[i] > 0) present++;
        else missing.put(i + 1);
        if (expected.audio && audioCount[i] == 0) missing.put("audio:" + (i + 1));
        if (firstVideo[i] >= 0 && firstAudio[i] >= 0)
          maxSkew = Math.max(maxSkew, Math.abs(firstVideo[i] - firstAudio[i]));
      }
      report
          .put("clipsExpected", clips)
          .put("clipsFound", present)
          .put("missing", missing)
          .put("maxClipStartAvSkewMs", maxSkew / 1000);
      if (present != clips || missing.length() > 0) throw fail(report, "VERIFY_CLIP_MISSING");
      // AAC priming and frame boundaries allow a little; more means audio drifted from video.
      long skewLimit = expected.streamCopy ? MergePlanner.SYNC_TOLERANCE_US : 250_000L;
      if (expected.audio && maxSkew > skewLimit) throw fail(report, "VERIFY_AV_SYNC");
    } finally {
      extractor.release();
    }
    int decoded = 0;
    List<Long> probes = new ArrayList<>();
    probes.add(Math.min(expected.durationUs / 2, 100_000L));
    probes.add(expected.durationUs / 2);
    probes.add(Math.max(0, expected.durationUs - 500_000L));
    try (MediaMetadataRetriever retriever = new MediaMetadataRetriever()) {
      retriever.setDataSource(context, output);
      for (long at : probes) {
        Bitmap frame = retriever.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
        if (frame != null) {
          decoded++;
          frame.recycle();
        }
      }
    }
    report.put("decodedFrames", decoded).put("decodeProbes", probes.size());
    if (decoded < probes.size()) throw fail(report, "VERIFY_DECODE_FAILED");
    report.put("passed", true);
    return report;
  }

  /**
   * The clip a sample belongs to. Stream copy places every clip exactly; a compatibility merge may
   * shift boundaries by a frame or an audio packet, so only the inner part of each clip counts.
   */
  static int clipAt(Expectation e, long time) {
    for (int i = 0; i < e.starts.size(); i++) {
      long start = e.starts.get(i), length = e.lengths.get(i);
      long margin = e.streamCopy ? 0 : Math.min(length / 4, 200_000L);
      if (time >= start + margin && time < start + length - margin) return i;
    }
    return -1;
  }

  private static MergeException fail(JSONObject report, String code) {
    try {
      report.put("failure", code);
    } catch (JSONException impossible) {
    }
    return new MergeException(MergeException.Stage.VERIFY, code);
  }
}
