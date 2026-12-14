package com.adownloader.app.merge;

import android.content.Context;
import android.net.Uri;
import android.os.*;
import androidx.annotation.OptIn;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.audio.*;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.*;
import androidx.media3.transformer.*;
import com.adownloader.app.download.TransferControl;
import java.io.File;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/**
 * Compatibility join with media3 Transformer, used only when stream copy is not possible (or the
 * user asked for maximum compatibility). Every clip is decoded once and re-encoded to one format:
 * H.264 video at the planned size (scaled to fit, aspect kept, letterboxed when needed) and AAC audio
 * at one sample rate and channel layout. Clips without audio get silence, so audio and video stay in
 * step across the whole timeline. Output goes through the in-app MP4 muxer (64-bit offsets).
 *
 * <p>The output is ordinary (SDR) H.264, so HDR inputs (10-bit, PQ/HLG, as phones record) are tone
 * mapped to SDR. Tone mapping depends on the device's GPU and codecs, so it is tried in order: in
 * OpenGL, then by the decoder, then (last resort, colours less faithful) reading HDR as SDR. Without
 * HDR inputs nothing changes.
 */
// ExperimentalApi: the last-resort HDR mode (interpret HDR as SDR), used only after tone mapping failed.
@OptIn(markerClass = {UnstableApi.class, androidx.media3.common.util.ExperimentalApi.class})
final class TranscodeMerger {
  interface Listener {
    void progress(int percent);
  }

  private TranscodeMerger() {}

  static JSONObject merge(
      Context context,
      List<Uri> inputs,
      List<ClipInfo> clips,
      MergePlanner.Plan plan,
      File output,
      JSONObject facts,
      boolean stallDeviceCodecsForTest,
      TransferControl control,
      Listener listener)
      throws Exception {
    List<EditedMediaItem> items = new ArrayList<>();
    for (int i = 0; i < inputs.size(); i++) items.add(item(inputs.get(i), clips.get(i), plan));
    EditedMediaItemSequence sequence =
        plan.audio
            ? EditedMediaItemSequence.withAudioAndVideoFrom(items)
            : EditedMediaItemSequence.withVideoFrom(items);
    int hdrClips = 0;
    for (ClipInfo c : clips) if (hdr(c)) hdrClips++;
    int[] modes =
        hdrClips == 0
            ? new int[] {Composition.HDR_MODE_KEEP_HDR}
            : new int[] {
              Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
              Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC,
              Composition.HDR_MODE_EXPERIMENTAL_FORCE_INTERPRET_HDR_AS_SDR
            };
    org.json.JSONArray attempts = new org.json.JSONArray();
    facts.put("hdrClips", hdrClips).put("attempts", attempts);
    for (int m = 0; m < modes.length; m++) {
      Composition composition = new Composition.Builder(sequence).setHdrMode(modes[m]).build();
      String hdrMode = hdrModeName(modes[m]);
      try {
        try {
          if (stallDeviceCodecsForTest)
            throw new MergeException(MergeException.Stage.MERGE, "TRANSCODE_ERROR_CODE_MUXING_TIMEOUT");
          export(context, composition, output, control, listener, Codecs.DEVICE, MUXER_WAIT_MS, hdrMode, facts, attempts);
        } catch (MergeException stalled) {
          // The device's own (hardware) codecs never delivered a frame, or failed. Phones differ:
          // some hardware decoders or encoders stall in this pipeline (often while another app or
          // a playing page holds them). Android's own software codecs are slower but behave the
          // same everywhere, so the whole export runs once more with those.
          if (!softwareWorthTrying(stalled.code)) throw stalled;
          //noinspection ResultOfMethodCallIgnored
          output.delete();
          control.check();
          export(context, composition, output, control, listener, Codecs.SOFTWARE, MUXER_WAIT_RETRY_MS, hdrMode, facts, attempts);
        }
        return facts.put("hdrMode", hdrMode).put("hdrAttempts", attempts);
      } catch (MergeException failed) {
        boolean last = m == modes.length - 1;
        // Only a video processing problem is worth another way; space, cancel and the rest are not.
        if (last || !retryable(failed.code)) {
          // The usual reason every way fails: this device has no decoder for a 10-bit clip (many
          // phones decode their own 10-bit HEVC but not, say, 10-bit H.264). Name those clips.
          List<Integer> missing = undecodable(clips);
          // Without a decoder the export can also stall until the writer gives up (no frames
          // arrive), which ends as a muxing timeout rather than a decoder error.
          boolean noFrames =
              failed.code.contains("DECODING") || failed.code.contains("DECODER") || failed.code.contains("MUXING_TIMEOUT");
          if (!missing.isEmpty() && noFrames) {
            StringBuilder numbers = new StringBuilder();
            for (int n : missing) numbers.append(numbers.length() == 0 ? "" : "_").append(n);
            throw new MergeException(MergeException.Stage.MERGE, "HDR_DECODER_UNAVAILABLE_CLIPS_" + numbers, failed);
          }
          if (hdrClips > 0) throw new MergeException(MergeException.Stage.MERGE, failed.code + (m > 0 ? "_AFTER_" + (m + 1) + "_HDR_MODES" : ""), failed);
          throw failed;
        }
        //noinspection ResultOfMethodCallIgnored
        output.delete();
      }
    }
    throw new IllegalStateException("unreachable");
  }

