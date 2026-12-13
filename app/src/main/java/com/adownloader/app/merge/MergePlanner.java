package com.adownloader.app.merge;

import java.util.*;
import org.json.*;

/**
 * Decides, before any work starts, whether the inputs can be joined by stream copy (no re-encoding)
 * and, when they cannot, what one common output format a compatibility merge should produce.
 * Pure Java: the rules are unit tested.
 */
public final class MergePlanner {
  private MergePlanner() {}

  public enum Mode {
    AUTO("자동"),
    LOSSLESS("무손실"),
    COMPATIBLE("호환성 우선"),
    /** Clips put one after another without re-encoding, even when their size or quality differ. */
    JOIN("단순 이어붙이기"),
    /**
     * One finished video re-encoded into a plain MP4 (one sample entry, the usual H.264/AAC), for a
     * file some players refuse, such as an earlier plain join.
     */
    REPAIR("복구");

    public final String label;

    Mode(String label) {
      this.label = label;
    }
  }

  public enum Method {
    STREAM_COPY,
    TRANSCODE,
    /**
     * Stream copy across clips whose encoder settings or size differ: each clip's parameter sets
     * travel with its first frame, so a player switches size there. Players handle such a size
     * change differently (most switch; some keep the first size), which is why it is not lossless.
     */
    JOIN
  }

  /** Video codecs whose parameter sets can travel in-band with a frame (Annex-B NAL units). */
  static final Set<String> JOIN_VIDEO = Set.of("video/avc", "video/hevc");

  /** Codecs the MP4 writer can carry by stream copy (media3 Mp4Muxer's supported sample types). */
  static final Set<String> COPY_VIDEO =
      Set.of(
          "video/avc",
          "video/hevc",
          "video/mp4v-es",
          "video/3gpp",
          "video/av01",
          "video/x-vnd.on2.vp9",
          "video/dolby-vision");

  static final Set<String> COPY_AUDIO =
      Set.of("audio/mp4a-latm", "audio/3gpp", "audio/amr-wb", "audio/opus", "audio/vorbis");

  /** A difference within this is the normal end-of-stream rounding between audio and video. */
  static final long SYNC_TOLERANCE_US = 500_000;

  public static final class Plan {
    public Method method;
    public Mode mode;
    /** The merge must not run: {@link #incompatibilities} or a DRM input says why. */
    public boolean refused;

    public String refusal = "";
    /** Why stream copy is not possible (empty when it is). */
    public final List<String> incompatibilities = new ArrayList<>();
    /** Differences that do not prevent the chosen method (shown and kept in diagnostics). */
    public final List<String> notes = new ArrayList<>();
    // Compatibility-merge output (display orientation).
    public int width, height, sampleRate, channels;
    public float frameRate;
    public boolean audio;
    public long totalDurationUs, estimatedBytes;
    /** With TRANSCODE: the clips can also be joined plainly, used when the re-encode fails. */
    public boolean joinFallback;
    /** Why a plain join is not possible (empty when it is). */
    public final List<String> joinBlockers = new ArrayList<>();

    public JSONObject toJson() {
      JSONObject o = new JSONObject();
      try {
        o.put("mode", mode.name())
            .put("method", method == null ? "NONE" : method.name())
            .put("refused", refused)
            .put("refusal", refusal)
            .put("streamCopyCompatible", incompatibilities.isEmpty())
            .put("incompatibilities", new JSONArray(incompatibilities))
            .put("notes", new JSONArray(notes))
            .put("joinPossible", joinBlockers.isEmpty())
            .put("joinBlockers", new JSONArray(joinBlockers))
            .put("joinFallback", joinFallback)
            .put("totalDurationMs", totalDurationUs / 1000)
            .put("estimatedBytes", estimatedBytes);
        if (method == Method.TRANSCODE)
          o.put(
              "target",
              new JSONObject()
                  .put("width", width)
                  .put("height", height)
                  .put("frameRate", frameRate)
                  .put("videoCodec", "video/avc")
                  .put("audio", audio)
                  .put("audioCodec", audio ? "audio/mp4a-latm" : "")
                  .put("sampleRate", sampleRate)
                  .put("channels", channels));
      } catch (JSONException impossible) {
      }
      return o;
    }
  }

