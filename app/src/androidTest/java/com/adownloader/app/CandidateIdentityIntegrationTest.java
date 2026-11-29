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
import com.adownloader.app.browser.BrowserSessionManager;
import com.adownloader.app.download.CandidateAccess;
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
 * Field case (jobs 205/206): one video page produced two download buttons, one per playlist
 * address, and each address failed differently. This page, served locally with permitted test
 * media, carries
 *
 * <ul>
 *   <li>the video element's own playlist (played by the browser),
 *   <li>the same playlist at a second address on another host (a data attribute),
 *   <li>a different video (a data attribute),
 *   <li>an address on the segment host that refuses with a 403 challenge page.
 * </ul>
 *
 * On real GeckoView the test checks that playback is recorded for the played address only, that
 * the media list offers two entries (the video and the different video) with the mirror and the
 * refused address listed under the first, that the offered entry downloads, and that downloading
 * the refused address fails as a named server refusal without repeated requests.
 */
@RunWith(AndroidJUnit4.class)
public class CandidateIdentityIntegrationTest {
  private final Instrumentation app = InstrumentationRegistry.getInstrumentation();
  private final Context context = app.getTargetContext();
  private ServerSocket server;
  private ExecutorService network;
  private MainActivity activity;
  private int port;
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

  /** The fixture playlist with each segment line rewritten to {@code base + name}. */
  private byte[] playlist(String name, String base) throws IOException {
    StringBuilder out = new StringBuilder();
    for (String line : new String(fixture(name), StandardCharsets.UTF_8).split("\n")) {
      String l = line.trim();
      out.append(!l.isEmpty() && !l.startsWith("#") ? base + l.substring(l.lastIndexOf('/') + 1) : l).append('\n');
    }
    return out.toString().getBytes(StandardCharsets.UTF_8);
  }

  private void serve(Socket socket) {
    try (Socket client = socket) {
      BufferedReader in =
          new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.ISO_8859_1));
      String first = in.readLine();
      if (first == null) return;
      String path = first.split(" ")[1].replaceAll("\\?.*", "");
      String host = "";
      for (String line; (line = in.readLine()) != null && !line.isEmpty(); )
        if (line.toLowerCase(Locale.ROOT).startsWith("host:")) host = line.substring(5).trim();
      requests.add(host + path);
      String status = "200 OK", type = "application/vnd.apple.mpegurl";
      byte[] bytes;
      String segments = "http://127.0.0.3:" + port + "/seg/";
      if (path.equals("/watch")) {
        type = "text/html; charset=utf-8";
        bytes =
            ("<!DOCTYPE html><title>one video, several addresses</title>"
                    + "<video id=v src='/a/playlist.m3u8' playsinline muted></video>"
                    + "<div data-hls-src='http://127.0.0.2:" + port + "/mirror/playlist.m3u8'></div>"
                    + "<div data-hls-src='/other/c.m3u8'></div>"
                    + "<div data-hls-src='http://127.0.0.3:" + port + "/deny/playlist.m3u8'></div>"
                    + "<button onclick='v.play()' style='font-size:40px'>Play fixture</button>")
                .getBytes(StandardCharsets.UTF_8);
      } else if (path.equals("/a/playlist.m3u8") || path.equals("/mirror/playlist.m3u8")) {
        bytes = playlist("playlist.m3u8", segments);
      } else if (path.equals("/other/c.m3u8")) {
        bytes = playlist("disc/c.m3u8", "/other/");
      } else if (path.startsWith("/other/")) {
        type = "video/mp2t";
        bytes = fixture("disc/" + path.substring(7));
      } else if (path.startsWith("/seg/")) {
        type = "video/mp2t";
        bytes = fixture(path.substring(5));
      } else if (path.startsWith("/deny/")) {
        status = "403 Forbidden";
        type = "text/html";
        bytes = "<html><title>Just a moment...</title>challenge-platform</html>".getBytes(StandardCharsets.UTF_8);
      } else {
        status = "404 Not Found";
        bytes = new byte[0];
      }
      client.getOutputStream().write(
          ("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + bytes.length
                  + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
      client.getOutputStream().write(bytes);
    } catch (Exception ignored) {
    }
  }

