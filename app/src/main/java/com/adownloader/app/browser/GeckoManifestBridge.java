package com.adownloader.app.browser;

import android.os.*;
import com.adownloader.app.download.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;
import org.mozilla.geckoview.*;

/** Frame-bound, recent-success-only manifest bridge. Never transports video segments. */
public final class GeckoManifestBridge implements MediaNetworkSession.Provider, AutoCloseable {
  private final Handler main = new Handler(Looper.getMainLooper());
  private final BrowserSessionManager browser;
  private final Map<String, WebExtension.Port> ports = new LinkedHashMap<>();

  private record Bound(MediaNetworkSession.Observation observation, int tabId) {}

  private final Map<String, Bound> observations = new LinkedHashMap<>();

  private static final class Pending {
    final WebExtension.Port port;
    final FailureDiagnostics.Session diagnostic = FailureDiagnostics.current();
    final CompletableFuture<MediaNetworkSession.Bootstrap> future = new CompletableFuture<>();
    final ByteArrayOutputStream body = new ByteArrayOutputStream();
    // A segment fetch carries a whole media segment, so its body bound is larger than a manifest's.
    final boolean segment;
    final int limit;
    String url = "";
    int status;
    Map<String, String> metadata = new LinkedHashMap<>();

    Pending(WebExtension.Port port) {
      this(port, false);
    }

    Pending(WebExtension.Port port, boolean segment) {
      this.port = port;
      this.segment = segment;
      this.limit = segment ? SEGMENT_BODY_LIMIT : 8388608;
    }
  }

  public static final int SEGMENT_BODY_LIMIT = 48 * 1024 * 1024;
  private static final int SEGMENT_CONCURRENCY = 4;
  private final Map<String, Pending> pending = new LinkedHashMap<>();
  private final ManifestResponseCache captures = new ManifestResponseCache();
  private boolean closed;

  public GeckoManifestBridge(BrowserSessionManager browser) {
    this.browser = browser;
    MediaNetworkSession.install(this);
  }

  private static String key(String url, String page) {
    return page + "\n" + url;
  }

  public synchronized void observe(JSONObject j) {
    if (closed) return;
    int tab = j.optInt("tabId", -1);
    if (j.optString("kind").equals("manifest-invalidate")) {
      discardTab(tab);
      return;
    }
    if (j.optString("kind").equals("page-meta")) {
      captures.page(tab, j.optString("pageUrl"));
      String page = j.optString("pageUrl");
      observations
          .entrySet()
          .removeIf(
              e -> e.getValue().tabId == tab && !e.getValue().observation.page().equals(page));
      return;
    }
    if (!j.optBoolean("mediaSuccess")) return;
    String url = j.optString("url"), page = j.optString("pageUrl");
    int status = j.optInt("geckoStatus");
    if (tab < 0
        || MediaHeaders.origin(url).isEmpty()
        || MediaHeaders.origin(page).isEmpty()
        || status < 200
        || status >= 300) return;
    // The player fetched this media successfully; record the host outcome (host + status only) so a
    // later failed download can tell "the player succeeds here" from "the player is blocked here too".
    try {
      MediaNetworkSession.observePlayerRequest(java.net.URI.create(url).getHost(), status);
    } catch (RuntimeException ignored) {
    }
    Map<String, String> headers = new LinkedHashMap<>();
    JSONObject h = j.optJSONObject("headers");
    if (h != null)
      for (Iterator<String> it = h.keys(); it.hasNext(); ) {
        String n = it.next();
        headers.put(n, h.optString(n));
      }
    List<String> names = new ArrayList<>();
    JSONArray ns = j.optJSONArray("headerNames");
    if (ns != null) for (int i = 0; i < Math.min(48, ns.length()); i++) names.add(ns.optString(i));
    var o =
        new MediaNetworkSession.Observation(
            url,
            page,
            j.optLong("frameId"),
            status,
            System.currentTimeMillis(),
            Collections.unmodifiableMap(MediaHeaders.select(headers)),
            MediaHeaders.names(names),
            tab);
    observations.remove(key(url, page) + "|" + tab + ":" + o.frame());
    observations.put(key(url, page) + "|" + tab + ":" + o.frame(), new Bound(o, tab));
    int bytes = 0;
    for (var b : observations.values())
      for (var v : b.observation.headers().values()) bytes += v.length();
    while (observations.size() > 128 || bytes > 524288) {
      Bound old = observations.remove(observations.keySet().iterator().next());
      for (String v : old.observation.headers().values()) bytes -= v.length();
    }
  }

