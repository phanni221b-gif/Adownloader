package com.adownloader.app.download;

import static org.junit.Assert.*;

import com.adownloader.app.MediaCandidate;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.*;

/**
 * Job 206 shape: the playlist is read, its segments are on a host that answers with a 403 challenge
 * page. Every later record of that refusal (the transport summary, the fast-failed segments, the
 * report) must keep what the server sent; the plan is not re-read for a challenge; and a transfer
 * that reuses the preview's playlist says so before its first segment.
 */
public class RefusalRecordTest {
  private ServerSocket server;
  private Thread thread;
  private final AtomicInteger segmentHits = new AtomicInteger();

  @Before
  public void start() throws Exception {
    server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
    thread =
        new Thread(
            () -> {
              while (!server.isClosed())
                try (Socket socket = server.accept()) {
                  BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
                  String path = in.readLine().split(" ")[1];
                  String line;
                  while ((line = in.readLine()) != null && !line.isEmpty()) {}
                  String status = "200 OK", type = "application/vnd.apple.mpegurl", body;
                  if (path.endsWith(".m3u8")) {
                    StringBuilder b = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:4\n");
                    for (int i = 0; i < 4; i++) b.append("#EXTINF:4,\nseg").append(i).append(".ts\n");
                    body = b.append("#EXT-X-ENDLIST\n").toString();
                  } else {
                    segmentHits.incrementAndGet();
                    status = "403 Forbidden";
                    type = "text/html";
                    body = "<html><title>Just a moment...</title>challenge</html>";
                  }
                  byte[] out = body.getBytes(StandardCharsets.UTF_8);
                  socket.getOutputStream().write(
                      ("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + out.length
                              + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                  socket.getOutputStream().write(out);
                } catch (Exception stopped) {
                  if (!server.isClosed()) throw new RuntimeException(stopped);
                }
            });
    thread.start();
    HttpConnections.installBrowser(url -> (HttpURLConnection) url.openConnection());
  }

  @After
  public void stop() throws Exception {
    HttpConnections.installBrowser(null);
    server.close();
    thread.join(2000);
  }

  @SuppressWarnings("unchecked")
  @Test
  public void aChallengeKeepsItsKindThroughEveryLaterRecordAndTheReport() throws Exception {
    String url = "http://127.0.0.1:" + server.getLocalPort() + "/v/index.m3u8";
    var session = new FailureDiagnostics.Session(206, "HLS", url, "http://page.test/w", Map.of("detectionSource", "dom-media"));
    DownloadError last = null;
    try (var scope = FailureDiagnostics.activate(session);
        HttpSource source = new HttpSource(url, Map.of(), new TransferControl())) {
      MediaProbeResult plan = MediaProbeService.shared().preview(url, MediaCandidate.MediaType.HLS, Map.of());
      source.registerTracks(plan.tracks());
      for (ManifestParser.Part part : plan.tracks().get(0).parts)
        try {
          source.release(source.open(part.url, 0, -1));
        } catch (DownloadError refused) {
          last = refused;
        }
    }
    assertNotNull(last);
    assertEquals("a fast-failed segment still carries the challenge", "challenge", last.diagnostic.body);
    assertEquals("browser + direct attempt of the first segment only", 2, segmentHits.get());
    assertFalse("a challenge is not answered by re-reading the playlist", DownloadEngine.refreshHelps(last));
    DownloadError plain = new DownloadError(DownloadError.Category.ACCESS_BLOCKED);
    assertTrue("a plain refusal may be an expired address", DownloadEngine.refreshHelps(plain));

    Map<String, Object> report = session.report(last, last.category, "DOWNLOAD_FAILURE");
    Map<String, Object> failure = (Map<String, Object>) report.get("failure");
    assertEquals("HTML_CHALLENGE", failure.get("refusal"));
    Map<String, Object> analysis = (Map<String, Object>) report.get("analysis");
    assertEquals("HTML_CHALLENGE", analysis.get("serverRefusal"));
    assertEquals("SERVER_REFUSED", analysis.get("failureClass"));
    assertEquals("a refusal before any DRM evidence is not DRM", "CLEAR", analysis.get("drmStatus"));
    for (Object e : (List<Object>) report.get("eventHistory")) {
      Map<String, Object> event = (Map<String, Object>) e;
      if (event.get("status") instanceof Number s && s.intValue() == 403)
        assertEquals("no 403 record of this host reports an UNKNOWN body: " + event, "HTML_CHALLENGE", event.get("body"));
    }
  }

  @SuppressWarnings("unchecked")
  @Test
  public void aTransferReusingThePreviewRecordsThePlaylistBeforeItsSegments() throws Exception {
    String url = "http://127.0.0.1:" + server.getLocalPort() + "/reuse/index.m3u8";
    MediaProbeService.shared().preview(url, MediaCandidate.MediaType.HLS, Map.of());
    var session = new FailureDiagnostics.Session(205, "HLS", url, "", Map.of());
    try (var scope = FailureDiagnostics.activate(session);
        HttpSource source = new HttpSource(url, Map.of(), new TransferControl())) {
      MediaProbeService.shared().forTransfer(source, url, MediaCandidate.MediaType.HLS, Map.of(), new TransferControl());
      FailureDiagnostics.event(Map.of("action", "PHASE", "stage", "VIDEO_SEGMENT", "segmentIndex", 0));
    }
    List<Object> events = (List<Object>) session.report(null, DownloadError.Category.UNKNOWN, "DOWNLOAD_FAILURE").get("eventHistory");
    int reused = -1, segment = -1;
    for (int i = 0; i < events.size(); i++) {
      Map<String, Object> e = (Map<String, Object>) events.get(i);
      if ("MANIFEST_REUSED".equals(e.get("action"))) {
        reused = i;
        assertEquals(4L, ((Map<String, Object>) e.get("manifest")).get("segmentCount"));
      }
      if ("VIDEO_SEGMENT".equals(e.get("stage")) && segment < 0) segment = i;
    }
    assertTrue("reuse recorded: " + events, reused >= 0);
    assertTrue("the playlist comes before the segments", reused < segment);
  }

  @Test
  public void failureClassesAreKeptApart() {
    assertEquals("DRM_PROTECTED", FailureDiagnostics.Session.failureClass("DRM", Map.of("drmStatus", "UNKNOWN")));
    assertEquals("DRM_PROTECTED", FailureDiagnostics.Session.failureClass("ACCESS_BLOCKED", Map.of("drmStatus", "DRM")));
    assertEquals("SERVER_REFUSED", FailureDiagnostics.Session.failureClass("ACCESS_BLOCKED", Map.of("drmStatus", "UNKNOWN")));
    assertEquals("NETWORK", FailureDiagnostics.Session.failureClass("NETWORK", Map.of()));
    assertEquals("UNSUPPORTED_CONTENT", FailureDiagnostics.Session.failureClass("LIVE_UNSUPPORTED", Map.of()));
    assertEquals("APP_ERROR", FailureDiagnostics.Session.failureClass("UNKNOWN", Map.of()));
  }

  @Test
  public void observationVerdictSeparatesNotRunningFromNothingToObserve() {
    ObservationHealth.reset();
    try {
      assertEquals("NOT_RUNNING", ObservationHealth.snapshot().get("observationVerdict"));
      ObservationHealth.install(ObservationHealth.Install.INSTALLED);
      ObservationHealth.count("backgroundMessages");
      ObservationHealth.count("candidateMessages");
      assertEquals("ran, but nothing played", "NO_PLAYBACK_SEEN", ObservationHealth.snapshot().get("observationVerdict"));
      ObservationHealth.count("elementPlayingReports");
      assertEquals("PLAYBACK_REQUESTS_INVISIBLE", ObservationHealth.snapshot().get("observationVerdict"));
      ObservationHealth.count("playerMediaSuccess");
      assertEquals("PLAYER_MEDIA_OBSERVED", ObservationHealth.snapshot().get("observationVerdict"));
      Map<String, Object> wrapped = new LinkedHashMap<>();
      wrapped.put("observation", ObservationHealth.snapshot());
      assertEquals("PLAYER_MEDIA_OBSERVED",
          ((Map<?, ?>) FailureDiagnostics.sanitize(wrapped).get("observation")).get("observationVerdict"));
    } finally {
      ObservationHealth.reset();
    }
  }

  @Test
  public void perCandidateFieldsReachTheReport() {
    var s =
        new FailureDiagnostics.Session(
            1, "HLS", "https://cdn.test/a.m3u8", "https://page.test/",
            Map.of("detectionSource", "dom-media", "candidateEvidence", "PAGE_HINT", "playbackState", "NOT_OBSERVED",
                "accessState", "SERVER_REFUSED", "accessRefusal", "HTML_CHALLENGE", "candidatesOnPage", "2",
                "relatedCandidates", "1", "playerPath", "NATIVE_HLS", "domOrigin", "DATA_ATTRIBUTE"));
    Map<?, ?> media = (Map<?, ?>) s.report(null, DownloadError.Category.ACCESS_BLOCKED, "DOWNLOAD_FAILURE").get("media");
    assertEquals("PAGE_HINT", media.get("candidateEvidence"));
    assertEquals("NOT_OBSERVED", media.get("playbackState"));
    assertEquals("SERVER_REFUSED", media.get("accessState"));
    assertEquals("HTML_CHALLENGE", media.get("accessRefusal"));
    assertEquals(2L, media.get("candidatesOnPage"));
    assertEquals(1L, media.get("relatedCandidates"));
    assertEquals("NATIVE_HLS", media.get("playerPath"));
    assertEquals("DATA_ATTRIBUTE", media.get("domOrigin"));
  }
}