  /** Reasons stream copy would produce a broken or out-of-sync file; empty means it is safe. */
  public static List<String> incompatibilities(List<ClipInfo> clips) {
    Set<String> out = new LinkedHashSet<>();
    if (clips.isEmpty()) return new ArrayList<>(out);
    ClipInfo first = clips.get(0);
    for (ClipInfo c : clips) {
      if (!c.hasVideo) out.add("NO_VIDEO_TRACK");
      if (c.hasVideo && !COPY_VIDEO.contains(c.videoMime)) out.add("VIDEO_CODEC_NOT_MP4_COPYABLE");
      if (c.hasAudio && !COPY_AUDIO.contains(c.audioMime)) out.add("AUDIO_CODEC_NOT_MP4_COPYABLE");
      if (!c.videoMime.equals(first.videoMime)) out.add("VIDEO_CODEC_DIFFERS");
      else if (!c.videoConfig.equals(first.videoConfig)) out.add("VIDEO_CONFIG_DIFFERS");
      if (c.width != first.width || c.height != first.height) out.add("RESOLUTION_DIFFERS");
      if (c.rotation != first.rotation) out.add("ROTATION_DIFFERS");
      if (c.hasAudio != first.hasAudio) out.add("AUDIO_PRESENCE_DIFFERS");
      else if (c.hasAudio) {
        if (!c.audioMime.equals(first.audioMime)) out.add("AUDIO_CODEC_DIFFERS");
        else if (c.sampleRate != first.sampleRate || c.channels != first.channels)
          out.add("AUDIO_FORMAT_DIFFERS");
        else if (!c.audioConfig.equals(first.audioConfig)) out.add("AUDIO_CONFIG_DIFFERS");
      }
      if (c.hasVideo && c.hasAudio && c.videoDurationUs > 0 && c.audioDurationUs > 0
          && Math.abs(c.videoDurationUs - c.audioDurationUs) > SYNC_TOLERANCE_US)
        out.add("AUDIO_VIDEO_LENGTH_DIFFERS");
      if (c.firstVideoUs != Long.MIN_VALUE && c.firstAudioUs != Long.MIN_VALUE
          && Math.abs(c.firstVideoUs - c.firstAudioUs) > SYNC_TOLERANCE_US)
        out.add("AUDIO_VIDEO_START_DIFFERS");
      if (c.timestampIssues.contains("LARGE_GAP")) out.add("TIMESTAMP_GAP");
    }
    return new ArrayList<>(out);
  }

  /**
   * Why the clips cannot simply be put one after another without re-encoding; empty when they can.
   * The video codec must be the same (H.264 or HEVC, whose parameter sets can change in-band) and
   * the sound must be the same format, since an MP4 audio track cannot change its format midway.
   */
  public static List<String> joinBlockers(List<ClipInfo> clips) {
    Set<String> out = new LinkedHashSet<>();
    if (clips.isEmpty()) return new ArrayList<>(out);
    ClipInfo first = clips.get(0);
    for (ClipInfo c : clips) {
      if (!c.hasVideo) out.add("NO_VIDEO_TRACK");
      else if (!JOIN_VIDEO.contains(c.videoMime)) out.add("JOIN_VIDEO_CODEC_UNSUPPORTED");
      else if (!c.videoMime.equals(first.videoMime)) out.add("VIDEO_CODEC_DIFFERS");
      if (c.rotation != first.rotation) out.add("ROTATION_DIFFERS");
      if (c.hasAudio != first.hasAudio) out.add("AUDIO_PRESENCE_DIFFERS");
      else if (c.hasAudio) {
        if (!c.audioMime.equals(first.audioMime)) out.add("AUDIO_CODEC_DIFFERS");
        else if (!COPY_AUDIO.contains(c.audioMime)) out.add("AUDIO_CODEC_NOT_MP4_COPYABLE");
        else if (c.sampleRate != first.sampleRate || c.channels != first.channels)
          out.add("AUDIO_FORMAT_DIFFERS");
        else if (!c.audioConfig.equals(first.audioConfig)) out.add("AUDIO_CONFIG_DIFFERS");
      }
    }
    return new ArrayList<>(out);
  }