  public synchronized void discardTab(int tab) {
    captures.discard(tab);
    Set<WebExtension.Port> retired = new HashSet<>();
    ports
        .entrySet()
        .removeIf(
            e -> {
              if (e.getKey().startsWith(tab + ":")) {
                retired.add(e.getValue());
                return true;
              }
              return false;
            });
    for (Pending p : pending.values())
      if (retired.contains(p.port))
        p.future.completeExceptionally(new DownloadError(DownloadError.Category.ACCESS_BLOCKED));
    observations.values().removeIf(b -> b.tabId == tab);
  }

  /** Called only for built-in background messages, never page-world content. */
  public synchronized boolean capture(JSONObject j) {
    if (closed) return false;
    String id = j.optString("captureId"), kind = j.optString("kind");
    int tab = j.optInt("tabId", -1);
    try {
      if (kind.equals("manifest-capture-start")) {
        if (!Set.of("media", "xmlhttprequest", "fetch", "other")
            .contains(j.optString("requestType"))) return false;
        Map<String, String> headers =
            bootstrapHeaders(
                j.has("headers")
                    ? new JSONObject().put("requestHeaders", j.getJSONObject("headers"))
                    : j);
        Map<String, String> metadata = new LinkedHashMap<>();
        JSONObject raw = j.optJSONObject("metadata");
        if (raw != null)
          for (String name :
              List.of("content-type", "etag", "last-modified", "request-started-at")) {
            String value = raw.optString(name);
            if (value.length() <= 4096 && !value.contains("\r") && !value.contains("\n"))
              metadata.put(name, value);
          }
        metadata.put("request-type", j.optString("requestType"));
        JSONArray redirects = j.optJSONArray("redirectAliases");
        if (redirects != null) {
          if (redirects.length() > 8) return false;
          for (int i = 0; i < redirects.length(); i++)
            metadata.put("redirect-source-" + i, redirects.optString(i));
        }
        List<String> cookies = new ArrayList<>();
        JSONArray list = j.optJSONArray("cookies");
        if (list != null)
          for (int i = 0; i < Math.min(32, list.length()); i++) {
            String c = list.optString(i);
            if (c.length() <= 4096 && !c.contains("\r") && !c.contains("\n")) cookies.add(c);
          }
        var o =
            new MediaNetworkSession.Observation(
                j.optString("url"),
                j.optString("pageUrl"),
                j.optLong("frameId", -1),
                j.optInt("geckoStatus"),
                j.optLong("observedAt"),
                headers,
                List.of(),
                tab);
        return captures.begin(id, o, metadata, cookies);
      }
      if (kind.equals("manifest-capture-chunk")) {
        String data = j.optString("data");
        return data.length() <= 65536
            && captures.chunk(id, tab, j.optInt("index", -1), Base64.getDecoder().decode(data));
      }
      if (kind.equals("manifest-capture-end"))
        return captures.end(id, tab, j.optInt("chunks", -1), j.optInt("bytes", -1));
      if (kind.equals("manifest-capture-abort")) {
        captures.abort(id, tab);
        return true;
      }
    } catch (Exception rejected) {
      captures.abort(id, tab);
    }
    return false;
  }

  @Override
  public Map<String, Object> captureDiagnostics() {
    return captures.metrics();
  }

  @Override
  public MediaNetworkSession.Bootstrap captured(
      String url, String page, int tab, long frame, TransferControl control) throws Exception {
    return captures.get(url, page, tab, frame, control);
  }

