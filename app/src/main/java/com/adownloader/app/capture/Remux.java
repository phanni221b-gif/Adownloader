package com.adownloader.app.capture;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import com.adownloader.app.download.TransferControl;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Muxes captured track files into one MP4 without re-encoding. Unlike the download muxer it takes
 * the first video and the first audio track from whichever file holds them, so a player that labels
 * its audio SourceBuffer "video/mp4" still yields both, and a file the platform cannot read is
 * skipped instead of failing the whole capture.
 */
final class Remux {
  private Remux() {}

  record Result(int videoTracks, int audioTracks, long samples, long skippedSamples, List<String> skipped) {
    JSONObject toJson() throws org.json.JSONException {
      return new JSONObject()
          .put("videoTracks", videoTracks)
          .put("audioTracks", audioTracks)
          .put("samples", samples)
          .put("skippedSamples", skippedSamples)
          .put("skippedInputs", new JSONArray(skipped));
    }
  }

  /** The platform extractor's view of a file: its tracks' formats, or the error it raised. */
  static Object describe(File file) {
    MediaExtractor e = new MediaExtractor();
    try {
      e.setDataSource(file.getAbsolutePath());
      JSONArray tracks = new JSONArray();
      for (int i = 0; i < e.getTrackCount(); i++) {
        MediaFormat f = e.getTrackFormat(i);
        JSONObject t = new JSONObject().put("mime", String.valueOf(f.getString(MediaFormat.KEY_MIME)));
        if (f.containsKey(MediaFormat.KEY_WIDTH)) t.put("width", f.getInteger(MediaFormat.KEY_WIDTH));
        if (f.containsKey(MediaFormat.KEY_HEIGHT)) t.put("height", f.getInteger(MediaFormat.KEY_HEIGHT));
        if (f.containsKey(MediaFormat.KEY_DURATION)) t.put("durationUs", f.getLong(MediaFormat.KEY_DURATION));
        tracks.put(t);
      }
      return tracks;
    } catch (Exception ex) {
      return ex.getClass().getSimpleName();
    } finally {
      e.release();
    }
  }

  private static final class In {
    final MediaExtractor extractor = new MediaExtractor();
    final List<Integer> sourceTracks = new ArrayList<>();
    final List<Integer> muxerTracks = new ArrayList<>();
    boolean done;
  }

  static Result mux(List<File> files, File output, TransferControl control) throws Exception {
    List<In> inputs = new ArrayList<>();
    List<String> skipped = new ArrayList<>();
    MediaMuxer muxer = new MediaMuxer(output.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
    boolean started = false, haveVideo = false, haveAudio = false;
    int videos = 0, audios = 0;
    long samples = 0, dropped = 0;
    try {
      for (File file : files) {
        In in = new In();
        try {
          in.extractor.setDataSource(file.getAbsolutePath());
        } catch (Exception unreadable) {
          skipped.add(file.getName() + ":" + unreadable.getClass().getSimpleName());
          in.extractor.release();
          continue;
        }
        for (int t = 0; t < in.extractor.getTrackCount(); t++) {
          MediaFormat format = in.extractor.getTrackFormat(t);
          String mime = String.valueOf(format.getString(MediaFormat.KEY_MIME));
          boolean video = mime.startsWith("video/"), audio = mime.startsWith("audio/");
          if ((video && haveVideo) || (audio && haveAudio) || (!video && !audio)) continue;
          int index;
          try {
            index = muxer.addTrack(format);
          } catch (IllegalArgumentException | IllegalStateException unsupported) {
            skipped.add(file.getName() + ":" + mime);
            continue;
          }
          if (video) {
            haveVideo = true;
            videos++;
          } else {
            haveAudio = true;
            audios++;
          }
          in.extractor.selectTrack(t);
          in.sourceTracks.add(t);
          in.muxerTracks.add(index);
        }
        if (in.sourceTracks.isEmpty()) {
          if (in.extractor.getTrackCount() == 0) skipped.add(file.getName() + ":NO_TRACKS");
          in.extractor.release();
        } else inputs.add(in);
      }
      if (inputs.isEmpty()) throw new IOException("NO_READABLE_TRACKS " + skipped);
      long first = Long.MAX_VALUE;
      for (In in : inputs) {
        long t = in.extractor.getSampleTime();
        if (t >= 0) first = Math.min(first, t);
      }
      if (first == Long.MAX_VALUE) throw new IOException("NO_SAMPLES " + skipped);
      muxer.start();
      started = true;
      ByteBuffer buffer = ByteBuffer.allocateDirect(4 << 20);
      MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
      while (true) {
        control.check();
        In next = null;
        long best = Long.MAX_VALUE;
        for (In in : inputs) {
          if (in.done) continue;
          long t = in.extractor.getSampleTime();
          if (t < 0) {
            in.done = true;
            continue;
          }
          if (t < best) {
            best = t;
            next = in;
          }
        }
        if (next == null) break;
        MediaExtractor ex = next.extractor;
        int slot = next.sourceTracks.indexOf(ex.getSampleTrackIndex());
        long size = ex.getSampleSize();
        if (slot < 0 || size < 0 || size > (64 << 20)) {
          dropped++;
          ex.advance();
          continue;
        }
        if (size > buffer.capacity()) buffer = ByteBuffer.allocateDirect((int) size);
        buffer.clear();
        int count = ex.readSampleData(buffer, 0);
        long time = Math.max(0, best - first);
        if (count < 0) {
          dropped++;
          ex.advance();
          continue;
        }
        int flags = ex.getSampleFlags();
        if ((flags & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0)
          throw new com.adownloader.app.download.DownloadError(
              com.adownloader.app.download.DownloadError.Category.DRM);
        info.set(0, count, time, (flags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        muxer.writeSampleData(next.muxerTracks.get(slot), buffer, info);
        samples++;
        ex.advance();
      }
      if (samples == 0) throw new IOException("NO_SAMPLES_WRITTEN");
      muxer.stop();
      started = false;
      return new Result(videos, audios, samples, dropped, skipped);
    } finally {
      if (started)
        try {
          muxer.stop();
        } catch (Exception ignored) {
        }
      muxer.release();
      for (In in : inputs) in.extractor.release();
    }
  }
}
