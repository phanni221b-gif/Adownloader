package com.adownloader.app;

import static org.junit.Assert.*;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import com.adownloader.app.browser.BrowserSessionManager;
import com.adownloader.app.download.CandidateAccess;
import com.adownloader.app.download.ObservationHealth;
import com.adownloader.app.media.CandidateGroups;
import com.adownloader.app.media.MediaDetector;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;

/**
 * The media list's rescan and reload buttons, compared on permitted, self-served test media at five
 * points: right after the first load, after 20 s of playback, after a rescan, after a reload, and
 * after 20 s of playback following the reload. At each point the test records the candidate count,
 * the playback detection, the observation counters, the list's status line and whether a download
 * of the offered entry completes, and logs them as RELOAD_FACTS.
 *
 * <p>The page's video address carries a token that changes with every page load, as signed
 * addresses do; the server refuses an old token. So a candidate left over from before a reload
 * would fail, which the test also checks, while the comparison itself is about whether the
 * reload changes download success for an address that is current.
 */
@RunWith(AndroidJUnit4.class)
public class RescanReloadComparisonTest {
  private static final String TAG = "RELOAD_FACTS";
  private final Instrumentation app = InstrumentationRegistry.getInstrumentation();
  private final Context context = app.getTargetContext();
  private ServerSocket server;
  private ExecutorService network;
  private MainActivity activity;
  private int port;
  private volatile int generation;
  private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
  private final List<Long> created = Collections.synchronizedList(new ArrayList<>());

  @Before
  public void start() throws Exception {
    app.getUiAutomation()
        .executeShellCommand("pm grant com.adownloader.app android.permission.POST_NOTIFICATIONS")
        .close();
    CandidateAccess.clear();
    server = new ServerSocket(0, 32, InetAddress.getByName("0.0.0.0"));
    port = server.getLocalPort();
    network = Executors.newCachedThreadPool();
    network.execute(
        () -> {
          while (!server.isClosed())
            try {
              Socket socket = server.accept();
              network.execute(() -> serve(socket));
            } catch (IOException ignored) {
            }
        });
  }

  private byte[] fixture(String name) throws IOException {
    try (InputStream in = app.getContext().getAssets().open("fixtures/" + name)) {
      return in.readAllBytes();
    }
  }

  private void serve(Socket socket) {
    try (Socket client = socket) {
      BufferedReader in =
          new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.ISO_8859_1));
      String first = in.readLine();
      if (first == null) return;
      String target = first.split(" ")[1];
      String path = target.replaceAll("\\?.*", "");
      String token = target.contains("t=") ? target.replaceAll(".*[?&]t=([0-9]+).*", "$1") : "";
      while (true) {
        String line = in.readLine();
        if (line == null || line.isEmpty()) break;
      }
      requests.add(target);
      String status = "200 OK", type = "application/vnd.apple.mpegurl";
      byte[] bytes;
      if (path.equals("/watch")) {
        int g = ++generation;
        type = "text/html; charset=utf-8";
        bytes =
            ("<!DOCTYPE html><title>reload comparison</title>"
                    + "<video id=v src='/v/index.m3u8?t=" + g + "' playsinline muted></video>"
                    + "<button onclick='v.play()' style='font-size:40px'>Play fixture</button>")
                .getBytes(StandardCharsets.UTF_8);
      } else if (!token.equals(String.valueOf(generation))) {
        // A token from an earlier page load: refused, as an expired signed address is.
        status = "403 Forbidden";
        type = "text/plain";
        bytes = "expired".getBytes(StandardCharsets.UTF_8);
      } else if (path.equals("/v/index.m3u8")) {
        StringBuilder out = new StringBuilder();
        for (String line : new String(fixture("playlist.m3u8"), StandardCharsets.UTF_8).split("\n")) {
          String l = line.trim();
          out.append(
                  !l.isEmpty() && !l.startsWith("#")
                      ? "/seg/" + l.substring(l.lastIndexOf('/') + 1) + "?t=" + token
                      : l)
              .append('\n');
        }
        bytes = out.toString().getBytes(StandardCharsets.UTF_8);
      } else if (path.startsWith("/seg/")) {
        type = "video/mp2t";
        bytes = fixture(path.substring(5));
      } else {
        status = "404 Not Found";
        bytes = new byte[0];
      }
      client.getOutputStream().write(
          ("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + bytes.length
                  + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
      client.getOutputStream().write(bytes);
    } catch (Exception ignored) {
    }
  }

  @After
  public void stop() throws Exception {
    if (activity != null) app.runOnMainSync(() -> activity.finish());
    var store = com.adownloader.app.jobs.DownloadJobs.get(context).store;
    for (long id : created) {
      var job = store.get(id);
      if (job != null && job.uri != null && !job.uri.isEmpty())
        try {
          context.getContentResolver().delete(Uri.parse(job.uri), null, null);
        } catch (RuntimeException ignored) {
        }
      store.state(id, com.adownloader.app.jobs.DownloadJobStore.State.CANCELED, "");
      store.cleanup(id);
    }
    store.clearTerminal(com.adownloader.app.jobs.DownloadJobStore.State.CANCELED);
    server.close();
    network.shutdownNow();
    CandidateAccess.clear();
  }

