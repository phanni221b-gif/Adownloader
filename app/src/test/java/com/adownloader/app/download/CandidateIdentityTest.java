package com.adownloader.app.download;

import static org.junit.Assert.*;

import com.adownloader.app.MediaCandidate;
import com.adownloader.app.media.CandidateGroups;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.*;

/**
 * One page, several playlist addresses (field case: jobs 205 and 206 were two download buttons for
 * the same video). A local server plays the part of the sites: two addresses on different hosts
 * serve the same playlist, a third serves a different video, a fourth refuses with a challenge page
 * on the host that serves the first playlist's segments, and one serves a playlist labelled
 * text/html. Candidates are joined only on what the playlists that were actually read say.
 */
public class CandidateIdentityTest {
  private ServerSocket server;
  private Thread thread;
  private int port;
  private final List<String> paths = Collections.synchronizedList(new ArrayList<>());

  private static String playlist(String segmentBase, String prefix, double... durations) {
    StringBuilder b = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n");
    for (int i = 0; i < durations.length; i++)
      b.append("#EXTINF:").append(durations[i]).append(",\n").append(segmentBase).append(prefix).append(i).append(".ts?sig=").append(i * 7).append('\n');
    return b.append("#EXT-X-ENDLIST\n").toString();
  }

  @Before
  public void start() throws Exception {
    CandidateAccess.clear();
    server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
    port = server.getLocalPort();
    thread =
        new Thread(
            () -> {
              while (!server.isClosed())
                try (Socket socket = server.accept()) {
                  BufferedReader in =
                      new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                  String path = in.readLine().split(" ")[1];
                  String line;
                  while ((line = in.readLine()) != null && !line.isEmpty()) {}
                  paths.add(path);
                  String status = "200 OK", type = "application/vnd.apple.mpegurl", body;
                  String segments = "http://localhost:" + port + "/seg/";
                  if (path.startsWith("/a/") || path.startsWith("/mirror/"))
                    // The same video, its playlist served from two addresses (one signed).
                    body = playlist(segments, "part", 4, 4, 2.5);
                  else if (path.startsWith("/other/")) body = playlist(segments, "other", 4, 3);
                  else if (path.startsWith("/html/")) {
                    type = "text/html; charset=utf-8";
                    body = playlist(segments, "part", 4, 4, 2.5);
                  } else if (path.startsWith("/master/low")) body = playlist(segments, "low", 4, 4, 2.5);
                  else if (path.startsWith("/master/"))
                    body =
                        "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360\nhttp://127.0.0.1:"
                            + port + "/a/index.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=300000,RESOLUTION=320x180\nlow.m3u8\n";
                  else if (path.startsWith("/drm/"))
                    body =
                        "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://k\",KEYFORMAT=\"com.apple.streamingkeydelivery\"\n#EXTINF:4,\ns0.ts\n#EXTINF:4,\ns1.ts\n#EXT-X-ENDLIST\n";
                  else {
                    status = "403 Forbidden";
                    type = "text/html";
                    body = "<html><title>Just a moment...</title>challenge-platform</html>";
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
  }

  @After
  public void stop() throws Exception {
    server.close();
    thread.join(2000);
    CandidateAccess.clear();
  }

  private MediaCandidate hls(String url, String source) {
    return new MediaCandidate(
        url, MediaCandidate.MediaType.HLS, source, "http://page.test/watch/1", Map.of(), 1, Map.of());
  }

  private void check(MediaCandidate c) {
    try {
      MediaProbeService.shared().preview(c);
    } catch (Exception refusedOrUnsupported) {
      // Recorded in CandidateAccess, which is what is asserted.
    }
  }

  @Test
  public void theSameVideoAtTwoAddressesIsOneEntryAndADifferentVideoStaysSeparate() {
    MediaCandidate a = hls("http://127.0.0.1:" + port + "/a/index.m3u8", "dom-media");
    MediaCandidate mirror = hls("http://localhost:" + port + "/mirror/v.m3u8?token=x", "dom-media");
    MediaCandidate other = hls("http://127.0.0.1:" + port + "/other/index.m3u8", "dom-media");
    for (MediaCandidate c : List.of(a, mirror, other)) check(c);
    assertEquals(CandidateAccess.State.READABLE, CandidateAccess.get(a.getUrl()).state());
    var groups = CandidateGroups.group(List.of(a, mirror, other), CandidateAccess::get);
    assertEquals("same segments on two hosts = one entry; another video = its own entry", 2, groups.size());
    assertEquals(1, groups.get(0).related().size());
    assertEquals(CandidateGroups.Relation.SAME_CONTENT, groups.get(0).related().get(0).relation());
    assertTrue(groups.get(1).related().isEmpty());
  }

  @Test
  public void unreadAddressesAreNeverJoinedBecauseOfTheirPageOrPath() {
    // Same page, same file path on two hosts, nothing read yet: not proven the same media.
    MediaCandidate a = hls("http://127.0.0.1:" + port + "/a/index.m3u8", "dom-media");
    MediaCandidate b = hls("http://localhost:" + port + "/a/index.m3u8", "dom-media");
    assertEquals(2, CandidateGroups.group(List.of(a, b), CandidateAccess::get).size());
  }

  @Test
  public void aRefusedAddressOnTheSegmentHostIsShownUnderTheReadableEntryWithItsRefusal() {
    MediaCandidate readable = hls("http://127.0.0.1:" + port + "/a/index.m3u8", "dom-media");
    MediaCandidate refused = hls("http://localhost:" + port + "/deny/index.m3u8", "dom-media");
    check(readable);
    check(refused);
    CandidateAccess.Assessment denied = CandidateAccess.get(refused.getUrl());
    assertEquals(CandidateAccess.State.SERVER_REFUSED, denied.state());
    assertEquals("the refusal kind is what the server sent, not DRM", "HTML_CHALLENGE", denied.refusal());
    var groups = CandidateGroups.group(List.of(refused, readable), CandidateAccess::get);
    assertEquals("no second download button for the refused address", 1, groups.size());
    assertEquals("the readable playlist is the entry offered", readable.getUrl(), groups.get(0).primary().getUrl());
    assertEquals(CandidateGroups.Relation.REFUSED_SEGMENT_HOST, groups.get(0).related().get(0).relation());
    assertEquals(CandidateAccess.State.SERVER_REFUSED, groups.get(0).related().get(0).access().state());
  }

  @Test
  public void aRefusedAddressThatTwoDifferentVideosCouldBelongToStaysOnItsOwn() {
    MediaCandidate a = hls("http://127.0.0.1:" + port + "/a/index.m3u8", "dom-media");
    MediaCandidate other = hls("http://127.0.0.1:" + port + "/other/index.m3u8", "dom-media");
    MediaCandidate refused = hls("http://localhost:" + port + "/deny/index.m3u8", "dom-media");
    for (MediaCandidate c : List.of(a, other, refused)) check(c);
    var groups = CandidateGroups.group(List.of(a, other, refused), CandidateAccess::get);
    assertEquals("two different videos are never joined through a refused address", 3, groups.size());
  }

  @Test
  public void aVariantListedByAMasterIsARenditionOfIt() {
    MediaCandidate master = hls("http://127.0.0.1:" + port + "/master/index.m3u8", "network-response");
    MediaCandidate low = hls("http://127.0.0.1:" + port + "/master/low.m3u8", "performance-resource");
    MediaCandidate best = hls("http://127.0.0.1:" + port + "/a/index.m3u8", "dom-media");
    for (MediaCandidate c : List.of(master, low, best)) check(c);
    var groups = CandidateGroups.group(List.of(low, best, master), CandidateAccess::get);
    assertEquals(1, groups.size());
    assertEquals("the master (strongest evidence) is the entry", master.getUrl(), groups.get(0).primary().getUrl());
  }

  @Test
  public void aPlaylistLabelledTextHtmlIsReadAsTheSameVideo() {
    MediaCandidate labelled = hls("http://127.0.0.1:" + port + "/html/index.m3u8", "network-response");
    MediaCandidate a = hls("http://localhost:" + port + "/a/index.m3u8", "dom-media");
    check(labelled);
    check(a);
    assertEquals("a playlist body is a playlist whatever its label", CandidateAccess.State.READABLE,
        CandidateAccess.get(labelled.getUrl()).state());
    assertEquals(1, CandidateGroups.group(List.of(labelled, a), CandidateAccess::get).size());
  }

  @Test
  public void drmIsReadFromThePlaylistNotFromAStatus() {
    MediaCandidate drm = hls("http://127.0.0.1:" + port + "/drm/index.m3u8", "dom-media");
    MediaCandidate refused = hls("http://localhost:" + port + "/deny/x.m3u8", "dom-media");
    check(drm);
    check(refused);
    assertEquals(CandidateAccess.State.DRM_PROTECTED, CandidateAccess.get(drm.getUrl()).state());
    assertEquals("a 403 challenge is a refusal, never DRM", CandidateAccess.State.SERVER_REFUSED,
        CandidateAccess.get(refused.getUrl()).state());
  }

  @Test
  public void segmentListKeyIgnoresHostAndSignatureButNotTheEncoding() {
    String one = playlist("https://cdn-a.test/x/", "seg", 4, 4, 2);
    String two = playlist("https://cdn-b.test/y/z/", "seg", 4, 4, 2);
    assertEquals(ContentIdentity.hlsKey(one), ContentIdentity.hlsKey(two));
    assertNotEquals(ContentIdentity.hlsKey(one), ContentIdentity.hlsKey(playlist("https://cdn-a.test/x/", "seg", 4, 4, 3)));
    assertNotEquals(ContentIdentity.hlsKey(one), ContentIdentity.hlsKey(playlist("https://cdn-a.test/x/", "alt", 4, 4, 2)));
    assertEquals("one segment is too little to call two videos the same", "",
        ContentIdentity.hlsKey("#EXTM3U\n#EXTINF:4,\na.ts\n#EXT-X-ENDLIST\n"));
  }
}
