package com.adownloader.app.merge;

import android.content.Context;
import android.media.*;
import android.net.Uri;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.muxer.MediaMuxerCompat;
import com.adownloader.app.download.TransferControl;
import java.io.FileDescriptor;
import java.nio.ByteBuffer;
import java.util.*;

/**
 * Lossless join: encoded samples are copied in the user's order, never decoded. Each clip starts
 * where the previous one ended (the later of its audio and video end), and audio keeps its offset to
 * video inside every clip, so sync is preserved.
 *
 * <p>The MP4 writer is media3's {@link MediaMuxerCompat}: it writes 64-bit chunk offsets and a
 * 64-bit mdat size, so results larger than 4 GiB are valid. Samples stream through one reusable
 * buffer; no clip is held in memory.
 */
@OptIn(markerClass = UnstableApi.class)
final class StreamCopyMerger {
  interface Listener {
    /** Bytes of input read so far. */
    void progress(long readBytes);

    /** Called every few MiB written; throws to stop safely (for example before the disk is full). */
    void checkSpace(long writtenBytes) throws MergeException;
  }

  static final class Timeline {
    /** Output start time of each clip and where its audio / video actually begin (µs). */
    final List<Long> starts = new ArrayList<>(), videoStarts = new ArrayList<>(), audioStarts = new ArrayList<>();

    long endUs, writtenBytes;

    /**
     * Plain join only: one video sample entry per distinct clip configuration, and from which
     * video sample (1-based) each clip's entry applies. Null when not needed (one configuration) or
     * not possible (parameter sets not in Annex-B form).
     */
    List<byte[]> sampleEntries;

    long[] runFirstSample;
    int[] runEntry;
  }

  private StreamCopyMerger() {}

  static Timeline merge(
      Context context,
      List<Uri> inputs,
      List<ClipInfo> clips,
      FileDescriptor output,
      TransferControl control,
      Listener listener)
      throws Exception {
    return merge(context, inputs, clips, output, control, listener, false);
  }

