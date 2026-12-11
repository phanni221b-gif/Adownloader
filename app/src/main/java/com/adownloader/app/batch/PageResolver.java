package com.adownloader.app.batch;

import android.os.*;
import android.content.Context;
import com.adownloader.app.MediaCandidate;
import com.adownloader.app.browser.*;
import com.adownloader.app.capture.MseCapture;
import com.adownloader.app.download.CandidateAccess;
import com.adownloader.app.download.DownloadError;
import com.adownloader.app.download.TransferControl;
import com.adownloader.app.media.*;
import com.adownloader.app.tasks.TaskManager;
import java.util.*;
import java.util.concurrent.*;

/**
 * Resolves the pages of multi-page batches, one at a time, while the app is open: first whether the
 * page itself is reachable (server answer through the browser's network stack), then the page is
 * loaded in a hidden browser session with the same media detection as a tab, and its main video is
 * handed to the download queue. Page address and media address are kept apart; a refusal of either
 * is classified and that item stops (never bypassed).
 *
 * <p>Downloads continue in the background as ordinary jobs; only this page step needs the app open
 * because it needs the browser engine with its detection extension.
 *
 * <p>Pages of a play-while-saving batch (the save queue) are not handed to the download engine:
 * the hidden page's own player is driven to load the whole video at network speed (fast capture)
 * and the data it receives is saved, one page at a time, as on the visible tab.
 */
public final class PageResolver {
  /** Max time for one page: loading plus waiting for its media to be reported. */
  static final long PAGE_LIMIT_MS = 30_000, SETTLE_MS = 3_000, AFTER_LOAD_MS = 12_000;
  /** Save queue: no data at all after this; data stopped growing for this long; whole capture. */
  static final long CAPTURE_NO_DATA_MS = 60_000, CAPTURE_STALL_MS = 90_000, CAPTURE_LIMIT_MS = 4 * 3_600_000L;
  /** Save queue: wait this long for a capture started from the menu to end before giving up. */
  static final long CAPTURE_BUSY_MS = 60 * 60_000L;

  private final Context context;
  private final BrowserSessionManager browser;
  private final MediaExtensionManager extension;
  private final TaskManager tasks;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService io = Executors.newSingleThreadExecutor();
  private BrowserSessionManager.Worker worker;
  private boolean running, closed;
  private TaskManager.PageWork current;
  private long startedAt, stoppedAt, lastChange;
  private int lastCount = -1;
  private boolean rescanned;
  /** Per batch: media addresses already chosen for one of its pages. */
  private final Map<Long, Set<String>> usedMedia = new HashMap<>();

  private MseCapture capture;
  private long captureStartedAt, lastGrowth, lastBytes;
  private int startTries;
  private boolean resent;

  public PageResolver(
      Context context, BrowserSessionManager browser, MediaExtensionManager extension, TaskManager tasks) {
    this.context = context.getApplicationContext();
    this.browser = browser;
    this.extension = extension;
    this.tasks = tasks;
    tasks.setPageWorkListener(this::wake);
  }

  /** Pages are waiting (or may be): start working through them. */
  public void wake() {
    if (closed || running) return;
    running = true;
    next();
  }

  private void next() {
    if (closed) return;
    io.execute(
        () -> {
          TaskManager.PageWork work = tasks.nextPage();
          if (work == null) {
            main.post(this::idle);
            return;
          }
          Object[] access = PageAccess.check(work.page);
          PageAccess.Result result = (PageAccess.Result) access[0];
          int status = (Integer) access[1];
          if (result != PageAccess.Result.OK) {
            String state =
                result == PageAccess.Result.BLOCKED ? TaskManager.BLOCKED : TaskManager.I_FAILED;
            tasks.pageFailed(work.item, state, PageAccess.code(result, status));
            main.post(this::next);
            return;
          }
          main.post(() -> load(work));
        });
  }

  private void idle() {
    running = false;
    current = null;
    if (worker != null) {
      browser.closeWorker(worker);
      worker = null;
    }
  }

  private void load(TaskManager.PageWork work) {
    if (closed) return;
    if (worker == null) worker = browser.openWorker();
    current = work;
    startedAt = SystemClock.elapsedRealtime();
    stoppedAt = 0;
    lastChange = startedAt;
    lastCount = -1;
    rescanned = false;
    int loadsBefore = worker.loads;
    worker.stopped =
        () ->
            main.post(
                () -> {
                  if (current == work && stoppedAt == 0 && worker.loads > loadsBefore)
                    stoppedAt = SystemClock.elapsedRealtime();
                });
    capture = null;
    startTries = 0;
    resent = false;
    browser.loadWorker(worker, work.page);
    main.postDelayed(
        () -> {
          if (work.capture) pollCapture(work);
          else poll(work);
        },
        500);
  }

  // ------------------------------------------------------------------ save queue (capture)