  private BrowserSessionManager browser() throws Exception {
    var f = MainActivity.class.getDeclaredField("browser");
    f.setAccessible(true);
    return (BrowserSessionManager) f.get(activity);
  }

  private MediaDetector detector() throws Exception {
    return browser().getDetector();
  }

  private MediaCandidate video(List<MediaCandidate> all, int token) {
    for (MediaCandidate c : all) if (c.getUrl().contains("/v/index.m3u8?t=" + token)) return c;
    return null;
  }

  private com.adownloader.app.jobs.DownloadJobStore.Job download(MediaCandidate c) throws Exception {
    var jobs = com.adownloader.app.jobs.DownloadJobs.get(context);
    CountDownLatch ready = new CountDownLatch(1);
    jobs.whenReady(ready::countDown);
    assertTrue(ready.await(15, TimeUnit.SECONDS));
    java.util.concurrent.atomic.AtomicLong id = new java.util.concurrent.atomic.AtomicLong(-1);
    CountDownLatch saved = new CountDownLatch(1);
    jobs.enqueue(c, v -> { id.set(v); saved.countDown(); });
    assertTrue(saved.await(15, TimeUnit.SECONDS));
    created.add(id.get());
    long until = System.currentTimeMillis() + 60000;
    com.adownloader.app.jobs.DownloadJobStore.Job job = null;
    while (System.currentTimeMillis() < until) {
      job = jobs.store.get(id.get());
      if (job.state == com.adownloader.app.jobs.DownloadJobStore.State.COMPLETED
          || job.state == com.adownloader.app.jobs.DownloadJobStore.State.FAILED
          || job.state == com.adownloader.app.jobs.DownloadJobStore.State.NEEDS_REFRESH) break;
      Thread.sleep(200);
    }
    return job;
  }

  private String statusLine(UiDevice device) {
    UiObject2 status = device.findObject(By.res("com.adownloader.app", "media_sheet_status"));
    return status == null ? "" : status.getText();
  }

  /** One row of the comparison; downloads the offered entry and records the outcome. */
  private JSONObject record(String stage, int token, UiDevice device) throws Exception {
    List<MediaCandidate> all = detector().snapshot();
    List<CandidateGroups.Group> groups = CandidateGroups.group(all, CandidateAccess::get);
    MediaCandidate current = video(all, token);
    Map<String, Object> observation = ObservationHealth.snapshot();
    var metrics = detector().detectionDiagnostics;
    JSONObject row =
        new JSONObject()
            .put("stage", stage)
            .put("pageLoad", generation)
            .put("candidates", all.size())
            .put("entries", groups.size())
            .put("currentAddressListed", current != null)
            .put("staleAddresses", all.stream().filter(c -> !c.getUrl().contains("t=" + token)).count())
            .put("playbackState", current == null ? "" : current.getMetadata().getOrDefault("playbackState", "NOT_OBSERVED"))
            .put("pagePlaybackObserved", metrics != null && metrics.optInt("playbackObserved") > 0)
            .put("observationVerdict", observation.get("observationVerdict"))
            .put("playerMediaSuccess", observation.get("playerMediaSuccess"))
            .put("elementPlayingReports", observation.get("elementPlayingReports"))
            .put("rescanRequests", observation.get("rescanRequests"))
            .put("rescanReplies", observation.get("rescanReplies"))
            .put("pageReloads", observation.get("pageReloads"))
            .put("sheetStatus", statusLine(device));
    if (current != null) {
      var job = download(detector().forDownload(current));
      row.put("download", job.state.name()).put("downloadError", job.error == null ? "" : job.error);
    } else row.put("download", "NO_CANDIDATE");
    Log.i(TAG, row.toString());
    return row;
  }

  private void waitFor(String what, long ms, Callable<Boolean> done) throws Exception {
    long until = System.currentTimeMillis() + ms;
    while (System.currentTimeMillis() < until) {
      if (done.call()) return;
      Thread.sleep(250);
    }
    fail("timed out: " + what);
  }

  /** Taps the page's play button until its address is marked playing, then plays 20 s. */
  private void play20s(UiDevice device, int token) throws Exception {
    long tapped = 0, until = System.currentTimeMillis() + 45000;
    while (System.currentTimeMillis() < until) {
      MediaCandidate c = video(detector().snapshot(), token);
      if (c != null && "ELEMENT_PLAYING".equals(c.getMetadata().get("playbackState"))) break;
      if (System.currentTimeMillis() - tapped > 8000) {
        var button = device.findObject(By.text("Play fixture"));
        if (button != null) {
          button.click();
          tapped = System.currentTimeMillis();
        }
      }
      Thread.sleep(500);
    }
    Thread.sleep(20000);
  }