  public void connect(GeckoSession session, WebExtension.Port port) {
    if (closed
        || port.sender.session != session
        || port.sender.environmentType != WebExtension.MessageSender.ENV_TYPE_CONTENT_SCRIPT
        || browser.detectorFor(session) == null) return;
    port.setDelegate(
        new WebExtension.PortDelegate() {
          @Override
          public void onPortMessage(Object message, WebExtension.Port actual) {
            if (!(message instanceof JSONObject) || actual != port) return;
            receive((JSONObject) message, port, session);
          }

          @Override
          public void onDisconnect(WebExtension.Port actual) {
            synchronized (GeckoManifestBridge.this) {
              ports.values().removeIf(p -> p == actual);
              pending.values().stream().filter(p -> p.port == actual).forEach(p -> disconnected(p));
            }
          }
        });
  }

  private void disconnected(Pending p) {
    if (p.future.isDone()) return;
    if (p.diagnostic != null)
      p.diagnostic.fail(
          new DownloadError(DownloadError.Category.NETWORK),
          DownloadError.Category.NETWORK,
          "BRIDGE_DISCONNECTED");
    p.future.completeExceptionally(new DownloadError(DownloadError.Category.ACCESS_BLOCKED));
  }

  // Appends from different frames are kept apart: a page can have players in several frames.
  private JSONObject frameTag(JSONObject j, WebExtension.Port port) {
    try {
      j.put("frame", Integer.toHexString(System.identityHashCode(port)) + ":");
    } catch (Exception ignored) {
    }
    return j;
  }

  /** Sends one command to every frame of this session that has a bound port. */
  public synchronized int broadcast(GeckoSession session, JSONObject command) {
    if (closed || session == null) return 0;
    int sent = 0;
    for (WebExtension.Port port : new ArrayList<>(new LinkedHashSet<>(ports.values()))) {
      if (port.sender.session != session) continue;
      try {
        port.postMessage(command);
        sent++;
      } catch (Exception gone) {
        ports.values().remove(port);
      }
    }
    return sent;
  }

  /**
   * Asks every frame of this session that has a bound port to report its media again as it is now
   * (see content.js adownloaderRescan). The page, its scripts and its playback are not touched.
   *
   * @return the number of frames asked
   */
  public synchronized int rescan(GeckoSession session) {
    if (closed || session == null) return 0;
    int asked = 0;
    for (WebExtension.Port port : new ArrayList<>(ports.values())) {
      if (port.sender.session != session) continue;
      try {
        port.postMessage(new JSONObject().put("kind", "rescan"));
        asked++;
      } catch (Exception gone) {
        ports.values().remove(port);
      }
    }
    ObservationHealth.count("rescanRequests");
    return asked;
  }