  public static Plan plan(List<ClipInfo> clips, Mode mode) {
    Plan plan = new Plan();
    plan.mode = mode;
    for (ClipInfo c : clips) plan.totalDurationUs += Math.max(0, c.durationUs);
    for (ClipInfo c : clips)
      if (c.encrypted) {
        plan.refused = true;
        plan.refusal = "DRM_PROTECTED_INPUT";
        return plan;
      }
    if (clips.size() < (mode == Mode.REPAIR ? 1 : 2)) {
      plan.refused = true;
      plan.refusal = "NEED_TWO_OR_MORE";
      return plan;
    }
    for (ClipInfo c : clips)
      if (!c.hasVideo) {
        plan.refused = true;
        plan.refusal = "NO_VIDEO_TRACK";
        plan.incompatibilities.add("NO_VIDEO_TRACK");
        return plan;
      }
    plan.incompatibilities.addAll(incompatibilities(clips));
    plan.joinBlockers.addAll(joinBlockers(clips));
    boolean copyable = plan.incompatibilities.isEmpty();
    boolean joinable = plan.joinBlockers.isEmpty();
    boolean universal = true;
    for (ClipInfo c : clips)
      if (!"video/avc".equals(c.videoMime) || (c.hasAudio && !"audio/mp4a-latm".equals(c.audioMime)))
        universal = false;
    switch (mode) {
      case LOSSLESS:
        if (!copyable) {
          plan.refused = true;
          plan.refusal = "LOSSLESS_NOT_POSSIBLE";
          return plan;
        }
        plan.method = Method.STREAM_COPY;
        break;
      case COMPATIBLE:
        plan.method = copyable && universal ? Method.STREAM_COPY : Method.TRANSCODE;
        if (copyable && !universal) plan.notes.add("REENCODE_FOR_PLAYER_COMPATIBILITY");
        break;
      case JOIN:
        if (copyable) plan.method = Method.STREAM_COPY;
        else if (joinable) plan.method = Method.JOIN;
        else {
          plan.refused = true;
          plan.refusal = "JOIN_NOT_POSSIBLE";
          return plan;
        }
        break;
      case REPAIR:
        plan.method = Method.TRANSCODE;
        break;
      default:
        plan.method = copyable ? Method.STREAM_COPY : Method.TRANSCODE;
        // No plain join behind a failed re-encode: a join keeps one sample entry per clip, which
        // some players (Samsung's, for one) refuse to open. A failed merge keeps the originals.
        plan.joinFallback = false;
    }
    float minRate = Float.MAX_VALUE, maxRate = 0;
    for (ClipInfo c : clips)
      if (c.frameRate > 0) {
        minRate = Math.min(minRate, c.frameRate);
        maxRate = Math.max(maxRate, c.frameRate);
      }
    if (maxRate > 0 && maxRate - minRate > maxRate * 0.02f) plan.notes.add("FRAME_RATE_DIFFERS");
    for (ClipInfo c : clips)
      if (!c.timestampIssues.isEmpty()) {
        plan.notes.add("TIMESTAMPS_NORMALIZED");
        break;
      }
    if (plan.method == Method.TRANSCODE) target(clips, plan);
    plan.estimatedBytes = estimate(clips, plan);
    return plan;
  }

  /**
   * Output size and format for a compatibility merge. The orientation and size are those covering
   * the longest total running time, so the most footage keeps its own size; the output is never
   * larger than the largest input (no needless upscaling of the whole result).
   */
  static void target(List<ClipInfo> clips, Plan plan) {
    long portrait = 0, landscape = 0;
    for (ClipInfo c : clips)
      if (c.portrait()) portrait += c.durationUs;
      else landscape += c.durationUs;
    boolean tall = portrait > landscape;
    Map<String, Long> byDims = new LinkedHashMap<>();
    int maxW = 0, maxH = 0;
    for (ClipInfo c : clips) {
      maxW = Math.max(maxW, c.displayWidth());
      maxH = Math.max(maxH, c.displayHeight());
      if (c.portrait() != tall) continue;
      byDims.merge(c.displayWidth() + "x" + c.displayHeight(), c.durationUs, Long::sum);
    }
    String best = null;
    long bestTime = -1, bestArea = -1;
    for (var e : byDims.entrySet()) {
      String[] d = e.getKey().split("x");
      long area = Long.parseLong(d[0]) * Long.parseLong(d[1]);
      if (e.getValue() > bestTime || (e.getValue() == bestTime && area > bestArea)) {
        best = e.getKey();
        bestTime = e.getValue();
        bestArea = area;
      }
    }
    int w, h;
    if (best == null) {
      w = maxW;
      h = maxH;
    } else {
      String[] d = best.split("x");
      w = Integer.parseInt(d[0]);
      h = Integer.parseInt(d[1]);
    }
    plan.width = Math.max(2, w & ~1);
    plan.height = Math.max(2, h & ~1);
    float rate = 0;
    for (ClipInfo c : clips) rate = Math.max(rate, c.frameRate);
    plan.frameRate = rate <= 0 ? 30 : Math.min(60, rate);
    Map<Integer, Long> rates = new HashMap<>();
    int channels = 0;
    for (ClipInfo c : clips)
      if (c.hasAudio) {
        plan.audio = true;
        rates.merge(c.sampleRate, c.durationUs, Long::sum);
        channels = Math.max(channels, c.channels);
      }
    int sampleRate = 48000;
    long longest = -1;
    for (var e : rates.entrySet())
      if (e.getKey() > 0 && e.getValue() > longest) {
        sampleRate = e.getKey();
        longest = e.getValue();
      }
    plan.sampleRate = sampleRate;
    plan.channels = plan.audio ? Math.max(1, Math.min(2, channels)) : 0;
  }

  /** An estimate (labelled as such in the UI), never a guarantee. */
  static long estimate(List<ClipInfo> clips, Plan plan) {
    if (plan.method == Method.STREAM_COPY || plan.method == Method.JOIN) {
      long sum = 0;
      for (ClipInfo c : clips)
        sum += c.fileBytes > 0 ? c.fileBytes : c.bitrate * c.durationUs / 8_000_000L;
      return sum;
    }
    double seconds = plan.totalDurationUs / 1e6;
    double videoBits =
        Math.max(500_000, (double) plan.width * plan.height * Math.max(1, plan.frameRate) * 0.1);
    double audioBits = plan.audio ? 128_000 : 0;
    return (long) ((videoBits + audioBits) * seconds / 8);
  }
}
