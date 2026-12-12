package com.adownloader.app.ui;

import android.os.Handler;
import android.os.Looper;
import android.view.View;
import androidx.appcompat.app.AppCompatActivity;
import com.adownloader.app.R;
import com.adownloader.app.browser.BrowserSessionManager;
import com.adownloader.app.browser.MediaExtensionManager;
import com.adownloader.app.capture.MseCapture;
import com.adownloader.app.download.TransferControl;
import com.adownloader.app.tasks.TaskManager;
import com.google.android.material.snackbar.Snackbar;
import java.util.Locale;
import java.util.concurrent.*;
import org.json.JSONObject;

/**
 * Menu flow for play-while-saving: start a capture on the current page, show its progress while the
 * page plays, and build and publish the file when the user stops it or the video ends. The capture
 * is also listed in the downloads tab. Pages can instead be added to the save queue, which saves
 * them one at a time on a hidden page (see PageResolver).
 */
public final class CaptureUi implements AutoCloseable {
  private static final ExecutorService worker =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "mse-capture-finish");
            t.setDaemon(true);
            return t;
          });
  private final AppCompatActivity activity;
  private final BrowserSessionManager browser;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private Snackbar running;
  private boolean closed, finishing;
  /** Downloads tab item of the capture running from the menu (outlives a recreated activity). */
  private static volatile long item = -1;

  public CaptureUi(AppCompatActivity activity, BrowserSessionManager browser) {
    this.activity = activity;
    this.browser = browser;
  }

  /** The capture started from the menu on the visible tab, or null (the queue's is not ours). */
  private static MseCapture manual() {
    MseCapture c = MseCapture.active();
    return c != null && !c.queued ? c : null;
  }

  private TaskManager tasks() {
    return TaskManager.get(activity);
  }

  public String menuTitle() {
    return manual() != null ? "재생 저장 끝내기 · 파일 만들기" : "재생하며 저장";
  }

  public void toggle() {
    if (manual() != null) finish();
    else offerStart();
  }

  private void offerStart() {
    UiSheets.action(
        activity,
        R.drawable.ic_download,
        "재생하며 저장",
        "다운로드가 막힌 영상을, 이 페이지의 플레이어가 받은 데이터 그대로 저장합니다. "
            + "고속 저장은 플레이어를 받아 둔 구간 끝으로 계속 건너뛰게 해서 재생 시간이 아니라 "
            + "인터넷 속도로 받습니다(소리는 꺼집니다). 끝나면 자동으로 파일을 만듭니다. "
            + "그동안 화면을 켜 두고 이 탭에 머물러 주세요. 플레이어가 고른 화질로 저장되고, "
            + "DRM 보호 영상은 저장할 수 없습니다.\n\n"
            + "저장 대기열에 추가하면 여러 페이지를 하나씩 숨은 페이지에서 고속 저장합니다. "
            + "다른 페이지를 계속 보면서 다운로드 탭에서 진행을 볼 수 있고, 그동안 앱은 열어 두어야 합니다.",
        "취소",
        "고속 저장",
        () -> begin(1, true),
        "저장 대기열에 추가",
        this::enqueue,
        "1배속으로 재생하며 저장",
        () -> begin(1, false));
  }

  /** The post title the page reported (og:title / h1), else the tab's title. */
  private String pageTitle(String url) {
    com.adownloader.app.media.MediaDetector detector = browser.getDetector();
    String title = detector == null ? null : detector.titleOf(url);
    if (title != null && !title.isBlank()) return title;
    String tab = browser.getTitle();
    // A tab title other posts of the site share is the site's name.
    return com.adownloader.app.media.SiteTitles.shared(url, tab) ? "" : tab;
  }

  /** Adds the visible page to the save queue (one page at a time, on a hidden page). */
  public void enqueue() {
    String url = browser.getUrl();
    if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) {
      message("이 페이지는 대기열에 추가할 수 없습니다.");
      return;
    }
    tasks()
        .createCapture(
            pageTitle(url),
            url,
            true,
            id ->
                message(
                    id > 0
                        ? "저장 대기열에 추가했습니다. 다운로드 탭에서 진행을 볼 수 있습니다."
                        : "저장 대기열에 추가하지 못했습니다."));
  }

  private void begin(double rate, boolean fast) {
    MseCapture queued = MseCapture.active();
    if (queued != null && queued.queued) {
      message("저장 대기열이 다른 영상을 저장하는 중입니다. 이 페이지는 대기열에 추가해 주세요.");
      return;
    }
    MediaExtensionManager extension = MediaExtensionManager.current();
    if (extension == null || browser.getSession() == null) {
      message("브라우저 확장이 준비되지 않았습니다. 잠시 후 다시 시도해 주세요.");
      return;
    }
    try {
      MseCapture.start(activity, browser.getSession(), pageTitle(browser.getUrl()));
      int frames =
          extension.capture(
              browser.getSession(),
              new JSONObject()
                  .put("kind", "mse-start")
                  .put("rate", rate)
                  .put("restart", true)
                  .put("play", true)
                  .put("fast", fast));
      if (frames == 0) {
        MseCapture capture = MseCapture.active();
        if (capture != null) capture.discard();
        message("이 페이지에 연결된 플레이어를 찾지 못했습니다. 페이지를 새로고침한 뒤 다시 시도해 주세요.");
        return;
      }
    } catch (Exception e) {
      message("재생 저장을 시작하지 못했습니다 (" + e.getClass().getSimpleName() + ").");
      return;
    }
    item = -1;
    String url = browser.getUrl();
    MseCapture started = MseCapture.active();
    tasks()
        .createCapture(
            pageTitle(url),
            url == null ? "" : url,
            false,
            id -> {
              // Still the same capture: list it; otherwise the entry is already outdated.
              if (started != null && MseCapture.active() == started && !started.isStopped()) item = id;
              else if (id > 0) tasks().captureFailed(id, TaskManager.I_CANCELED, "");
            });
    showRunning();
    tick();
  }

  private void showRunning() {
    if (closed) return;
    View root = activity.findViewById(R.id.app_root);
    running =
        Snackbar.make(root, "재생하며 저장 준비 중… 영상을 재생하세요.", Snackbar.LENGTH_INDEFINITE)
            .setAction("끝내기", v -> finish());
    running.show();
  }

  private void tick() {
    if (closed || finishing) return;
    MseCapture capture = manual();
    if (capture == null) return;
    long entry = item;
    if (entry > 0 && tasks().captureCanceled(entry)) {
      // Canceled from the downloads tab.
      capture.discard();
      stopPage();
      dismissRunning();
      tasks().captureFailed(entry, TaskManager.I_CANCELED, "");
      item = -1;
      message("재생 저장을 취소했습니다.");
      return;
    }
    MseCapture.Stats s = capture.stats();
    if (s.encrypted()) {
      capture.discard();
      stopPage();
      dismissRunning();
      if (entry > 0) tasks().captureFailed(entry, TaskManager.BLOCKED, "DRM", capture.report());
      item = -1;
      message("DRM으로 보호된 영상이라 저장할 수 없습니다.");
      return;
    }
    if (entry > 0) {
      int percent =
          s.duration() > 0 && s.position() >= 0 ? (int) (s.position() * 100 / s.duration()) : 0;
      tasks()
          .captureProgress(
              entry, percent, s.bytes(), s.duration() > 0 ? (long) (s.duration() * 1000) : -1, s.height());
    }
    if (s.ended() && s.bytes() > 0) {
      finish();
      return;
    }
    if (running != null && running.isShown())
      running.setText(
          s.bytes() == 0
              ? "재생하며 저장 중 · 영상을 재생하세요"
              : "재생하며 저장 중 · "
                  + megabytes(s.bytes())
                  + (s.position() >= 0
                      ? " · " + clock(s.position()) + (s.duration() > 0 ? " / " + clock(s.duration()) : "")
                      : ""));
    else if (running == null || !running.isShown()) showRunning();
    handler.postDelayed(this::tick, 1000);
  }

  /** Reattach the running indicator after the activity is recreated. */
  public void resume() {
    if (manual() != null && !finishing) {
      showRunning();
      tick();
    }
  }

  private void finish() {
    MseCapture capture = manual();
    if (capture == null || finishing) return;
    long entry = item;
    item = -1;
    finishing = true;
    capture.stop();
    stopPage();
    dismissRunning();
    Snackbar building =
        Snackbar.make(activity.findViewById(R.id.app_root), "저장한 데이터로 파일을 만드는 중…", Snackbar.LENGTH_INDEFINITE);
    building.show();
    worker.execute(
        () -> {
          String result;
          try {
            MseCapture.Saved saved = capture.finish(new TransferControl());
            if (entry > 0)
              tasks()
                  .captureDone(
                      entry, saved.uri().toString(), saved.bytes(), saved.raw() ? "CAPTURE_RAW_TRACK" : "", capture.report());
            result =
                (saved.raw()
                        ? "합치기에 실패해 받은 영상 트랙을 그대로 저장했습니다: Movies/Adownloader/"
                        : "저장했습니다: Movies/Adownloader/")
                    + saved.name()
                    + " ("
                    + megabytes(saved.bytes())
                    + ")";
          } catch (MseCapture.CaptureException e) {
            result = e.getMessage();
            if (entry > 0) tasks().captureFailed(entry, TaskManager.NO_MEDIA, "CAPTURE_NO_DATA", capture.report());
          } catch (com.adownloader.app.download.DownloadError e) {
            boolean drm = e.category == com.adownloader.app.download.DownloadError.Category.DRM;
            if (entry > 0)
              tasks()
                  .captureFailed(
                      entry, drm ? TaskManager.BLOCKED : TaskManager.I_FAILED, drm ? "DRM" : "CAPTURE_BUILD_FAILED", capture.report());
            result =
                e.category == com.adownloader.app.download.DownloadError.Category.DRM
                    ? "DRM으로 보호된 영상이라 저장할 수 없습니다."
                    : "파일을 만들지 못했습니다 (" + e.category + ").";
          } catch (Exception e) {
            String detail = String.valueOf(e.getMessage());
            if (entry > 0)
              tasks()
                  .captureFailed(
                      entry, TaskManager.I_FAILED, detail.contains("ENOSPC") ? "NO_SPACE" : "CAPTURE_BUILD_FAILED", capture.report());
            result =
                detail.contains("ENOSPC")
                    ? "저장 공간이 부족해 파일을 만들지 못했습니다."
                    : "파일을 만들지 못했습니다 (" + e.getClass().getSimpleName() + ").";
          }
          String text = result;
          handler.post(
              () -> {
                finishing = false;
                building.dismiss();
                if (!closed)
                  Snackbar.make(activity.findViewById(R.id.app_root), text, 10000)
                      .setTextMaxLines(4)
                      .show();
              });
        });
  }

  private void stopPage() {
    MediaExtensionManager extension = MediaExtensionManager.current();
    if (extension != null && browser.getSession() != null)
      try {
        extension.capture(browser.getSession(), new JSONObject().put("kind", "mse-stop"));
      } catch (Exception ignored) {
      }
  }

  private void dismissRunning() {
    if (running != null) running.dismiss();
    running = null;
  }

  private void message(String text) {
    if (!closed)
      Snackbar.make(activity.findViewById(R.id.app_root), text, Snackbar.LENGTH_LONG).show();
  }

  private static String megabytes(long bytes) {
    return String.format(Locale.ROOT, "%.1fMB", bytes / 1048576.0);
  }

  private static String clock(double seconds) {
    long s = (long) seconds;
    return s >= 3600
        ? String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        : String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60);
  }

  @Override
  public void close() {
    // The capture itself outlives a recreated activity; only this controller's views go away.
    closed = true;
    handler.removeCallbacksAndMessages(null);
    dismissRunning();
  }
}
