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
  /**
   * Save queue: times a stalled capture reopens its page and goes on from where the player stopped
   * (instead of failing and losing what was received), and how far before that point it restarts.
   */
  static final int CAPTURE_REOPENS = 12;
  static final double RESUME_OVERLAP_S = 15;
  /**
   * Save queue: when the player stops again at the same point after its page was reopened (a part
   * it cannot load), the page is reopened past that point, this many seconds further each time.
   * The file is then saved with that part missing, and says so.
   */
  static final double[] SKIP_S = {3, 10, 30};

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

  private static PageResolver current_;

  /** The resolver of the open browser screen, or null. */
  public static PageResolver current() {
    return current_;
  }

  private MseCapture capture;
  // Naming saved captures after their posts: pages opened one at a time, only to read the title.
  private final ArrayDeque<TaskManager.Retitle> retitles = new ArrayDeque<>();
  private TaskManager.Retitle retitling;
  private int retitleTotal, retitleDone, retitleRenamed, retitleUntitled, retitleDuplicates, retitleRedo;
  private java.util.function.Consumer<String> retitleResult;
  /** Per page read: {Retitle, its title options, page address it ended on}; renamed at the end. */
  private final List<Object[]> retitleFound = new ArrayList<>();
  private long captureStartedAt, lastGrowth, lastBytes;
  private int startTries;
  private boolean resent;
  /** The capture is reopening its page to go on from {@link #resumeAt} (seconds, else -1). */
  private boolean resuming;
  private int resumes;
  private long lastStateAsk;
  /** Where the data last stopped, tries at that point, the skip in use there, skips so far (s). */
  private double stallPos = -1, spotSkip, skippedS;
  private int spotTries;
  private double resumeAt = -1;

  public PageResolver(
      Context context, BrowserSessionManager browser, MediaExtensionManager extension, TaskManager tasks) {
    this.context = context.getApplicationContext();
    this.browser = browser;
    this.extension = extension;
    this.tasks = tasks;
    current_ = this;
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
            main.post(
                () -> {
                  if (!retitles.isEmpty()) loadRetitle();
                  else idle();
                });
            return;
          }
          if (!online()) {
            // No connection: the page waits in the queue instead of failing; checked again later.
            tasks.pageInterrupted(work.item);
            main.post(() -> waitForNetwork(work.capture));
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
    CaptureService.stop(context);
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
    resuming = false;
    resumes = 0;
    resumeAt = -1;
    stallPos = -1;
    spotSkip = 0;
    skippedS = 0;
    spotTries = 0;
    lastStateAsk = 0;
    if (work.capture)
      CaptureService.update(context, captureName(work), "재생 저장 · 페이지 여는 중", -1, DOWNLOAD_ICON, waitingNote());
    browser.loadWorker(worker, work.page);
    main.postDelayed(
        () -> {
          if (work.capture) pollCapture(work);
          else poll(work);
        },
        500);
  }

  /** Whether the device has a connection that reaches the internet. */
  private boolean online() {
    try {
      android.net.ConnectivityManager cm = context.getSystemService(android.net.ConnectivityManager.class);
      android.net.Network network = cm.getActiveNetwork();
      android.net.NetworkCapabilities caps = network == null ? null : cm.getNetworkCapabilities(network);
      return caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
    } catch (RuntimeException unknown) {
      return true;
    }
  }

  /** The queue holds still until the connection is back, then continues with the same page. */
  private void waitForNetwork(boolean capture) {
    if (closed) return;
    if (online()) {
      main.postDelayed(this::next, 1_000);
      return;
    }
    if (capture)
      CaptureService.update(context, "재생 저장 · 인터넷 연결 대기 중", "연결되면 이어서 진행합니다", -1, DOWNLOAD_ICON, waitingNote());
    main.postDelayed(() -> waitForNetwork(capture), 5_000);
  }

  /** The connection dropped during a capture: the page goes back to the queue (saved again later). */
  private void requeueOffline(TaskManager.PageWork work) {
    if (capture != null) capture.discard();
    capture = null;
    tasks.pageInterrupted(work.item);
    if (closed || current != work) return;
    current = null;
    if (worker != null) {
      worker.stopped = null;
      browser.loadWorker(worker, "about:blank");
    }
    main.postDelayed(() -> waitForNetwork(true), 1_000);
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
    if (capture != null && resuming) {
      // The page was opened again after a stall: once loaded, the capture goes on from resumeAt.
      boolean loaded = stoppedAt > 0 && now - stoppedAt >= 1_500;
      if (!loaded && now - startedAt < PAGE_LIMIT_MS) {
        main.postDelayed(() -> pollCapture(work), 500);
        return;
      }
      if (sendStart(false) <= 0) {
        if (++startTries < 10) {
          main.postDelayed(() -> pollCapture(work), 1_000);
          return;
        }
        noteStall(now, "REOPEN_NO_PLAYER");
        capture.discard();
        tasks.captureFailed(work.item, TaskManager.I_FAILED, "CAPTURE_STALLED", capture.report());
        capture = null;
        donePage(work);
        return;
      }
      resuming = false;
      resent = true;
      lastGrowth = now;
      main.postDelayed(() -> pollCapture(work), 1_000);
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
      tasks.captureFailed(work.item, TaskManager.BLOCKED, "DRM", capture.report());
      capture = null;
      donePage(work);
      return;
    }
    if (s.bytes() > lastBytes) {
      lastBytes = s.bytes();
      lastGrowth = now;
    }
    if (now - lastGrowth >= 10_000 && now - lastStateAsk >= 10_000) {
      // Not growing: ask the page what its player is doing, for the report if it stays stuck.
      lastStateAsk = now;
      try {
        extension.capture(worker.session, new org.json.JSONObject().put("kind", "mse-state"));
      } catch (Exception ignored) {
      }
    }
    boolean nearEnd = s.duration() > 0 && s.position() >= s.duration() * 0.97;
    if (!s.ended() && !nearEnd && now - lastGrowth >= 15_000 && !online()) {
      requeueOffline(work);
      return;
    }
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
        tasks.captureFailed(
            work.item, TaskManager.NO_MEDIA, s.hooked() ? "CAPTURE_NO_DATA" : "CAPTURE_NOT_MSE", capture.report());
        capture = null;
        donePage(work);
        return;
      }
    } else if (now - lastGrowth >= CAPTURE_STALL_MS || now - captureStartedAt >= CAPTURE_LIMIT_MS) {
      boolean limit = now - captureStartedAt >= CAPTURE_LIMIT_MS;
      boolean sameSpot = stallPos >= 0 && s.position() < stallPos + 1;
      if (!sameSpot) {
        // Got past the earlier point: the part skipped there (if any) is now a known gap.
        skippedS += spotSkip;
        spotSkip = 0;
        spotTries = 0;
        stallPos = s.position();
      }
      if (nearEnd) finishCapture(work);
      else if (!limit && resumes < CAPTURE_REOPENS && spotTries <= SKIP_S.length) {
        double at;
        String action;
        if (spotTries == 0) {
          at = Math.max(0, s.position() - RESUME_OVERLAP_S);
          action = "RESUME_" + (resumes + 1);
        } else {
          spotSkip = SKIP_S[spotTries - 1];
          at = s.position() + spotSkip;
          action = "SKIP_" + (int) spotSkip + "S";
        }
        spotTries++;
        noteStall(now, action);
        resumeCapture(work, at, spotTries > 1);
      } else {
        noteStall(now, limit ? "TIME_LIMIT" : "GAVE_UP");
        capture.discard();
        tasks.captureFailed(work.item, TaskManager.I_FAILED, "CAPTURE_STALLED", capture.report());
        capture = null;
        donePage(work);
      }
      return;
    }
    int percent = s.duration() > 0 && s.position() >= 0 ? (int) (s.position() * 100 / s.duration()) : 0;
    tasks.captureProgress(
        work.item, percent, s.bytes(), s.duration() > 0 ? (long) (s.duration() * 1000) : -1, s.height());
    CaptureService.update(
        context,
        captureName(work),
        "재생 저장 " + percent + "% · " + String.format(Locale.ROOT, "%.1fMB", s.bytes() / 1048576.0),
        percent,
        DOWNLOAD_ICON,
        waitingNote());
    main.postDelayed(() -> pollCapture(work), 1_000);
  }

  /** Adds what the app sees now (wait, connection, device power state) to the capture's report. */
  private void noteStall(long now, String action) {
    org.json.JSONObject c = new org.json.JSONObject();
    try {
      c.put("action", action).put("noDataS", (now - lastGrowth) / 1000)
          .put("pageAgeS", stoppedAt > 0 ? (now - stoppedAt) / 1000 : -1).put("online", online());
      android.net.ConnectivityManager cm = context.getSystemService(android.net.ConnectivityManager.class);
      android.net.Network network = cm.getActiveNetwork();
      android.net.NetworkCapabilities caps = network == null ? null : cm.getNetworkCapabilities(network);
      String transport = caps == null ? "NONE"
          : caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ? "WIFI"
          : caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) ? "CELLULAR"
          : caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) ? "VPN" : "OTHER";
      c.put("network", transport).put("metered", cm.isActiveNetworkMetered())
          .put("validated", caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED))
          .put("dataSaver", cm.getRestrictBackgroundStatus());
      android.os.PowerManager pm = context.getSystemService(android.os.PowerManager.class);
      c.put("screenOn", pm.isInteractive()).put("deviceIdle", pm.isDeviceIdleMode())
          .put("powerSave", pm.isPowerSaveMode())
          .put("batteryUnrestricted", pm.isIgnoringBatteryOptimizations(context.getPackageName()));
    } catch (Exception ignored) {
      // Whatever was read so far is kept.
    }
    capture.noteStall(c);
  }

  private boolean startCapture(TaskManager.PageWork work) {
    // The post's own title as the page reports it (og:title / h1), else the name it was queued with.
    String title = worker.detector.titleOf(work.page);
    if (title == null || title.isBlank()) title = worker.detector.titleOf(worker.url);
    if (title != null && !title.isBlank()) tasks.captureTitle(work.item, title);
    else
      title =
          com.adownloader.app.media.SiteTitles.shared(work.page, work.label) ? "" : work.label;
    try {
      capture = MseCapture.start(context, worker.session, title, true);
    } catch (Exception failed) {
      capture = null;
      return false;
    }
    if (sendStart(true) > 0) return true;
    capture.discard();
    capture = null;
    return false;
  }

  /**
   * The player stopped loading partway (no new data for {@link #CAPTURE_STALL_MS}): what was
   * received is kept, the page is opened again, and once it is loaded its player is moved to a
   * little before where the data ended. Its buffers continue the same tracks; fragments received
   * twice are kept once (by their time), so the file comes out whole.
   */
  private void resumeCapture(TaskManager.PageWork work, double at, boolean skipping) {
    resumes++;
    resuming = true;
    resumeAt = at;
    capture.resumed();
    try {
      extension.capture(worker.session, new org.json.JSONObject().put("kind", "mse-stop"));
    } catch (Exception ignored) {
    }
    startedAt = SystemClock.elapsedRealtime();
    stoppedAt = 0;
    startTries = 0;
    int loadsBefore = worker.loads;
    worker.stopped =
        () ->
            main.post(
                () -> {
                  if (current == work && stoppedAt == 0 && worker.loads > loadsBefore)
                    stoppedAt = SystemClock.elapsedRealtime();
                });
    CaptureService.update(
        context,
        captureName(work),
        skipping
            ? "재생 저장 · 받지 못하는 구간 " + (int) spotSkip + "초 건너뛰는 중"
            : "재생 저장 · 멈춘 곳부터 다시 여는 중 (" + resumes + ")",
        -1,
        DOWNLOAD_ICON,
        waitingNote());
    browser.loadWorker(worker, work.page);
    main.postDelayed(() -> pollCapture(work), 500);
  }

  private int sendStart(boolean restart) {
    try {
      return extension.capture(
          worker.session,
          new org.json.JSONObject()
              .put("kind", "mse-start")
              .put("rate", 1)
              .put("restart", restart && resumeAt < 0)
              .put("seek", resumeAt > 0 ? resumeAt : 0)
              .put("play", true)
              .put("fast", true));
    } catch (Exception failed) {
      return 0;
    }
  }

  private void finishCapture(TaskManager.PageWork work) {
    MseCapture done = capture;
    // Parts skipped on purpose: the file is saved with them missing, and the entry says how much.
    int gap = (int) Math.round(skippedS + spotSkip);
    CaptureService.update(context, captureName(work), "재생 저장 · 파일 만드는 중", -1, DOWNLOAD_ICON, waitingNote());
    done.stop();
    try {
      extension.capture(worker.session, new org.json.JSONObject().put("kind", "mse-stop"));
    } catch (Exception ignored) {
    }
    io.execute(
        () -> {
          try {
            MseCapture.Saved saved = done.finish(new TransferControl(), gap == 0);
            String note = gap > 0 ? "CAPTURE_SKIPPED_" + gap : saved.raw() ? "CAPTURE_RAW_TRACK" : "";
            tasks.captureDone(work.item, saved.uri().toString(), saved.bytes(), note, done.report());
          } catch (MseCapture.CaptureException empty) {
            if ("INCOMPLETE".equals(empty.code)) tasks.captureIncomplete(work.item, done.report());
            else tasks.captureFailed(work.item, TaskManager.NO_MEDIA, "CAPTURE_NO_DATA", done.report());
          } catch (DownloadError e) {
            boolean drm = e.category == DownloadError.Category.DRM;
            tasks.captureFailed(
                work.item, drm ? TaskManager.BLOCKED : TaskManager.I_FAILED, drm ? "DRM" : "CAPTURE_BUILD_FAILED", done.report());
          } catch (Exception e) {
            String detail = String.valueOf(e.getMessage());
            tasks.captureFailed(
                work.item,
                TaskManager.I_FAILED,
                detail.contains("ENOSPC") ? "NO_SPACE" : "CAPTURE_BUILD_FAILED",
                done.report());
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

  // ------------------------------------------------------------------ naming saved captures

  /**
   * Names the given saved captures after their posts: each page is opened on the hidden page only
   * to read its title (nothing is played or saved), and the file is renamed. One run at a time;
   * false when a run is already going. {@code result} gets a one-line summary on the main thread.
   */
  public boolean retitle(List<TaskManager.Retitle> targets, java.util.function.Consumer<String> result) {
    if (closed || retitling != null || !retitles.isEmpty()) return false;
    retitles.addAll(targets);
    retitleTotal = targets.size();
    retitleDone = retitleRenamed = retitleUntitled = retitleRedo = 0;
    retitleFound.clear();
    Map<String, Integer> pages = new HashMap<>();
    for (TaskManager.Retitle r : targets) pages.merge(mediaPath(r.page), 1, Integer::sum);
    retitleDuplicates = 0;
    for (int count : pages.values()) retitleDuplicates += count - 1;
    retitleResult = result;
    if (running) return true; // taken after the waiting pages
    running = true;
    next();
    return true;
  }

  private static final int DOWNLOAD_ICON = android.R.drawable.stat_sys_download,
      RENAME_ICON = android.R.drawable.ic_menu_edit;

  /** The video being saved, as the notification names it. */
  private static String captureName(TaskManager.PageWork work) {
    return work.label == null || work.label.isBlank() ? "재생 저장" : work.label;
  }

  /** Under a capture's notification: a file-name run waiting for the queue to finish. */
  private String waitingNote() {
    if (retitles.isEmpty() || retitling != null) return "재생 저장";
    return "재생 저장 · 이름 정리 대기 중 (" + retitles.size() + "개)";
  }

  private boolean retitleRenaming;

  /**
   * What the file-name run is doing, for the downloads tab: waiting behind the save queue, reading
   * page n of N, or renaming; null when no run is going.
   */
  public String retitleStatus() {
    if (retitleResult == null && retitles.isEmpty() && retitling == null && !retitleRenaming)
      return null;
    if (retitleRenaming) return "이름 정리: 파일 이름 바꾸는 중 (" + retitleTotal + "개)";
    if (retitling == null && current != null)
      return retitleDone == 0
          ? "이름 정리 대기 중: 재생 저장 대기열이 끝나면 시작합니다 (" + retitleTotal + "개)"
          : "이름 정리 잠시 멈춤: 재생 저장이 끝나면 이어서 합니다 (" + retitleDone + " / " + retitleTotal + ")";
    return "이름 정리 중: 페이지 " + Math.min(retitleDone + 1, retitleTotal) + " / " + retitleTotal + " 확인";
  }

  private void loadRetitle() {
    if (closed) return;
    TaskManager.Retitle r = retitles.poll();
    if (r == null) {
      idle();
      return;
    }
    if (worker == null) worker = browser.openWorker();
    retitling = r;
    startedAt = SystemClock.elapsedRealtime();
    stoppedAt = 0;
    int loadsBefore = worker.loads;
    worker.stopped =
        () ->
            main.post(
                () -> {
                  if (retitling == r && stoppedAt == 0 && worker.loads > loadsBefore)
                    stoppedAt = SystemClock.elapsedRealtime();
                });
    CaptureService.update(
        context,
        "이름 정리 중: 페이지 " + (retitleDone + 1) + " / " + retitleTotal + " 확인",
        "영상은 받지 않고 게시물 제목만 읽습니다",
        retitleTotal == 0 ? -1 : retitleDone * 100 / retitleTotal,
        RENAME_ICON,
        "이름 정리");
    MseCapture.clearProbe(worker.session);
    browser.loadWorker(worker, r.page);
    main.postDelayed(() -> pollRetitle(r), 500);
  }

  private void pollRetitle(TaskManager.Retitle r) {
    if (closed || retitling != r || worker == null) return;
    long now = SystemClock.elapsedRealtime();
    String title = worker.detector.reportedTitleOf(r.page);
    if (title == null || title.isBlank()) title = worker.detector.reportedTitleOf(worker.url);
    if (stoppedAt > 0) {
      // Ask the page's player how long its video is (to tell a cut-short file).
      try {
        extension.capture(worker.session, new org.json.JSONObject().put("kind", "mse-probe"));
      } catch (Exception ignored) {
      }
    }
    double pageSeconds = MseCapture.probed(worker.session);
    boolean read =
        title != null
            && !title.isBlank()
            && stoppedAt > 0
            && now - stoppedAt >= 1_500
            && (pageSeconds > 0 || now - stoppedAt >= 8_000);
    if (!read && now - startedAt < 25_000) {
      main.postDelayed(() -> pollRetitle(r), 500);
      return;
    }
    String page = worker.url == null ? r.page : worker.url;
    List<String> found = worker.detector.titleOptions(r.page);
    for (String t : worker.detector.titleOptions(page)) if (!found.contains(t)) found.add(t);
    io.execute(
        () -> {
          // Missing parts (a hole, or shorter than the page's video): saved again, old file kept
          // until the new one is complete.
          com.adownloader.app.capture.SavedCheck.Result check =
              com.adownloader.app.capture.SavedCheck.check(context, android.net.Uri.parse(r.uri));
          boolean redo = !r.knownGap && check != null && check.incomplete(pageSeconds);
          if (redo) tasks.captureRedo(r.item);
          main.post(
              () -> {
                retitleDone++;
                retitleFound.add(new Object[] {r, found, page});
                if (redo) retitleRedo++;
                retitling = null;
                if (worker != null) {
                  worker.stopped = null;
                  browser.loadWorker(worker, "about:blank");
                }
                if (retitles.isEmpty()) {
                  java.util.function.Consumer<String> result = retitleResult;
                  retitleResult = null;
                  List<Object[]> found_ = new ArrayList<>(retitleFound);
                  retitleFound.clear();
                  retitleRenaming = true;
                  CaptureService.update(
                      context, "이름 정리: 파일 이름 바꾸는 중", retitleTotal + "개", -1, RENAME_ICON, "이름 정리");
                  // Renamed once every page was read: a title several posts of a site share is
                  // the site's name, so those files keep their names.
                  io.execute(
                      () -> {
                        for (Object[] f : found_) {
                          TaskManager.Retitle fr = (TaskManager.Retitle) f[0];
                          @SuppressWarnings("unchecked")
                          List<String> options = (List<String>) f[1];
                          String pg = (String) f[2], t = null;
                          for (String o : options)
                            if (o != null
                                && !o.isBlank()
                                && !com.adownloader.app.media.SiteTitles.shared(fr.page, o)
                                && !com.adownloader.app.media.SiteTitles.shared(pg, o)) {
                              t = o;
                              break;
                            }
                          boolean ok = t != null && rename(fr, t);
                          if (ok) retitleRenamed++;
                          else retitleUntitled++;
                        }
                        main.post(
                            () -> {
                              retitleRenaming = false;
                              retitleSummary(result);
                            });
                      });
                }
                main.postDelayed(this::next, 300);
              });
        });
  }

  private void retitleSummary(java.util.function.Consumer<String> result) {
                  if (result != null)
                    result.accept(
                        "이름 정리 끝: "
                            + retitleTotal
                            + "개 중 "
                            + retitleRenamed
                            + "개를 게시물 제목으로 바꿨습니다"
                            + (retitleUntitled > 0 ? " · 게시물 제목을 찾지 못해 그대로 둠 " + retitleUntitled + "개" : "")
                            + (retitleDuplicates > 0 ? " · 같은 게시물 중복 " + retitleDuplicates + "개는 이름 뒤에 (2), (3)을 붙였습니다" : "")
                            + (retitleRedo > 0 ? " · 불완전 의심 " + retitleRedo + "개는 대기열에서 다시 받습니다" : ""));
  }

  /** Renames the saved file (Android keeps names unique in the folder); true when it now has the title. */
  private boolean rename(TaskManager.Retitle r, String title) {
    android.content.ContentResolver resolver = context.getContentResolver();
    android.net.Uri uri = android.net.Uri.parse(r.uri);
    String name = MseCapture.fileName(title);
    String free = MseCapture.freeName(context, name, uri);
    // Numbered "(2)", "(3)" names are checked first; Android may still refuse a name it sees taken.
    for (int n = 1; n <= 50; n++) {
      String candidate = n == 1 ? free : MseCapture.numbered(name, n + 1);
      try {
        android.content.ContentValues v = new android.content.ContentValues();
        v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, candidate);
        if (resolver.update(uri, v, null, null) > 0) {
          MseCapture.rescan(context, uri);
          tasks.captureTitle(r.item, title);
          return true;
        }
        return false; // the file is gone
      } catch (RuntimeException taken) {
        // Name in use (or refused): try the next numbered name.
      }
    }
    return false;
  }

  public void close() {
    closed = true;
    if (current_ == this) current_ = null;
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