  @After
  public void stop() throws Exception {
    if (activity != null) app.runOnMainSync(() -> activity.finish());
    // Leave no job behind (a NEEDS_REFRESH job would remain in later tests' download lists).
    var store = com.adownloader.app.jobs.DownloadJobs.get(context).store;
    for (long id : created) {
      store.state(id, com.adownloader.app.jobs.DownloadJobStore.State.CANCELED, "");
      store.cleanup(id);
    }
    store.clearTerminal(com.adownloader.app.jobs.DownloadJobStore.State.CANCELED);
    server.close();
    network.shutdownNow();
    CandidateAccess.clear();
  }

  private MediaDetector detector() throws Exception {
    var f = MainActivity.class.getDeclaredField("browser");
    f.setAccessible(true);
    return ((BrowserSessionManager) f.get(activity)).getDetector();
  }

  private static void log(String label, Object value) {
    String text = String.valueOf(value);
    for (int i = 0; i < text.length(); i += 3000)
      Log.i("CANDIDATE_FACTS", label + "[" + (i / 3000) + "] " + text.substring(i, Math.min(text.length(), i + 3000)));
  }

  private MediaCandidate find(List<MediaCandidate> all, String path) {
    for (MediaCandidate c : all) if (c.getUrl().contains(path)) return c;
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

  @Test
  public void oneVideoAtSeveralAddressesIsOneEntryAndEachAddressShowsItsOwnState() throws Exception {
    activity =
        (MainActivity)
            app.startActivitySync(
                new Intent(context, MainActivity.class)
                    .setData(Uri.parse("http://127.0.0.1:" + port + "/watch"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
    UiDevice device = UiDevice.getInstance(app);
    long end = System.currentTimeMillis() + 75000, tapped = 0;
    MediaCandidate played = null;
    List<MediaCandidate> all = List.of();
    while (System.currentTimeMillis() < end) {
      Thread.sleep(1000);
      all = detector().snapshot();
      played = find(all, "/a/playlist.m3u8");
      if (played != null
          && "ELEMENT_PLAYING".equals(played.getMetadata().get("playbackState"))
          && find(all, "/mirror/") != null && find(all, "/other/") != null && find(all, "/deny/") != null) break;
      if (System.currentTimeMillis() - tapped > 10000) {
        var button = device.findObject(By.text("Play fixture"));
        if (button != null) {
          button.click();
          tapped = System.currentTimeMillis();
        }
      }
    }
    JSONArray seen = new JSONArray();
    for (MediaCandidate c : all)
      seen.put(new JSONObject().put("path", URI.create(c.getUrl()).getPath()).put("host", URI.create(c.getUrl()).getHost())
          .put("source", c.getSource()).put("type", c.getType().name())
          .put("playbackState", c.getMetadata().getOrDefault("playbackState", ""))
          .put("evidence", com.adownloader.app.media.CandidateEvidence.of(c).name()));
    log("candidates", seen);
    assertNotNull("the element's own playlist is a candidate: " + seen, played);
    assertEquals("the played address is marked as played: " + seen, "ELEMENT_PLAYING", played.getMetadata().get("playbackState"));
    for (String other : List.of("/mirror/", "/other/", "/deny/")) {
      MediaCandidate c = find(all, other);
      assertNotNull(other + " found: " + seen, c);
      assertNotEquals("an address the element did not play is not marked played", "ELEMENT_PLAYING",
          c.getMetadata().get("playbackState"));
      assertEquals("a data attribute is only a page hint", com.adownloader.app.media.CandidateEvidence.PAGE_HINT,
          com.adownloader.app.media.CandidateEvidence.of(c));
    }

    // The media list checks each playlist and regroups as the checks finish.
    device.findObject(By.res("com.adownloader.app", "media_action")).click();
    List<CandidateGroups.Group> groups = List.of();
    int buttons = -1;
    long until = System.currentTimeMillis() + 45000;
    while (System.currentTimeMillis() < until) {
      Thread.sleep(500);
      groups = CandidateGroups.group(detector().snapshot(), CandidateAccess::get);
      buttons = device.findObjects(By.res("com.adownloader.app", "media_download")).size();
      boolean titled = device.hasObject(By.text("감지된 미디어 2"));
      boolean checked = true;
      for (MediaCandidate c : detector().snapshot())
        if (c.getType() == MediaCandidate.MediaType.HLS
            && CandidateAccess.get(c.getUrl()).state() == CandidateAccess.State.UNCHECKED) checked = false;
      if (checked && groups.size() == 2 && titled) break;
    }
    JSONArray shape = new JSONArray();
    for (CandidateGroups.Group g : groups) {
      JSONArray related = new JSONArray();
      for (CandidateGroups.Member m : g.related())
        related.put(URI.create(m.candidate().getUrl()).getPath() + " " + m.relation() + " " + m.access().state() + " " + m.access().refusal());
      shape.put(new JSONObject().put("primary", URI.create(g.primary().getUrl()).getPath())
          .put("access", g.access().state().name()).put("related", related));
    }
    log("groups", shape + " buttons=" + buttons);
    assertEquals("one entry per video: " + shape, 2, groups.size());
    assertTrue("the list shows one entry per video: " + shape, device.hasObject(By.text("감지된 미디어 2")));
    assertTrue("no more download buttons than videos: " + buttons, buttons >= 1 && buttons <= 2);
    CandidateGroups.Group video = groups.get(0).primary().getUrl().contains("/other/") ? groups.get(1) : groups.get(0);
    assertTrue("the played playlist is the offered entry: " + shape, video.primary().getUrl().contains("/a/playlist.m3u8"));
    Map<String, CandidateGroups.Relation> relations = new HashMap<>();
    for (CandidateGroups.Member m : video.related())
      relations.put(URI.create(m.candidate().getUrl()).getPath(), m.relation());
    assertEquals(CandidateGroups.Relation.SAME_CONTENT, relations.get("/mirror/playlist.m3u8"));
    assertEquals(CandidateGroups.Relation.REFUSED_SEGMENT_HOST, relations.get("/deny/playlist.m3u8"));
    CandidateAccess.Assessment denied = CandidateAccess.get(find(all, "/deny/").getUrl());
    assertEquals(CandidateAccess.State.SERVER_REFUSED, denied.state());
    assertEquals("HTML_CHALLENGE", denied.refusal());
    assertTrue("the refusal is shown in the list", device.hasObject(By.textContains("같은 영상의 다른 주소 1개")));
    device.pressBack();

    // The offered entry downloads; its job records what was known about it.
    MediaCandidate offered = detector().forDownload(video.primary());
    log("offered-metadata", new JSONObject(new TreeMap<>(offered.getMetadata())).toString().replaceAll("https?://[^\"]*", "<url>"));
    assertEquals("ELEMENT_PLAYING", offered.getMetadata().get("playbackState"));
    assertEquals("READABLE", offered.getMetadata().get("accessState"));
    assertEquals("2", offered.getMetadata().get("candidatesOnPage"));
    assertEquals("2", offered.getMetadata().get("relatedCandidates"));
    var job = download(offered);
    try {
      assertEquals("error=" + job.error, com.adownloader.app.jobs.DownloadJobStore.State.COMPLETED, job.state);
    } finally {
      if (job.uri != null && !job.uri.isEmpty()) context.getContentResolver().delete(Uri.parse(job.uri), null, null);
    }

    // The refused address, downloaded anyway, fails as a named server refusal and is not retried.
    int before = requests.size();
    var refusedJob = download(detector().forDownload(find(all, "/deny/")));
    long denyHits;
    synchronized (requests) {
      denyHits = requests.subList(before, requests.size()).stream().filter(r -> r.contains("/deny/")).count();
    }
    JSONObject report = null;
    for (long wait = System.currentTimeMillis() + 10000; report == null && System.currentTimeMillis() < wait; ) {
      report = com.adownloader.app.diagnostics.FailureJournal.get(context).latest(refusedJob.id);
      if (report == null) Thread.sleep(200);
    }
    log("refused-report", report);
    assertNotNull("the refusal is reported", report);
    assertNotEquals(com.adownloader.app.jobs.DownloadJobStore.State.COMPLETED, refusedJob.state);
    assertEquals("ACCESS_BLOCKED", refusedJob.error);
    assertTrue("browser and direct attempt at most, no retry storm: " + denyHits, denyHits <= 2);
    JSONObject failure = report.getJSONObject("failure");
    assertEquals("HTML_CHALLENGE", failure.getString("refusal"));
    JSONObject analysis = report.getJSONObject("analysis");
    assertEquals("SERVER_REFUSED", analysis.getString("failureClass"));
    assertEquals("a refusal is not DRM", "UNKNOWN", analysis.getString("drmStatus"));
    JSONObject media = report.getJSONObject("media");
    assertEquals("SERVER_REFUSED", media.getString("accessState"));
    assertEquals("PAGE_HINT", media.getString("candidateEvidence"));
    assertNotEquals("the refused address itself never played", "ELEMENT_PLAYING", media.optString("playbackState"));
    assertTrue("observation verdict present", report.getJSONObject("observation").has("observationVerdict"));
  }
}
