package com.adownloader.app.merge;

import java.util.*;
import org.json.*;

/**
 * What the merge needs to know about one input, read before any work starts. Pure data so the
 * planner and its tests do not need Android media classes.
 */
public final class ClipInfo {
  public int index;
  public String container = ""; // e.g. video/mp4, video/webm
  public long fileBytes = -1;
  public long durationUs;
  public long bitrate; // bits/s, whole file

  public boolean hasVideo, hasAudio;
  public String videoMime = "", audioMime = "";
  public int width, height, rotation;
  public float frameRate;
  public long videoBitrate, audioBitrate;
  public long videoDurationUs, audioDurationUs;
  /** Earliest sample time per track (may be negative, e.g. AAC priming); MIN_VALUE = none. */
  public long firstVideoUs = Long.MIN_VALUE, firstAudioUs = Long.MIN_VALUE;
  /** Profile/level, colour and bit depth: what decides whether frames share a pixel format. */
  public String pixelFormat = "";
  public int sampleRate, channels;
  /** Hash of the codec configuration (SPS/PPS, AudioSpecificConfig...); equal → same stream setup. */
  public String videoConfig = "", audioConfig = "";
  public int videoTracks, audioTracks;
  public boolean encrypted;
  /** Timestamp anomalies found while reading sample times. */
  public final List<String> timestampIssues = new ArrayList<>();

  /** Width and height as displayed (after rotation). */
  public int displayWidth() {
    return rotation % 180 == 0 ? width : height;
  }

  public int displayHeight() {
    return rotation % 180 == 0 ? height : width;
  }

  public boolean portrait() {
    return displayHeight() > displayWidth();
  }

  public JSONObject toJson() {
    JSONObject o = new JSONObject();
    try {
      o.put("index", index)
          .put("container", container)
          .put("fileBytes", fileBytes)
          .put("durationMs", durationUs / 1000)
          .put("bitrate", bitrate)
          .put("video", hasVideo)
          .put("audio", hasAudio)
          .put("videoCodec", videoMime)
          .put("audioCodec", audioMime)
          .put("width", width)
          .put("height", height)
          .put("rotation", rotation)
          .put("frameRate", Math.round(frameRate * 100) / 100.0)
          .put("videoBitrate", videoBitrate)
          .put("audioBitrate", audioBitrate)
          .put("pixelFormat", pixelFormat)
          .put("sampleRate", sampleRate)
          .put("channels", channels)
          .put("firstVideoMs", firstVideoUs == Long.MIN_VALUE ? JSONObject.NULL : (Object) (firstVideoUs / 1000))
          .put("firstAudioMs", firstAudioUs == Long.MIN_VALUE ? JSONObject.NULL : (Object) (firstAudioUs / 1000))
          .put("videoDurationMs", videoDurationUs / 1000)
          .put("audioDurationMs", audioDurationUs / 1000)
          .put("videoTracks", videoTracks)
          .put("audioTracks", audioTracks)
          .put("encrypted", encrypted)
          .put("timestampIssues", new JSONArray(timestampIssues));
    } catch (JSONException impossible) {
    }
    return o;
  }
}