  private synchronized void receive(JSONObject j, WebExtension.Port port, GeckoSession session) {
    if (closed) return;
    String kind = j.optString("kind");
    if (kind.equals("rescan-done")) {
      // Counted only when the frame's content script actually re-reported its media.
      if (j.optBoolean("ran")) ObservationHealth.count("rescanReplies");
      return;
    }
    if (kind.equals("frame-bind")) {
      ObservationHealth.count("frameBindings");
      int tab = j.optInt("tabId", -1);
      long frame = j.optLong("frameId", -1);
      if (tab >= 0 && frame >= 0 && browser.detectorFor(session) != null) {
        if (ports.size() >= 64) ports.remove(ports.keySet().iterator().next());
        ports.put(tab + ":" + frame, port);
      }
      return;
    }
    if (kind.startsWith("mse-")) {
      com.adownloader.app.capture.MseCapture.receive(session, frameTag(j, port));
      return;
    }
    Pending p = pending.get(j.optString("id"));
    if (p == null || p.port != port || p.future.isDone()) return;
    try {
      switch (kind) {
        case "manifest-start" -> {
          p.url = j.getString("url");
          p.status = j.getInt("status");
          if (MediaHeaders.origin(p.url).isEmpty()) throw new IOException();
          JSONObject m = j.optJSONObject("metadata");
          if (m != null)
            for (String n :
                List.of(
                    "content-type",
                    "content-length",
                    "etag",
                    "last-modified",
                    "content-disposition")) {
              String value = m.optString(n);
              if (value.length() <= 4096 && !value.contains("\r") && !value.contains("\n"))
                p.metadata.put(n, value);
            }
        }
        case "manifest-chunk" -> {
          String raw = j.getString("data");
          if (raw.length() > 90000) throw new IOException();
          byte[] bytes = Base64.getDecoder().decode(raw);
          if (p.body.size() + bytes.length > p.limit) throw new IOException();
          p.body.write(bytes);
        }
        case "manifest-end" -> {
          if (p.status < 200
              || p.status >= 300
              || p.body.size() == 0
              || p.body.size() != j.optLong("bytes", -1)
              || j.optInt("redirects") > 8) throw new IOException();
          Map<String, List<String>> cookies = new LinkedHashMap<>();
          JSONObject c = j.optJSONObject("cookies");
          if (c != null)
            for (Iterator<String> it = c.keys(); it.hasNext() && cookies.size() < 8; ) {
              String url = it.next();
              if (MediaHeaders.origin(url).isEmpty()) continue;
              JSONArray v = c.optJSONArray(url);
              List<String> list = new ArrayList<>();
              if (v != null)
                for (int i = 0; i < Math.min(32, v.length()); i++) {
                  String value = v.optString(i);
                  if (value.length() <= 4096 && !value.contains("\r") && !value.contains("\n"))
                    list.add(value);
                }
              cookies.put(url, list);
            }
          p.future.complete(
              new MediaNetworkSession.Bootstrap(
                  p.url,
                  p.status,
                  j.optInt("redirects"),
                  p.metadata,
                  p.body.toByteArray(),
                  cookies,
                  bootstrapHeaders(j)));
        }
        case "manifest-error" -> {
          // A refused segment fetch keeps the status the page's own request received, so the
          // report shows what the server answered the player-context request.
          if (p.segment && p.status > 0)
            p.future.complete(
                new MediaNetworkSession.Bootstrap(
                    p.url.isEmpty() ? "" : p.url,
                    p.status,
                    0,
                    p.metadata,
                    new byte[0],
                    Map.of(),
                    Map.of()));
          else
            p.future.completeExceptionally(
                new DownloadError(DownloadError.Category.ACCESS_BLOCKED));
        }
      }
    } catch (Exception rejected) {
      p.future.completeExceptionally(new DownloadError(DownloadError.Category.ACCESS_BLOCKED));
    }
  }

  @Override
  public synchronized MediaNetworkSession.Observation latest(String url, String page) {
    Bound b = find(url, page, -1, -1);
    return !closed
            && b != null
            && b.observation.fresh()
            && ports.containsKey(b.tabId + ":" + b.observation.frame())
        ? b.observation
        : null;
  }

  private synchronized Bound find(String url, String page, int tab, long frame) {
    Bound found = null;
    for (var b : observations.values())
      if (b.observation.url().equals(url)
          && b.observation.page().equals(page)
          && (tab < 0 || b.tabId == tab)
          && (frame < 0 || b.observation.frame() == frame)) found = b;
    return found;
  }

  @Override
  public synchronized MediaNetworkSession.Observation latest(
      String url, String page, int tab, long frame) {
    Bound b = find(url, page, tab, frame);
    return !closed
            && b != null
            && b.observation.fresh()
            && ports.containsKey(b.tabId + ":" + b.observation.frame())
        ? b.observation
        : null;
  }

  private static Map<String, String> bootstrapHeaders(JSONObject json) {
    JSONObject raw = json.optJSONObject("requestHeaders");
    Map<String, String> out = new LinkedHashMap<>();
    if (raw != null)
      for (Iterator<String> it = raw.keys(); it.hasNext() && out.size() < 16; ) {
        String key = it.next();
        out.put(key, raw.optString(key));
      }
    return MediaHeaders.select(out);
  }

  @Override
  public MediaNetworkSession.Bootstrap manifest(
      String url, String page, Map<String, String> headers, TransferControl control)
      throws Exception {
    return manifest(url, page, -1, -1, headers, control);
  }

  @Override
  public MediaNetworkSession.Bootstrap manifest(
      String url,
      String page,
      int tab,
      long frame,
      Map<String, String> headers,
      TransferControl control)
      throws Exception {
    final Pending p;
    String id = UUID.randomUUID().toString();
    synchronized (this) {
      Bound b = find(url, page, tab, frame);
      if (latest(url, page, tab, frame) == null
          || b == null
          || pending.values().stream().filter(x -> !x.segment).count() >= 2)
        throw new DownloadError(DownloadError.Category.ACCESS_BLOCKED);
      p = new Pending(ports.get(b.tabId + ":" + b.observation.frame()));
      pending.put(id, p);
    }
    return await(id, p, new JSONObject().put("kind", "fetch-manifest").put("id", id).put("url", url), control, 25);
  }

