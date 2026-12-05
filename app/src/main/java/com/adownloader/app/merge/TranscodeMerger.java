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
 */
@OptIn(markerClass = UnstableApi.class)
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
      TransferControl control,
      Listener listener)
      throws Exception {
    List<EditedMediaItem> items = new ArrayList<>();
    for (int i = 0; i < inputs.size(); i++) items.add(item(inputs.get(i), clips.get(i), plan));
    EditedMediaItemSequence sequence =
        plan.audio
            ? EditedMediaItemSequence.withAudioAndVideoFrom(items)
            : EditedMediaItemSequence.withVideoFrom(items);
    Composition composition = new Composition.Builder(sequence).build();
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
              Transformer t =
                  new Transformer.Builder(context)
                      .setLooper(thread.getLooper())
                      .setVideoMimeType(MimeTypes.VIDEO_H264)
                      .setAudioMimeType(MimeTypes.AUDIO_AAC)
                      .setMuxerFactory(new InAppMp4Muxer.Factory())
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
          if (percent >= 0) listener.progress(percent);
        } catch (TimeoutException slow) {
          // The export thread is busy; the next poll reads progress again.
        }
        if (canceled) break;
      }
      ExportException failure = error.get();
      if (failure != null) {
        String name = ExportException.getErrorCodeName(failure.errorCode);
        if (MergeException.noSpace(failure))
          throw new MergeException(MergeException.Stage.MERGE, "STORAGE_FULL", failure);
        throw new MergeException(MergeException.Stage.MERGE, "TRANSCODE_" + name, failure);
      }
      ExportResult r = result.get();
      JSONObject facts = new JSONObject();
      if (r != null)
        facts
            .put("durationMs", r.durationUs / 1000)
            .put("fileSizeBytes", r.fileSizeBytes)
            .put("averageVideoBitrate", r.averageVideoBitrate)
            .put("averageAudioBitrate", r.averageAudioBitrate)
            .put("width", r.width)
            .put("height", r.height)
            .put("videoFrames", r.videoFrameCount)
            .put("sampleRate", r.sampleRate)
            .put("channels", r.channelCount);
      return facts;
    } finally {
      handler.post(
          () -> {
            Transformer t = transformer.get();
            if (t != null && error.get() == null && result.get() == null) t.cancel();
          });
      thread.quitSafely();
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
