package com.adownloader.app.media;

import static org.junit.Assert.*;

import com.adownloader.app.MediaCandidate;
import java.util.*;
import org.junit.Test;

/**
 * What the media list's rescan and reload rely on: reporting an address again never adds a second
 * candidate, and a reload leaves nothing of the replaced document (candidates, playback marks).
 */
public class MediaDetectorReloadTest {
  private static final String PAGE = "https://page.test/watch";

  @Test
  public void reportingTheSameAddressesAgainAddsNoCandidate() {
    var d = new MediaDetector(null);
    String hls = "https://cdn.test/a/index.m3u8", mp4 = "https://cdn.test/b.mp4";
    d.capture(hls, "application/vnd.apple.mpegurl", "network-response", PAGE, Map.of());
    d.capture(mp4, "video/mp4", "dom-media", PAGE, Map.of());
    d.markPlaying(hls, PAGE);
    for (int rescan = 0; rescan < 3; rescan++) {
      d.capture(hls, "", "dom-media", PAGE, Map.of());
      d.capture(mp4, "", "dom-media", PAGE, Map.of());
      d.capture(hls, "", "performance-resource", PAGE, Map.of());
      d.markPlaying(hls, PAGE);
    }
    List<MediaCandidate> all = d.snapshot();
    assertEquals("one candidate per address: " + all, 2, all.size());
    MediaCandidate played = all.stream().filter(c -> c.getUrl().equals(hls)).findFirst().orElseThrow();
    assertEquals("a page hint does not replace the network evidence", "network-response", played.getSource());
    assertEquals("ELEMENT_PLAYING", played.getMetadata().get("playbackState"));
  }

  @Test
  public void aReloadDropsTheOldDocumentsCandidatesAndPlayback() {
    List<Integer> notified = new ArrayList<>();
    var d = new MediaDetector((c, total) -> notified.add(total));
    d.pageChanged(PAGE);
    String old = "https://cdn.test/v.m3u8?token=1";
    d.capture(old, "application/vnd.apple.mpegurl", "network-response", PAGE, Map.of());
    d.markPlaying(old, PAGE);
    d.reloaded();
    assertTrue("nothing of the old document is listed", d.snapshot().isEmpty());
    assertEquals("the list is told it is empty", Integer.valueOf(0), notified.get(notified.size() - 1));
    assertNull(d.detectionDiagnostics);
    // The reloaded page reports a fresh address; the old one is not carried along.
    String fresh = "https://cdn.test/v.m3u8?token=2";
    d.capture(fresh, "application/vnd.apple.mpegurl", "network-response", PAGE, Map.of());
    assertEquals(1, d.snapshot().size());
    assertEquals(fresh, d.snapshot().get(0).getUrl());
    assertNotEquals(
        "playback seen before the reload is not carried to the new document",
        "ELEMENT_PLAYING",
        d.snapshot().get(0).getMetadata().get("playbackState"));
  }
}