  /** Which codecs an export uses. */
  enum Codecs {
    /** The device's preferred (normally hardware) codecs, with fallback to the others. */
    DEVICE,
    /** Android's software codecs first (hardware only where none exists). */
    SOFTWARE
  }

  static boolean softwareWorthTrying(String code) {
    return code.contains("MUXING_TIMEOUT") || code.contains("DECOD") || code.contains("ENCOD");
  }

  /** Decoders with software ones only (all of them when the device has no software decoder). */
  static final androidx.media3.exoplayer.mediacodec.MediaCodecSelector SOFTWARE_DECODERS =
      (mimeType, secure, tunneling) -> {
        List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> all =
            androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling);
        List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> software = new ArrayList<>();
        for (androidx.media3.exoplayer.mediacodec.MediaCodecInfo info : all)
          if (info.softwareOnly || !info.hardwareAccelerated) software.add(info);
        return software.isEmpty() ? all : software;
      };

  /** Encoders with software ones only (all of them when the device has no software encoder). */
  static final EncoderSelector SOFTWARE_ENCODERS =
      mimeType -> {
        com.google.common.collect.ImmutableList<android.media.MediaCodecInfo> all = EncoderUtil.getSupportedEncoders(mimeType);
        com.google.common.collect.ImmutableList.Builder<android.media.MediaCodecInfo> software =
            com.google.common.collect.ImmutableList.builder();
        for (android.media.MediaCodecInfo info : all) if (info.isSoftwareOnly()) software.add(info);
        com.google.common.collect.ImmutableList<android.media.MediaCodecInfo> list = software.build();
        return list.isEmpty() ? all : list;
      };

  /** How long the export may go without writing a sample (media3's own default is 10 s). */
  static final long MUXER_WAIT_MS = 30_000, MUXER_WAIT_RETRY_MS = 120_000;

  static boolean hdr(ClipInfo clip) {
    return clip.pixelFormat != null && clip.pixelFormat.contains("HDR");
  }

  /** 1-based numbers of 10-bit / HDR clips no decoder on this device declares support for. */
  static List<Integer> undecodable(List<ClipInfo> clips) {
    List<Integer> out = new ArrayList<>();
    android.media.MediaCodecList codecs = new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS);
    for (int i = 0; i < clips.size(); i++) {
      ClipInfo c = clips.get(i);
      if (c.pixelFormat == null || !(c.pixelFormat.contains("HDR") || c.pixelFormat.contains("yuv420p10"))) continue;
      if (c.videoMime == null || c.videoMime.isEmpty() || c.width <= 0 || c.height <= 0) continue;
      android.media.MediaFormat format = android.media.MediaFormat.createVideoFormat(c.videoMime, c.width, c.height);
      for (String part : c.pixelFormat.split(","))
        if (part.startsWith("profile="))
          try {
            format.setInteger(android.media.MediaFormat.KEY_PROFILE, Integer.parseInt(part.substring(8)));
          } catch (NumberFormatException ignored) {
          }
      if (codecs.findDecoderForFormat(format) == null) out.add(i + 1);
    }
    return out;
  }

  private static boolean retryable(String code) {
    return code.startsWith("TRANSCODE_ERROR_CODE_VIDEO_FRAME_PROCESSING")
        || code.startsWith("TRANSCODE_ERROR_CODE_DECODING")
        || code.startsWith("TRANSCODE_ERROR_CODE_DECODER")
        || code.startsWith("TRANSCODE_ERROR_CODE_ENCODING")
        || code.startsWith("TRANSCODE_ERROR_CODE_ENCODER")
        || code.startsWith("TRANSCODE_ERROR_CODE_HDR");
  }

  private static String hdrModeName(int mode) {
    switch (mode) {
      case Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL:
        return "TONE_MAP_OPEN_GL";
      case Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC:
        return "TONE_MAP_MEDIACODEC";
      case Composition.HDR_MODE_EXPERIMENTAL_FORCE_INTERPRET_HDR_AS_SDR:
        return "INTERPRET_HDR_AS_SDR";
      default:
        return "KEEP";
    }
  }

  private static void export(
      Context context,
      Composition composition,
      File output,
      TransferControl control,
      Listener listener,
      Codecs codecs,
      long muxerWaitMs,
      String hdrMode,
      JSONObject facts,
      org.json.JSONArray attempts)
      throws Exception {
    long started = SystemClock.elapsedRealtime();
    int[] best = {-1};
    long[] firstProgressMs = {-1};
    JSONObject attempt = new JSONObject().put("hdrMode", hdrMode).put("codecs", codecs.name()).put("muxerWaitMs", muxerWaitMs);
    attempts.put(attempt);
    // Every decoder opened (audio and video), in order, with how many tries it took.
    List<String> decoderNames = Collections.synchronizedList(new ArrayList<>());
    HandlerThread thread = new HandlerThread("merge-transcode");
    thread.start();
    Handler handler = new Handler(thread.getLooper());
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<ExportResult> result = new AtomicReference<>();
    AtomicReference<ExportException> error = new AtomicReference<>();
    AtomicReference<Transformer> transformer = new AtomicReference<>();
    try {
      handler.post(
          () -> {
            try {
              Transformer.Builder builder = new Transformer.Builder(context);
              boolean software = codecs == Codecs.SOFTWARE;
              DefaultDecoderFactory.Builder decoders = new DefaultDecoderFactory.Builder(context)
                      .setEnableDecoderFallback(true)
                      .setListener((name, failures) -> decoderNames.add(name + (failures.isEmpty() ? "" : " (after " + failures.size() + " failed)")));
              if (software) decoders.setMediaCodecSelector(SOFTWARE_DECODERS);
              builder.setAssetLoaderFactory(
                  new DefaultAssetLoaderFactory(
                      context, decoders.build(), androidx.media3.common.util.Clock.DEFAULT, /* logSessionId= */ null));
              DefaultEncoderFactory.Builder encoders = new DefaultEncoderFactory.Builder(context).setEnableFallback(true);
              if (software) encoders.setVideoEncoderSelector(SOFTWARE_ENCODERS);
              builder.setEncoderFactory(encoders.build());
              Transformer t =
                  builder
                      .setLooper(thread.getLooper())
                      .setVideoMimeType(MimeTypes.VIDEO_H264)
                      .setAudioMimeType(MimeTypes.AUDIO_AAC)
                      .setMuxerFactory(new InAppMp4Muxer.Factory())
                      .setMaxDelayBetweenMuxerSamplesMs(muxerWaitMs)
                      .addListener(
                          new Transformer.Listener() {
                            @Override
                            public void onCompleted(Composition c, ExportResult r) {
                              result.set(r);
                              done.countDown();
                            }

                            @Override
                            public void onError(Composition c, ExportResult r, ExportException e) {
                              result.set(r);
                              error.set(e);
                              done.countDown();
                            }
                          })
                      .build();
              transformer.set(t);
              t.start(composition, output.getAbsolutePath());
            } catch (RuntimeException failed) {
              error.set(ExportException.createForUnexpected(failed));
              done.countDown();
            }
          });
      ProgressHolder holder = new ProgressHolder();
      boolean canceled = false;
      while (!done.await(500, TimeUnit.MILLISECONDS)) {
        try {
          control.check();
        } catch (TransferControl.Stopped stopped) {
          canceled = true;
          CountDownLatch stoppedLatch = new CountDownLatch(1);
          handler.post(
              () -> {
                Transformer t = transformer.get();
                if (t != null) t.cancel();
                stoppedLatch.countDown();
              });
          stoppedLatch.await(10, TimeUnit.SECONDS);
          throw stopped;
        }
        FutureTask<Integer> poll =
            new FutureTask<>(
                () -> {
                  Transformer t = transformer.get();
                  return t != null
                          && t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE
                      ? holder.progress
                      : -1;
                });
        handler.post(poll);
        try {
          int percent = poll.get(2, TimeUnit.SECONDS);
          if (percent >= 0) {
            if (percent > 0 && firstProgressMs[0] < 0) firstProgressMs[0] = SystemClock.elapsedRealtime() - started;
            best[0] = Math.max(best[0], percent);
            listener.progress(percent);
          }
        } catch (TimeoutException slow) {
          // The export thread is busy; the next poll reads progress again.
        }
        if (canceled) break;
      }
      ExportException failure = error.get();
      ExportResult r = result.get();
      attempt
          .put("elapsedMs", SystemClock.elapsedRealtime() - started)
          .put("progress", best[0])
          .put("firstProgressMs", firstProgressMs[0]);
      codecFacts(attempt, r);
      synchronized (decoderNames) {
        attempt.put("decoders", new org.json.JSONArray(decoderNames));
      }
      if (failure != null) {
        attempt.put("result", "TRANSCODE_" + ExportException.getErrorCodeName(failure.errorCode));
        String name = ExportException.getErrorCodeName(failure.errorCode);
        if (MergeException.noSpace(failure))
          throw new MergeException(MergeException.Stage.MERGE, "STORAGE_FULL", failure);
        throw new MergeException(MergeException.Stage.MERGE, "TRANSCODE_" + name, failure);
      }
      attempt.put("result", "OK");
      if (r != null)
        facts
            .put("durationMs", r.durationMs)
            .put("fileSizeBytes", r.fileSizeBytes)
            .put("averageVideoBitrate", r.averageVideoBitrate)
            .put("averageAudioBitrate", r.averageAudioBitrate)
            .put("width", r.width)
            .put("height", r.height)
            .put("videoFrames", r.videoFrameCount)
            .put("sampleRate", r.sampleRate)
            .put("channels", r.channelCount);
    } finally {
      handler.post(
          () -> {
            Transformer t = transformer.get();
            if (t != null && error.get() == null && result.get() == null) t.cancel();
          });
      thread.quitSafely();
    }
  }

  /** The codecs an export used (also known when it failed), without names of files. */
  private static void codecFacts(JSONObject attempt, ExportResult r) {
    if (r == null) return;
    try {
      attempt
          .put("videoEncoder", r.videoEncoderName == null ? JSONObject.NULL : r.videoEncoderName)
          .put("audioEncoder", r.audioEncoderName == null ? JSONObject.NULL : r.audioEncoderName)
          .put("videoFrames", r.videoFrameCount);
    } catch (Exception ignored) {
      // Facts only.
    }
  }

  /** One input with the effects that bring it to the common output format. */
  static EditedMediaItem item(Uri uri, ClipInfo clip, MergePlanner.Plan plan) {
    List<androidx.media3.common.Effect> video = new ArrayList<>();
    video.add(Presentation.createForWidthAndHeight(plan.width, plan.height, Presentation.LAYOUT_SCALE_TO_FIT));
    if (clip.frameRate > plan.frameRate + 0.5f)
      video.add(FrameDropEffect.createDefaultFrameDropEffect(plan.frameRate));
    List<AudioProcessor> audio = new ArrayList<>();
    if (plan.audio) {
      // Resample and remix every item (including the silence generated for clips without audio)
      // to the one output format, so the sequence never changes audio format mid-timeline.
      SonicAudioProcessor rate = new SonicAudioProcessor();
      rate.setOutputSampleRateHz(plan.sampleRate);
      audio.add(rate);
      ChannelMixingAudioProcessor mix = new ChannelMixingAudioProcessor();
      for (int in = 1; in <= 6; in++)
        try {
          mix.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantPower(in, plan.channels));
        } catch (UnsupportedOperationException noDefault) {
          // That layout has no standard down-mix; such an input fails with a clear export error.
        }
      audio.add(mix);
    }
    return new EditedMediaItem.Builder(MediaItem.fromUri(uri))
        .setEffects(new Effects(audio, video))
        .build();
  }
}