  /**
   * Fetches one media segment with the page's own fetch, from the frame of the given tab that is
   * playing media from the segment's host (else the candidate's frame). The request then carries
   * exactly the player's context: the frame's origin, its cookies (partitioned as the browser keeps
   * them), Sec-Fetch headers and the browser's own connection. The extension only accepts it while
   * that tab still shows the same page.
   */
  @Override
  public MediaNetworkSession.Bootstrap segment(
      String url, String page, int tab, long frame, TransferControl control) throws Exception {
    final Pending p;
    String id = UUID.randomUUID().toString();
    synchronized (this) {
      if (closed || tab < 0 || page == null) throw new DownloadError(DownloadError.Category.ACCESS_BLOCKED);
      long chosen = playerFrame(url, page, tab, frame);
      WebExtension.Port port = chosen < 0 ? null : ports.get(tab + ":" + chosen);
      if (port == null) throw new DownloadError(DownloadError.Category.ACCESS_BLOCKED);
      // Wait for a free slot rather than refusing: a refusal here would read as a blocked host.
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
      while (pending.values().stream().filter(x -> x.segment).count() >= SEGMENT_CONCURRENCY) {
        control.check();
        if (closed || System.nanoTime() > until)
          throw new DownloadError(DownloadError.Category.ACCESS_BLOCKED);
        wait(200);
      }
      p = new Pending(port, true);
      pending.put(id, p);
    }
    return await(
        id,
        p,
        new JSONObject().put("kind", "fetch-segment").put("id", id).put("url", url).put("page", page),
        control,
        90);
  }

  /** Frame of {@code tab} that most recently loaded media from the same host as {@code url}. */
  private long playerFrame(String url, String page, int tab, long fallback) {
    String host = MediaHeaders.origin(url);
    long best = -1;
    long bestAt = Long.MIN_VALUE;
    for (var b : observations.values()) {
      if (b.tabId != tab || !b.observation.page().equals(page)) continue;
      if (!MediaHeaders.origin(b.observation.url()).equals(host)) continue;
      if (!ports.containsKey(tab + ":" + b.observation.frame())) continue;
      long at = b.observation.at();
      if (at >= bestAt) {
        bestAt = at;
        best = b.observation.frame();
      }
    }
    if (best >= 0) return best;
    return fallback >= 0 && ports.containsKey(tab + ":" + fallback) ? fallback : -1;
  }

  private MediaNetworkSession.Bootstrap await(
      String id, Pending p, JSONObject request, TransferControl control, int seconds)
      throws Exception {
    main.post(
        () -> {
          try {
            p.port.postMessage(request);
          } catch (Exception e) {
            p.future.completeExceptionally(
                new DownloadError(DownloadError.Category.ACCESS_BLOCKED));
          }
        });
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    try {
      while (true) {
        control.check();
        if (System.nanoTime() > deadline)
          throw new DownloadError(DownloadError.Category.ACCESS_BLOCKED);
        try {
          return p.future.get(100, TimeUnit.MILLISECONDS);
        } catch (TimeoutException wait) {
        } catch (ExecutionException e) {
          throw new DownloadError(DownloadError.Category.ACCESS_BLOCKED);
        }
      }
    } finally {
      synchronized (this) {
        pending.remove(id);
        notifyAll();
      }
      main.post(
          () -> {
            try {
              p.port.postMessage(new JSONObject().put("kind", "cancel-manifest").put("id", id));
            } catch (Exception ignored) {
            }
          });
    }
  }

  @Override
  public synchronized void close() {
    closed = true;
    MediaNetworkSession.remove(this);
    for (Pending p : pending.values())
      p.future.completeExceptionally(new DownloadError(DownloadError.Category.ACCESS_BLOCKED));
    pending.clear();
    // Gecko owns content-port shutdown on navigation/session close. Explicit disconnect here
    // races the already queued remote disconnect and shuts its native dispatcher down twice.
    ports.clear();
    observations.clear();
    captures.close();
  }
}
