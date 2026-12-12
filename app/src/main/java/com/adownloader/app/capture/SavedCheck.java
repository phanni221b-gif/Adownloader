package com.adownloader.app.capture;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

/**
 * Checks a saved video for missing parts without decoding it: its length, and the largest jump
 * between consecutive sample times of its video track (a hole where fragments were never received).
 */
public final class SavedCheck {
  /** A hole longer than this, or a file this much shorter than the page's video, is incomplete. */
  public static final double HOLE_SECONDS = 2.0, SHORT_SECONDS = 3.0;

  public record Result(double seconds, double holeSeconds) {
    /** Missing a part, judged against the page's own length when known ({@code pageSeconds} > 0). */
    public boolean incomplete(double pageSeconds) {
      return holeSeconds > HOLE_SECONDS || (pageSeconds > 0 && seconds < pageSeconds - SHORT_SECONDS);
    }
  }

  private SavedCheck() {}

  /** Null when the file cannot be read. */
  public static Result check(Context context, Uri uri) {
    MediaExtractor extractor = new MediaExtractor();
    try {
      extractor.setDataSource(context, uri, null);
      int track = -1;
      for (int i = 0; i < extractor.getTrackCount(); i++) {
        String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
        if (mime != null && mime.startsWith("video/")) {
          track = i;
          break;
        }
      }
      if (track < 0 && extractor.getTrackCount() > 0) track = 0;
      if (track < 0) return null;
      extractor.selectTrack(track);
      long first = -1, previous = -1, last = 0, hole = 0;
      while (true) {
        long t = extractor.getSampleTime();
        if (t < 0) break;
        if (first < 0) first = t;
        // Decode order can step back a little (B-frames); only forward jumps count.
        if (previous >= 0 && t > previous) hole = Math.max(hole, t - previous);
        previous = Math.max(previous, t);
        last = Math.max(last, t);
        if (!extractor.advance()) break;
      }
      if (first < 0) return null;
      return new Result((last - Math.min(first, 0)) / 1e6, hole / 1e6);
    } catch (Exception unreadable) {
      return null;
    } finally {
      extractor.release();
    }
  }
}