  private void openSheet(UiDevice device) throws Exception {
    device.findObject(By.res("com.adownloader.app", "media_action")).click();
    waitFor("media list open", 10000, () -> device.hasObject(By.res("com.adownloader.app", "media_rescan")));
  }

  @Test
  public void rescanAndReloadAreComparedOnDownloadsNotOnlyOnTheirDisplay() throws Exception {
    activity =
        (MainActivity)
            app.startActivitySync(
                new Intent(context, MainActivity.class)
                    .setData(Uri.parse("http://127.0.0.1:" + port + "/watch"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
    UiDevice device = UiDevice.getInstance(app);
    JSONArray table = new JSONArray();

    // 1. Right after the first load: the element's address is known from the page only.
    waitFor("first page candidate", 30000, () -> video(detector().snapshot(), 1) != null && !browser().isLoading());
    JSONObject initial = record("1-initial-load", 1, device);
    table.put(initial);

    // 2. After 20 s of playback.
    play20s(device, 1);
    JSONObject played = record("2-played-20s", 1, device);
    table.put(played);
    MediaCandidate before = video(detector().snapshot(), 1);

    // 3. Rescan from the media list: the page is not loaded again and playback is kept.
    openSheet(device);
    long pageLoads = requests.stream().filter(r -> r.startsWith("/watch")).count();
    long replies = ((Number) ObservationHealth.snapshot().get("rescanReplies")).longValue();
    device.findObject(By.res("com.adownloader.app", "media_rescan")).click();
    waitFor("rescan answered", 10000,
        () -> ((Number) ObservationHealth.snapshot().get("rescanReplies")).longValue() > replies);
    Thread.sleep(1500);
    JSONObject rescanned = record("3-rescan", 1, device);
    table.put(rescanned);
    assertEquals("a rescan does not load the page again",
        pageLoads, requests.stream().filter(r -> r.startsWith("/watch")).count());
    assertTrue("the list names the rescan: " + rescanned, rescanned.getString("sheetStatus").contains("(재검색)"));

    // 4. Reload from the media list: GeckoSession.reload(), then only the new page's media.
    device.findObject(By.res("com.adownloader.app", "media_reload")).click();
    waitFor("page loaded again", 30000,
        () -> generation == 2 && video(detector().snapshot(), 2) != null && !browser().isLoading());
    Thread.sleep(1500);
    JSONObject reloaded = record("4-reload", 2, device);
    table.put(reloaded);
    assertTrue("the list names the reload: " + reloaded, reloaded.getString("sheetStatus").contains("(새로고침)"));
    device.pressBack();

    // 5. After 20 s of playback on the reloaded page.
    play20s(device, 2);
    JSONObject replayed = record("5-reload-played-20s", 2, device);
    table.put(replayed);

    // The address from before the reload, had it stayed listed, no longer downloads (used as it
    // was, not looked up again in the detector, which would hand back the current address).
    var stale = download(before);
    JSONObject staleRow =
        new JSONObject().put("stage", "6-stale-address-from-before-reload").put("download", stale.state.name())
            .put("downloadError", stale.error == null ? "" : stale.error);
    Log.i(TAG, staleRow.toString());
    table.put(staleRow);
    Log.i(TAG, "table " + table);

    // Candidate counts: one address per page load, never a second entry for it.
    for (JSONObject row : List.of(initial, played, rescanned, reloaded, replayed)) {
      assertEquals("one candidate: " + row, 1, row.getInt("candidates"));
      assertEquals("one entry: " + row, 1, row.getInt("entries"));
      assertEquals("nothing from an earlier page load is listed: " + row, 0, row.getLong("staleAddresses"));
    }
    // Playback detection follows the page: seen after playing, kept by a rescan, cleared by a reload.
    assertNotEquals(initial.toString(), "ELEMENT_PLAYING", initial.getString("playbackState"));
    assertEquals(played.toString(), "ELEMENT_PLAYING", played.getString("playbackState"));
    assertEquals(rescanned.toString(), "ELEMENT_PLAYING", rescanned.getString("playbackState"));
    assertNotEquals(reloaded.toString(), "ELEMENT_PLAYING", reloaded.getString("playbackState"));
    assertEquals(replayed.toString(), "ELEMENT_PLAYING", replayed.getString("playbackState"));
    // Downloads of the current address complete at every point; what changes between the points is
    // what is displayed, not whether the download works.
    for (JSONObject row : List.of(initial, played, rescanned, reloaded, replayed))
      assertEquals("download at " + row.getString("stage") + ": " + row, "COMPLETED", row.getString("download"));
    assertNotEquals("an address from before the reload is refused by the server: " + staleRow,
        "COMPLETED", staleRow.getString("download"));
  }
}
