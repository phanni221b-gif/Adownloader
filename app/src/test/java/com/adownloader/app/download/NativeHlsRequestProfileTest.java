package com.adownloader.app.download;

import static org.junit.Assert.*;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.*;

/**
 * A playlist set directly as the video source is fetched by GeckoView's built-in HLS player with
 * no Referer (measured on real GeckoView in NativeHlsObservationTest). This server accepts exactly
 * those requests and refuses a request that carries another site's page as Referer, which is the
 * difference between the field reports' working playback and failing download. The download must
 * send what the player sent, and only for that playback path.
 */
public class NativeHlsRequestProfileTest {
  private ServerSocket server;
  private Thread thread;
  private final List<String> referers = Collections.synchronizedList(new ArrayList<>());

  @Before
  public void start() throws Exception {
    server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
    thread =
        new Thread(
            () -> {
              while (!server.isClosed())
                try (Socket socket = server.accept()) {
                  BufferedReader in =
                      new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                  String path = in.readLine().split(" ")[1];
                  String line, referer = "";
                  while ((line = in.readLine()) != null && !line.isEmpty())
                    if (line.toLowerCase(Locale.ROOT).startsWith("referer:")) referer = line.substring(8).trim();
                  referers.add(referer);
                  String status = "200 OK", type;
                  byte[] body;
                  if (!referer.isEmpty()) {
                    status = "403 Forbidden";
                    type = "text/html";
                    body = "<html><title>Just a moment...</title>challenge</html>".getBytes(StandardCharsets.UTF_8);
                  } else if (path.endsWith(".m3u8")) {
                    type = "application/vnd.apple.mpegurl";
                    body = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\nseg0.ts\n#EXT-X-ENDLIST\n".getBytes(StandardCharsets.UTF_8);
                  } else {
                    type = "video/mp2t";
                    body = new byte[188 * 3];
                    for (int i = 0; i < 3; i++) body[i * 188] = 0x47;
                  }
                  socket.getOutputStream().write(
                      ("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                              + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                  socket.getOutputStream().write(body);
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

  private String base() {
    return "http://127.0.0.1:" + server.getLocalPort() + "/cdn/";
  }

  @Test
  public void aPagePlayedByTheBuiltInHlsPlayerIsFetchedTheWayThatPlayerFetchesIt() throws Exception {
    Map<String, String> captured = Map.of("Referer", "http://mirror.page.test/");
    try (HttpSource source =
        new HttpSource(base() + "index.m3u8", captured, new TransferControl())
            .pageContext("http://mirror.page.test/watch/1")
            .playerPath("NATIVE_HLS")) {
      HttpSource.Document playlist = source.document(base() + "index.m3u8");
      assertTrue(playlist.text.startsWith("#EXTM3U"));
      source.release(source.open(base() + "seg0.ts", 0, -1));
    }
    assertFalse(referers.isEmpty());
    for (String r : referers) assertEquals("no Referer on any request, as the player sent", "", r);
  }

  @Test
  public void aPreviewedPlaylistIsReusedByTheTransferWithoutASecondRequest() throws Exception {
    String url = base() + "once.m3u8";
    MediaProbeResult preview =
        MediaProbeService.shared().preview(url, com.adownloader.app.MediaCandidate.MediaType.HLS, Collections.emptyMap());
    assertFalse(preview.tracks().isEmpty());
    int afterPreview = referers.size();
    try (HttpSource source = new HttpSource(url, Collections.emptyMap(), new TransferControl())) {
      MediaProbeService.shared()
          .forTransfer(source, url, com.adownloader.app.MediaCandidate.MediaType.HLS, Collections.emptyMap(), new TransferControl());
    }
    assertEquals("the transfer reuses the previewed playlist (one-time manifests)", afterPreview, referers.size());
  }

  @Test
  public void otherPlaybackPathsKeepThePageReferer() throws Exception {
    try (HttpSource source =
        new HttpSource(base() + "index.m3u8", Map.of(), new TransferControl())
            .pageContext("http://mirror.page.test/watch/1")) {
      DownloadError refused = assertThrows(DownloadError.class, () -> source.document(base() + "index.m3u8"));
      assertEquals(DownloadError.Category.ACCESS_BLOCKED, refused.category);
    }
    assertTrue(referers.contains("http://mirror.page.test/"));
  }
}