  private void pollCapture(TaskManager.PageWork work) {
    if (closed || current != work || worker == null) return;
    long now = SystemClock.elapsedRealtime();
    if (tasks.captureCanceled(work.item)) {
      if (capture != null) capture.discard();
      capture = null;
      tasks.captureFailed(work.item, TaskManager.I_CANCELED, "");
      donePage(work);
      return;
    }
    if (capture == null) {
      boolean loaded = stoppedAt > 0 && now - stoppedAt >= 1_500;
      if (!loaded && now - startedAt < PAGE_LIMIT_MS) {
        main.postDelayed(() -> pollCapture(work), 500);
        return;
      }
      MseCapture other = MseCapture.active();
      if (other != null && !other.queued) {
        // The user is saving another video from the menu: one capture at a time, so wait for it.
        if (now - startedAt > CAPTURE_BUSY_MS) {
          tasks.captureFailed(work.item, TaskManager.I_FAILED, "CAPTURE_BUSY");
          donePage(work);
        } else main.postDelayed(() -> pollCapture(work), 2_000);
        return;
      }
      if (!startCapture(work)) {
        if (++startTries < 10) {
          // The page's frames may not have connected yet.
          main.postDelayed(() -> pollCapture(work), 1_000);
          return;
        }
        tasks.captureFailed(work.item, TaskManager.NO_MEDIA, "CAPTURE_NO_PLAYER");
        donePage(work);
        return;
      }
      captureStartedAt = lastGrowth = now;
      lastBytes = 0;
      main.postDelayed(() -> pollCapture(work), 1_000);
      return;
    }
    MseCapture.Stats s = capture.stats();
    if (s.encrypted()) {
      capture.discard();
      capture = null;
      tasks.captureFailed(work.item, TaskManager.BLOCKED, "DRM");
      donePage(work);
      return;
    }
    if (s.bytes() > lastBytes) {
      lastBytes = s.bytes();
      lastGrowth = now;
    }
    boolean nearEnd = s.duration() > 0 && s.position() >= s.duration() * 0.97;
    if (s.ended() && s.bytes() > 0) {
      finishCapture(work);
      return;
    }
    if (s.bytes() == 0) {
      if (!resent && now - captureStartedAt >= 20_000) {
        // A player that only appeared after the first request: ask the frames again.
        resent = true;
        extension.rescan(worker.session);
        sendStart(false);
      }
      if (now - captureStartedAt >= CAPTURE_NO_DATA_MS) {
        capture.discard();
        capture = null;
        tasks.captureFailed(work.item, TaskManager.NO_MEDIA, s.hooked() ? "CAPTURE_NO_DATA" : "CAPTURE_NOT_MSE");
        donePage(work);
        return;
      }
    } else if (now - lastGrowth >= CAPTURE_STALL_MS || now - captureStartedAt >= CAPTURE_LIMIT_MS) {
      if (nearEnd) finishCapture(work);
      else {
        capture.discard();
        capture = null;
        tasks.captureFailed(work.item, TaskManager.I_FAILED, "CAPTURE_STALLED");
        donePage(work);
      }
      return;
    }
    int percent = s.duration() > 0 && s.position() >= 0 ? (int) (s.position() * 100 / s.duration()) : 0;
    tasks.captureProgress(work.item, percent, s.bytes());
    main.postDelayed(() -> pollCapture(work), 1_000);
  }

  private boolean startCapture(TaskManager.PageWork work) {
    try {
      capture = MseCapture.start(context, worker.session, work.label, true);
    } catch (Exception failed) {
      capture = null;
      return false;
    }
    if (sendStart(true) > 0) return true;
    capture.discard();
    capture = null;
    return false;
  }

  private int sendStart(boolean restart) {
    try {
      return extension.capture(
          worker.session,
          new org.json.JSONObject()
              .put("kind", "mse-start")
              .put("rate", 1)
              .put("restart", restart)
              .put("play", true)
              .put("fast", true));
    } catch (Exception failed) {
      return 0;
    }
  }

  private void finishCapture(TaskManager.PageWork work) {
    MseCapture done = capture;
    done.stop();
    try {
      extension.capture(worker.session, new org.json.JSONObject().put("kind", "mse-stop"));
    } catch (Exception ignored) {
    }
    io.execute(
        () -> {
          try {
            MseCapture.Saved saved = done.finish(new TransferControl());
            tasks.captureDone(work.item, saved.uri().toString(), saved.bytes(), saved.raw() ? "CAPTURE_RAW_TRACK" : "");
          } catch (MseCapture.CaptureException empty) {
            tasks.captureFailed(work.item, TaskManager.NO_MEDIA, "CAPTURE_NO_DATA");
          } catch (DownloadError e) {
            boolean drm = e.category == DownloadError.Category.DRM;
            tasks.captureFailed(work.item, drm ? TaskManager.BLOCKED : TaskManager.I_FAILED, drm ? "DRM" : "CAPTURE_BUILD_FAILED");
          } catch (Exception e) {
            String detail = String.valueOf(e.getMessage());
            tasks.captureFailed(work.item, TaskManager.I_FAILED, detail.contains("ENOSPC") ? "NO_SPACE" : "CAPTURE_BUILD_FAILED");
          }
          main.post(
              () -> {
                if (capture == done) capture = null;
                donePage(work);
              });
        });
  }

