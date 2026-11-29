package com.adownloader.app;

import static org.junit.Assert.*;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.adownloader.app.browser.BrowserSessionManager;
import com.adownloader.app.download.MediaNetworkSession;
import com.adownloader.app.playback.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;

/**
 * Characterizes the path a page takes when it sets an HLS playlist directly as the video source
 * (the "dom-media" candidate in the field reports): GeckoView plays it with its built-in HLS player.
 * The local server records what that player actually sends, and the test records what the
 * extension (webRequest, manifest capture, playback diagnostic) could see of it. The facts are
 * logged under NATIVE_HLS_FACTS for the CI log. The segment host refuses a request that carries the
 * page as Referer (as in field report F-b8544281) while it serves the player, and the detected
 * candidate must then download completely.
 */
@RunWith(AndroidJUnit4.class)
public class NativeHlsObservationTest {
  private final Instrumentation app = InstrumentationRegistry.getInstrumentation();
  private final Context context = app.getTargetContext();
  private ServerSocket server;
  private ExecutorService network;
  private MainActivity activity;
  private int port;
  private final List<JSONObject> requests = Collections.synchronizedList(new ArrayList<>());

  @Before
  public void start() throws Exception {
    app.getUiAutomation()
        .executeShellCommand("pm grant com.adownloader.app android.permission.POST_NOTIFICATIONS")
        .close();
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
      String path = first.split(" ")[1];
      Map<String, String> h = new TreeMap<>();
      String line;
      while ((line = in.readLine()) != null && !line.isEmpty()) {
        int c = line.indexOf(':');
        if (c > 0) h.put(line.substring(0, c).trim().toLowerCase(Locale.ROOT), line.substring(c + 1).trim());
      }
      JSONObject r = new JSONObject().put("path", path).put("host", h.getOrDefault("host", ""));
      for (String n : List.of("user-agent", "referer", "origin", "accept", "range", "sec-fetch-dest",
          "sec-fetch-mode", "sec-fetch-site", "x-requested-with"))
        if (h.containsKey(n)) r.put(n, h.get(n));
      if (h.containsKey("cookie")) {
        JSONArray names = new JSONArray();
        for (String part : h.get("cookie").split(";")) names.put(part.split("=", 2)[0].trim());
        r.put("cookieNames", names);
      }
      requests.add(r);
      String status = "200 OK", type = "text/html; charset=utf-8", extra = "";
      byte[] bytes;
      if (path.startsWith("/watch")) {
        extra = "Set-Cookie: page=1; Path=/\r\n";
        bytes =
            ("<!DOCTYPE html><title>native hls</title>"
                    + "<video id=v src='/r/playlist.m3u8' playsinline muted></video>"
                    + "<button onclick='v.play()' style='font-size:40px'>Play fixture</button>")
                .getBytes(StandardCharsets.UTF_8);
      } else if (path.startsWith("/r/")) {
        // A same-page address that redirects to a second host, as in the field report.
        status = "302 Found";
        extra = "Location: http://127.0.0.2:" + port + "/cdn/" + path.substring(3) + "\r\n";
        bytes = new byte[0];
      } else if (path.startsWith("/cdn/") && path.contains(".m3u8")) {
        type = "application/vnd.apple.mpegurl";
        extra = "Set-Cookie: cdn=1; Path=/\r\n";
        bytes = fixture(path.substring(5).replaceAll("\\?.*", ""));
      } else if (path.startsWith("/cdn/") && h.containsKey("referer")) {
        // The segment host of field report F-b8544281: the built-in player's requests (no Referer)
        // are served, a request carrying the page as Referer gets a challenge page.
        status = "403 Forbidden";
        bytes = "<html><title>Just a moment...</title>challenge</html>".getBytes(StandardCharsets.UTF_8);
      } else if (path.startsWith("/cdn/")) {
        type = "video/mp2t";
        bytes = fixture(path.substring(5).replaceAll("\\?.*", ""));
      } else {
        status = "404 Not Found";
        bytes = new byte[0];
      }
      client.getOutputStream().write(
          ("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + bytes.length
                  + "\r\n" + extra + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
      client.getOutputStream().write(bytes);
    } catch (Exception ignored) {
    }
  }

  @After
  public void stop() throws Exception {
    PlaybackDiagnostics.discard();
    if (activity != null) app.runOnMainSync(() -> activity.finish());
    server.close();
    network.shutdownNow();
  }

  private BrowserSessionManager browser() throws Exception {
    var f = MainActivity.class.getDeclaredField("browser");
    f.setAccessible(true);
    return (BrowserSessionManager) f.get(activity);
  }

  private long hits(String needle) {
    synchronized (requests) {
      return requests.stream().filter(r -> r.optString("path").contains(needle)).count();
    }
  }

  private static void log(String label, String text) {
    for (int i = 0; i < text.length(); i += 3000)
      Log.i("NATIVE_HLS_FACTS", label + "[" + (i / 3000) + "] " + text.substring(i, Math.min(text.length(), i + 3000)));
  }

  @SuppressWarnings("unchecked")
  @Test
  public void directHlsVideoSourceIsCharacterizedAndReported() throws Exception {
    PlaybackDiagnostics.Session session = PlaybackDiagnostics.start();
    activity =
        (MainActivity)
            app.startActivitySync(
                new Intent(context, MainActivity.class)
                    .setData(Uri.parse("http://127.0.0.1:" + port + "/watch"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
    long end = System.currentTimeMillis() + 75000, tapped = 0;
    Map<String, Object> report = Map.of();
    boolean progressed = false;
    while (System.currentTimeMillis() < end && !(progressed && hits(".ts") >= 2)) {
      Thread.sleep(1000);
      if (!progressed && System.currentTimeMillis() - tapped > 10000) {
        var button =
            androidx.test.uiautomator.UiDevice.getInstance(app)
                .findObject(androidx.test.uiautomator.By.text("Play fixture"));
        if (button != null) {
          button.click();
          tapped = System.currentTimeMillis();
        }
      }
      report = session.report(null);
      for (Object e : (List<Object>) ((Map<String, Object>) report.get("playback")).get("elements"))
        if (((Number) ((Map<String, Object>) e).get("progressSeconds")).doubleValue() > 0) progressed = true;
    }
    Thread.sleep(3000);
    report = session.report(null);
    JSONArray seen;
    synchronized (requests) {
      seen = new JSONArray(requests);
    }
    log("server", seen.toString());
    log("diagnostic", Json.write(report));
    var provider = MediaNetworkSession.provider();
    log("capture", String.valueOf(provider == null ? "no-provider" : provider.captureDiagnostics()));
    JSONArray candidates = new JSONArray();
    for (MediaCandidate c : browser().getDetector().snapshot())
      candidates.put(new JSONObject().put("source", c.getSource()).put("type", c.getType().name())
          .put("path", URI.create(c.getUrl()).getPath()).put("host", URI.create(c.getUrl()).getHost()));
    log("candidates", candidates.toString());

    // The page's own element is reported as played by the built-in HLS player.
    Map<String, Object> el =
        (Map<String, Object>) ((List<Object>) ((Map<String, Object>) report.get("playback")).get("elements")).get(0);
    assertEquals("the direct playlist source is reported as the built-in HLS path: " + el, "native-hls", el.get("path"));
    assertTrue("the video played in the browser", progressed);
    long playerRefusals;
    synchronized (requests) {
      playerRefusals = requests.stream().filter(r -> r.optString("path").endsWith(".ts") && r.has("referer")).count();
    }
    assertEquals("the built-in player sends no Referer for segments", 0, playerRefusals);

    // The candidate carries the playback path, and its download is fetched the way the player did.
    MediaCandidate hls = null;
    for (MediaCandidate c : browser().getDetector().snapshot())
      if (c.getType() == MediaCandidate.MediaType.HLS && "NATIVE_HLS".equals(c.getMetadata().get("playerPath"))) hls = c;
    assertNotNull("an HLS candidate marked NATIVE_HLS: " + candidates, hls);
    int before = requests.size();
    com.adownloader.app.jobs.DownloadJobs jobs = com.adownloader.app.jobs.DownloadJobs.get(context);
    CountDownLatch ready = new CountDownLatch(1);
    jobs.whenReady(ready::countDown);
    assertTrue(ready.await(15, TimeUnit.SECONDS));
    java.util.concurrent.atomic.AtomicLong id = new java.util.concurrent.atomic.AtomicLong(-1);
    CountDownLatch saved = new CountDownLatch(1);
    jobs.enqueue(hls, v -> { id.set(v); saved.countDown(); });
    assertTrue(saved.await(15, TimeUnit.SECONDS));
    long until = System.currentTimeMillis() + 60000;
    com.adownloader.app.jobs.DownloadJobStore.Job job = null;
    while (System.currentTimeMillis() < until) {
      job = jobs.store.get(id.get());
      if (job.state == com.adownloader.app.jobs.DownloadJobStore.State.COMPLETED
          || job.state == com.adownloader.app.jobs.DownloadJobStore.State.FAILED
          || job.state == com.adownloader.app.jobs.DownloadJobStore.State.NEEDS_REFRESH) break;
      Thread.sleep(200);
    }
    JSONArray downloader;
    synchronized (requests) {
      downloader = new JSONArray(requests.subList(before, requests.size()));
    }
    log("download", downloader.toString());
    try {
      assertEquals("error=" + job.error + " requests=" + downloader, com.adownloader.app.jobs.DownloadJobStore.State.COMPLETED, job.state);
      for (int i = 0; i < downloader.length(); i++)
        assertFalse("no download request carries a Referer: " + downloader.get(i), downloader.getJSONObject(i).has("referer"));
    } finally {
      if (job != null && job.uri != null && !job.uri.isEmpty())
        context.getContentResolver().delete(Uri.parse(job.uri), null, null);
    }
  }
}