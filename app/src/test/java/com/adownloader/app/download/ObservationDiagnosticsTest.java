package com.adownloader.app.download;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;
import org.junit.*;

/** The new report fields say what the evidence supports and nothing more. */
public class ObservationDiagnosticsTest {
  AtomicLong now = new AtomicLong(100000);
  ManifestResponseCache cache = new ManifestResponseCache(now::get);
  String page = "https://page.test/a", url = "https://cdn.test/movie/master.m3u8?token=PRIVATE";
  byte[] body = "#EXTM3U\n#EXTINF:1,\npart.ts\n#EXT-X-ENDLIST\n".getBytes(StandardCharsets.UTF_8);

  @After
  public void reset() {
    ObservationHealth.reset();
  }

  private String miss() {
    return String.valueOf(cache.metrics().get("lastMiss"));
  }

  @Test
  public void cacheMissStatesWhyNothingWasFound() throws Exception {
    assertNull(cache.get(url, page, 3, 0, new TransferControl()));
    assertEquals("PAGE_NOT_BOUND", miss());
    cache.page(3, page);
    assertNull(cache.get(url, page, 3, 0, new TransferControl()));
    assertEquals("no player response was ever captured", "NO_CAPTURE_STARTED", miss());
    var o = new MediaNetworkSession.Observation(url, page, 0, 200, now.get(), Map.of(), List.of(), 3);
    assertTrue(cache.begin("response-1", o, Map.of("content-type", "application/vnd.apple.mpegurl"), List.of()));
    assertTrue(cache.chunk("response-1", 3, 0, body));
    assertTrue(cache.end("response-1", 3, 1, body.length));
    assertNull(cache.get("https://cdn.test/other.m3u8", page, 3, 0, new TransferControl()));
    assertEquals("DIFFERENT_URL", miss());
    assertNull(cache.get(url, page, 3, 5, new TransferControl()));
    assertEquals("DIFFERENT_FRAME", miss());
    now.addAndGet(ManifestResponseCache.TTL + 1);
    assertNull(cache.get(url, page, 3, 0, new TransferControl()));
    assertEquals("EXPIRED", miss());
    assertNull(cache.get(url, "https://page.test/b", 3, 0, new TransferControl()));
    assertEquals("PAGE_CHANGED", miss());
    assertEquals(1L, cache.metrics().get("expired"));
  }

  private Map<String, Object> failRoot403(boolean challenge) {
    var s = new FailureDiagnostics.Session(9, "HLS", "https://page.test/v.m3u8", "https://page.test/w", Map.of("detectionSource", "dom-media"));
    s.phase(FailureDiagnostics.Stage.ROOT_MANIFEST);
    Map<String, Object> e = new LinkedHashMap<>();
    e.put("stage", "ROOT_MANIFEST");
    e.put("host", "cdn.test");
    e.put("transport", "native");
    e.put("requestType", "native-http");
    e.put("status", 403);
    e.put("redirects", 1);
    e.put("body", challenge ? "HTML_CHALLENGE" : "UNKNOWN");
    e.put("cookiePresent", false);
    e.put("action", "NATIVE_INITIAL");
    s.event(e);
    return s.report(null, DownloadError.Category.ACCESS_BLOCKED, "ACCESS_BLOCKED");
  }

  @SuppressWarnings("unchecked")
  @Test
  public void aRefusedRootIsNotCalledDrmAndTheRefusalIsNamed() {
    Map<String, Object> plain = failRoot403(false);
    Map<String, Object> a = (Map<String, Object>) plain.get("analysis");
    assertEquals("a 403 before any playlist was read says nothing about DRM", "UNKNOWN", a.get("drmStatus"));
    assertEquals("HTTP_403", a.get("serverRefusal"));
    assertEquals(true, a.get("redirectedToOtherHost"));
    assertEquals(false, a.get("cookieSentToFailedHost"));
    assertEquals("NOT_OBSERVED", a.get("playerOnFailedHost"));
    assertEquals("HTML_CHALLENGE", ((Map<String, Object>) failRoot403(true).get("analysis")).get("serverRefusal"));
    Map<String, Object> timings = (Map<String, Object>) plain.get("stageTimings");
    assertTrue(timings.containsKey("ROOT_MANIFEST"));
  }

  @SuppressWarnings("unchecked")
  @Test
  public void observationHealthSurvivesSanitizingAndCarriesNoFreeText() {
    ObservationHealth.install(ObservationHealth.Install.INSTALLED);
    ObservationHealth.delegateRegistered(true);
    ObservationHealth.count("backgroundMessages");
    ObservationHealth.count("pageBindings");
    ObservationHealth.count("unattributedMessages");
    ObservationHealth.count("not-a-counter https://x.test/?token=SECRET");
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("observation", ObservationHealth.snapshot());
    Map<String, Object> o = (Map<String, Object>) FailureDiagnostics.sanitize(report).get("observation");
    assertEquals("INSTALLED", o.get("extensionState"));
    assertEquals(true, o.get("messageDelegateRegistered"));
    assertEquals(1L, ((Number) o.get("backgroundMessages")).longValue());
    assertEquals(1L, ((Number) o.get("unattributedMessages")).longValue());
    assertEquals(0L, ((Number) o.get("captureStartMessages")).longValue());
    assertFalse(new JSONObject(o).toString().contains("SECRET"));
    Map<String, Object> planted = new LinkedHashMap<>();
    planted.put("observation", Map.of("extensionState", "https://x.test/?token=SECRET"));
    assertEquals("UNKNOWN", ((Map<String, Object>) FailureDiagnostics.sanitize(planted).get("observation")).get("extensionState"));
  }
}