  /** The page's work is over (saved, failed or canceled): blank the hidden page, take the next. */
  private void donePage(TaskManager.PageWork work) {
    if (closed || current != work) return;
    current = null;
    if (worker != null) {
      worker.stopped = null;
      browser.loadWorker(worker, "about:blank");
    }
    main.postDelayed(this::next, 300);
  }

  private void poll(TaskManager.PageWork work) {
    if (closed || current != work || worker == null) return;
    long now = SystemClock.elapsedRealtime();
    List<MediaCandidate> found = worker.detector.snapshot();
    if (found.size() != lastCount) {
      lastCount = found.size();
      lastChange = now;
    }
    if (stoppedAt > 0 && !rescanned && now - stoppedAt > 1_000) {
      // Ask the page's frames once to report what they hold now (no reload, no playback forced).
      rescanned = true;
      extension.rescan(worker.session);
    }
    Set<String> used = usedMedia.computeIfAbsent(work.task, k -> new HashSet<>());
    boolean supported = choose(found, used) != null;
    boolean settled = stoppedAt > 0 && supported && now - lastChange >= SETTLE_MS;
    boolean gaveUp =
        now - startedAt >= PAGE_LIMIT_MS || (stoppedAt > 0 && now - stoppedAt >= AFTER_LOAD_MS);
    if (!settled && !gaveUp) {
      main.postDelayed(() -> poll(work), 500);
      return;
    }
    MediaCandidate chosen = choose(found, used);
    if (chosen != null) {
      MediaCandidate latest = worker.detector.latest(chosen.getIdentityKey());
      MediaCandidate ready = worker.detector.forDownload(latest == null ? chosen : latest);
      int count = CandidateGroups.group(found, CandidateAccess::get).size();
      used.add(mediaPath(ready.getUrl()));
      tasks.pageResolved(work.item, ready, count);
    } else if (!found.isEmpty())
      // Only protected (encrypted / DRM) media on this page: classified, never downloaded.
      tasks.pageFailed(work.item, TaskManager.BLOCKED, "MEDIA_PROTECTED");
    else tasks.pageFailed(work.item, TaskManager.NO_MEDIA, stoppedAt > 0 ? "NO_MEDIA_FOUND" : "PAGE_LOAD_TIMEOUT");
    current = null;
    worker.stopped = null;
    browser.loadWorker(worker, "about:blank");
    main.postDelayed(this::next, 300);
  }

  /**
   * The page's main video: entries grouped like the media list (one per video); a downloadable one
   * seen playing first, then one confirmed by a real media response, then the detector's order.
   */
  public static MediaCandidate choose(List<MediaCandidate> found) {
    return choose(found, Collections.emptySet());
  }

  /**
   * As {@link #choose(List)}, but a video already chosen for another page of the same batch ranks
   * below the page's other videos: a clip that every page carries (a promotion or preview that plays
   * by itself in the hidden page) is not the page's own video.
   */
  static MediaCandidate choose(List<MediaCandidate> found, Set<String> usedElsewhere) {
    List<CandidateGroups.Group> groups = CandidateGroups.group(found, CandidateAccess::get);
    MediaCandidate best = null;
    int bestScore = Integer.MIN_VALUE;
    for (CandidateGroups.Group g : groups) {
      MediaCandidate c = g.primary();
      if (c.getType() == MediaCandidate.MediaType.PROTECTED) continue;
      int score = 0;
      if ("ELEMENT_PLAYING".equals(c.getMetadata().get("playbackState"))) score += 4;
      if (CandidateEvidence.of(c) == CandidateEvidence.VERIFIED_RESPONSE) score += 2;
      if (c.getType() != MediaCandidate.MediaType.AUDIO) score += 1;
      if (usedElsewhere.contains(mediaPath(c.getUrl()))) score -= 16;
      if (score > bestScore) {
        best = c;
        bestScore = score;
      }
    }
    return best;
  }

  /** A media address without fragment, host in lower case, to recognise the same media across pages. */
  static String mediaPath(String url) {
    try {
      java.net.URI uri = new java.net.URI(url);
      return (uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT))
          + uri.getRawPath()
          + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    } catch (Exception invalid) {
      return url;
    }
  }

  public void close() {
    closed = true;
    tasks.setPageWorkListener(null);
    main.removeCallbacksAndMessages(null);
    io.shutdownNow();
    if (capture != null) {
      capture.discard();
      capture = null;
    }
    if (current != null) {
      // Checked again when the browser is next available.
      tasks.pageInterrupted(current.item);
      current = null;
    }
    if (worker != null) {
      browser.closeWorker(worker);
      worker = null;
    }
  }
}