  /**
   * With {@code join}, clips may differ in size and encoder settings (same codec): the parameter
   * sets of every later clip (its SPS/PPS, or VPS/SPS/PPS) are written in front of its first video
   * frame, so a decoder switches to that clip's settings there.
   */
  static Timeline merge(
      Context context,
      List<Uri> inputs,
      List<ClipInfo> clips,
      FileDescriptor output,
      TransferControl control,
      Listener listener,
      boolean join)
      throws Exception {
    Timeline timeline = new Timeline();
    MediaMuxerCompat muxer = new MediaMuxerCompat(output, MediaMuxerCompat.OUTPUT_FORMAT_MP4);
    try {
      ClipInfo first = clips.get(0);
      int videoOut = -1, audioOut = -1;
      MediaExtractor probe = new MediaExtractor();
      try {
        open(context, probe, inputs.get(0));
        int[] tracks = tracks(probe);
        MediaFormat video = probe.getTrackFormat(tracks[0]);
        // Rotation goes in the track header once (orientation hint), not also in the format.
        if (video.containsKey(MediaFormat.KEY_ROTATION)) video.removeKey(MediaFormat.KEY_ROTATION);
        videoOut = muxer.addTrack(video);
        if (first.hasAudio && tracks[1] >= 0) audioOut = muxer.addTrack(probe.getTrackFormat(tracks[1]));
      } catch (RuntimeException unsupported) {
        throw new MergeException(MergeException.Stage.MERGE, "MUXER_REJECTED_FORMAT", unsupported);
      } finally {
        probe.release();
      }
      if (first.rotation != 0) muxer.setOrientationHint(first.rotation);
      muxer.start();
      ByteBuffer buffer = ByteBuffer.allocateDirect(2 * 1024 * 1024);
      MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
      long offset = 0, read = 0, nextSpaceCheck = 0;
      // Plain join: each distinct configuration gets its own sample entry (see Mp4SampleEntries).
      List<byte[]> configs = new ArrayList<>(), entries = new ArrayList<>();
      List<Long> runFirst = new ArrayList<>();
      List<Integer> runConfig = new ArrayList<>();
      boolean describeClips = join;
      long videoSamples = 0;
      for (int i = 0; i < inputs.size(); i++) {
        control.check();
        ClipInfo clip = clips.get(i);
        MediaExtractor extractor = new MediaExtractor();
        try {
          open(context, extractor, inputs.get(i));
          int[] tracks = tracks(extractor);
          int videoIn = tracks[0], audioIn = audioOut >= 0 ? tracks[1] : -1;
          if (videoIn < 0 || (audioOut >= 0 && audioIn < 0))
            throw new MergeException(MergeException.Stage.MERGE, "TRACK_MISSING_IN_CLIP_" + (i + 1));
          extractor.selectTrack(videoIn);
          if (audioIn >= 0) extractor.selectTrack(audioIn);
          MediaFormat clipFormat = extractor.getTrackFormat(videoIn);
          byte[] config = join ? parameterSets(clipFormat) : null;
          // Every clip's first frame carries its own parameter sets, the first clip's too: a reader
          // may configure the decoder from any of the sample entries (see below).
          byte[] parameterSets = config;
          boolean newConfig = false;
          if (describeClips) {
            if (config == null) describeClips = false;
            else {
              int known = -1;
              for (int c = 0; c < configs.size(); c++) if (Arrays.equals(configs.get(c), config)) known = c;
              if (known < 0) {
                configs.add(config);
                known = configs.size() - 1;
                newConfig = true;
              }
              runFirst.add(videoSamples + 1);
              runConfig.add(known);
            }
          }
          long start = Long.MAX_VALUE;
          if (clip.firstVideoUs != Long.MIN_VALUE) start = Math.min(start, clip.firstVideoUs);
          if (audioIn >= 0 && clip.firstAudioUs != Long.MIN_VALUE) start = Math.min(start, clip.firstAudioUs);
          if (start == Long.MAX_VALUE) start = 0;
          long videoEnd = offset, audioEnd = offset, videoStep = 0, audioStep = 0;
          long lastVideo = Long.MIN_VALUE, lastAudio = Long.MIN_VALUE;
          long firstVideoOut = -1, firstAudioOut = -1;
          timeline.starts.add(offset);
          while (true) {
            control.check();
            int track = extractor.getSampleTrackIndex();
            if (track < 0) break;
            int flags = extractor.getSampleFlags();
            if ((flags & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0)
              throw new MergeException(MergeException.Stage.MERGE, "DRM_PROTECTED_INPUT");
            long size = extractor.getSampleSize();
            if (size > buffer.capacity()) {
              if (size > 64L * 1024 * 1024)
                throw new MergeException(MergeException.Stage.MERGE, "SAMPLE_TOO_LARGE");
              buffer = ByteBuffer.allocateDirect((int) size);
            }
            buffer.clear();
            int count = extractor.readSampleData(buffer, 0);
            if (count < 0) break;
            // The writer requires exactly the sample between position and limit.
            buffer.position(0);
            buffer.limit(count);
            long time = extractor.getSampleTime();
            long out = Math.max(0, offset + (time - start));
            boolean isVideo = track == videoIn;
            ByteBuffer sample = buffer;
            if (isVideo && newConfig && describeClips) {
              // This configuration's own sample entry, as the MP4 writer builds it.
              try {
                entries.add(sampleEntry(context, clipFormat, buffer, count));
              } catch (Exception unavailable) {
                describeClips = false;
              }
              newConfig = false;
            }
            if (isVideo && parameterSets != null) {
              // This clip's own parameter sets go with its first frame (in-band, Annex-B).
              sample = ByteBuffer.allocateDirect(parameterSets.length + count);
              sample.put(parameterSets).put(buffer);
              sample.flip();
              count = sample.limit();
              parameterSets = null;
            }
            info.set(
                0,
                count,
                out,
                (flags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            try {
              muxer.writeSampleData(isVideo ? videoOut : audioOut, sample, info);
            } catch (RuntimeException failure) {
              if (MergeException.noSpace(failure))
                throw new MergeException(MergeException.Stage.MERGE, "STORAGE_FULL", failure);
              throw new MergeException(MergeException.Stage.MERGE, "MUXER_WRITE_FAILED", failure);
            }
            if (isVideo) {
              videoSamples++;
              if (firstVideoOut < 0 || out < firstVideoOut) firstVideoOut = out;
              if (lastVideo != Long.MIN_VALUE && out > lastVideo) videoStep = out - lastVideo;
              lastVideo = Math.max(lastVideo, out);
            } else {
              if (firstAudioOut < 0 || out < firstAudioOut) firstAudioOut = out;
              if (lastAudio != Long.MIN_VALUE && out > lastAudio) audioStep = out - lastAudio;
              lastAudio = Math.max(lastAudio, out);
            }
            read += count;
            timeline.writtenBytes += count;
            if (timeline.writtenBytes >= nextSpaceCheck) {
              listener.checkSpace(timeline.writtenBytes);
              nextSpaceCheck = timeline.writtenBytes + 16L * 1024 * 1024;
              listener.progress(read);
            }
            extractor.advance();
          }
          if (lastVideo == Long.MIN_VALUE)
            throw new MergeException(MergeException.Stage.MERGE, "EMPTY_CLIP_" + (i + 1));
          if (videoStep <= 0) videoStep = clip.frameRate > 0 ? (long) (1_000_000 / clip.frameRate) : 33_333;
          videoEnd = lastVideo + videoStep;
          if (lastAudio != Long.MIN_VALUE) {
            if (audioStep <= 0) audioStep = clip.sampleRate > 0 ? 1024L * 1_000_000 / clip.sampleRate : 21_333;
            audioEnd = lastAudio + audioStep;
          }
          timeline.videoStarts.add(firstVideoOut);
          timeline.audioStarts.add(firstAudioOut);
          // The next clip starts after both tracks of this one: no overlap, and audio keeps its
          // own offset to video inside the clip.
          offset = Math.max(videoEnd, audioEnd);
        } finally {
          extractor.release();
        }
        listener.progress(read);
      }
      timeline.endUs = offset;
      try {
        muxer.stop();
      } catch (RuntimeException failure) {
        if (MergeException.noSpace(failure))
          throw new MergeException(MergeException.Stage.MERGE, "STORAGE_FULL", failure);
        throw new MergeException(MergeException.Stage.MERGE, "MUXER_FINISH_FAILED", failure);
      }
      if (describeClips && configs.size() > 1 && entries.size() == configs.size()) {
        // Android's MP4 reader (MediaExtractor) gives the track the LAST sample entry's parameter
        // sets, so the first clip's entry goes last: the decoder starts with the first clip's
        // configuration and switches at the in-band parameter sets of each later clip.
        int n = configs.size();
        List<byte[]> ordered = new ArrayList<>(entries.subList(1, n));
        ordered.add(entries.get(0));
        timeline.sampleEntries = ordered;
        timeline.runFirstSample = new long[runFirst.size()];
        timeline.runEntry = new int[runFirst.size()];
        for (int r = 0; r < runFirst.size(); r++) {
          timeline.runFirstSample[r] = runFirst.get(r);
          int c = runConfig.get(r);
          timeline.runEntry[r] = c == 0 ? n : c;
        }
      }
      return timeline;
    } finally {
      // After a failure the file is incomplete; the caller removes it.
      try {
        muxer.release();
      } catch (RuntimeException ignored) {
        // stop() already reported the failure; release only frees the descriptor copy.
      }
    }
  }

  /**
   * The video sample entry ('avc1' or 'hvc1' with its avcC / hvcC) that the MP4 writer makes for
   * this format, taken from a one-frame file written with it.
   */
  static byte[] sampleEntry(Context context, MediaFormat format, ByteBuffer sample, int count) throws Exception {
    java.io.File temp = java.io.File.createTempFile("entry-", ".mp4", context.getCacheDir());
    try {
      MediaMuxerCompat muxer = new MediaMuxerCompat(temp.getAbsolutePath(), MediaMuxerCompat.OUTPUT_FORMAT_MP4);
      try {
        if (format.containsKey(MediaFormat.KEY_ROTATION)) format.removeKey(MediaFormat.KEY_ROTATION);
        int track = muxer.addTrack(format);
        muxer.start();
        ByteBuffer copy = ByteBuffer.allocateDirect(count);
        ByteBuffer source = sample.duplicate();
        source.position(0);
        source.limit(count);
        copy.put(source).flip();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        info.set(0, count, 0, MediaCodec.BUFFER_FLAG_KEY_FRAME);
        muxer.writeSampleData(track, copy, info);
        muxer.stop();
      } finally {
        muxer.release();
      }
      try (java.io.FileInputStream in = new java.io.FileInputStream(temp)) {
        return Mp4SampleEntries.firstVideoSampleEntry(in.getChannel());
      }
    } finally {
      if (!temp.delete()) temp.deleteOnExit();
    }
  }

  /**
   * Gives the finished file one sample entry per clip configuration ({@link Timeline#sampleEntries});
   * on failure the file is left as the writer made it.
   */
  static void describeClips(FileDescriptor fd, Timeline timeline) throws java.io.IOException {
    // Positional reads and writes on the caller's descriptor; neither stream owns it.
    java.nio.channels.FileChannel in = new java.io.FileInputStream(fd).getChannel();
    java.nio.channels.FileChannel out = new java.io.FileOutputStream(fd).getChannel();
    Mp4SampleEntries.apply(in, out, timeline.sampleEntries, timeline.runFirstSample, timeline.runEntry);
  }

  /**
   * A video format's parameter sets as Annex-B NAL units (csd-0 then csd-1, each starting with a
   * start code, as MediaExtractor gives them); null when the format has none.
   */
  static byte[] parameterSets(MediaFormat format) {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    for (String key : new String[] {"csd-0", "csd-1", "csd-2"}) {
      if (!format.containsKey(key)) continue;
      ByteBuffer csd = format.getByteBuffer(key).duplicate();
      byte[] bytes = new byte[csd.remaining()];
      csd.get(bytes);
      boolean startCode =
          bytes.length > 4 && bytes[0] == 0 && bytes[1] == 0 && (bytes[2] == 1 || (bytes[2] == 0 && bytes[3] == 1));
      if (!startCode) return null;
      out.write(bytes, 0, bytes.length);
    }
    return out.size() == 0 ? null : out.toByteArray();
  }

  /** {video track, audio track} (first of each kind), -1 when absent. */
  static int[] tracks(MediaExtractor extractor) {
    int video = -1, audio = -1;
    for (int t = 0; t < extractor.getTrackCount(); t++) {
      String mime = extractor.getTrackFormat(t).getString(MediaFormat.KEY_MIME);
      if (mime == null) continue;
      if (mime.startsWith("video/") && video < 0) video = t;
      else if (mime.startsWith("audio/") && audio < 0) audio = t;
    }
    return new int[] {video, audio};
  }

  /**
   * Opens a clip for reading. Right after a re-encode attempt the provider can refuse a new reader
   * for a moment ("Failed to instantiate extractor"), so this tries the address, then an open file
   * descriptor, a few times before giving up.
   */
  static void open(Context context, MediaExtractor extractor, Uri uri) throws Exception {
    Exception last = null;
    for (int attempt = 0; attempt < 4; attempt++) {
      if (attempt > 0) Thread.sleep(500L * attempt);
      try {
        extractor.setDataSource(context, uri, null);
        return;
      } catch (java.io.IOException | RuntimeException byAddress) {
        last = byAddress;
      }
      try (android.content.res.AssetFileDescriptor fd = context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
        if (fd != null) {
          if (fd.getDeclaredLength() < 0) extractor.setDataSource(fd.getFileDescriptor());
          else extractor.setDataSource(fd.getFileDescriptor(), fd.getStartOffset(), fd.getDeclaredLength());
          return;
        }
      } catch (java.io.IOException | RuntimeException byDescriptor) {
        last = byDescriptor;
      }
    }
    throw last;
  }
}
