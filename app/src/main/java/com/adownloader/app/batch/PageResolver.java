package com.adownloader.app.batch;

import android.os.*;
import com.adownloader.app.MediaCandidate;
import com.adownloader.app.browser.*;
import com.adownloader.app.download.CandidateAccess;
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
 */
public final class PageResolver {
  /** Max time for one page: loading plus waiting for its media to be reported. */
  static final long PAGE_LIMIT_MS = 30_000, SETTLE_MS = 3_000, AFTER_LOAD_MS = 12_000;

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

  public PageResolver(BrowserSessionManager browser, MediaExtensionManager extension, TaskManager tasks) {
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
    browser.loadWorker(worker, work.page);
    main.postDelayed(() -> poll(work), 500);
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
