package com.adownloader.app.browser;

import android.util.Log;
import com.adownloader.app.download.MediaNetworkSession;
import com.adownloader.app.media.MediaDetector;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONObject;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.WebExtension;

/** Installs the bundled Gecko WebExtension that observes network/media events. */
public final class MediaExtensionManager implements AutoCloseable {
  private static final java.util.concurrent.atomic.AtomicLong generation =
      new java.util.concurrent.atomic.AtomicLong();
  private final long ticket = generation.incrementAndGet();
  private volatile boolean closed;
  private WebExtension installed;
  private static final String TAG = "MediaExtension";
  private static final String EXTENSION_URI = "resource://android/assets/media_sniffer/";
  private static final String EXTENSION_ID = "media-sniffer@adownloader.local";
  private static final String NATIVE_APP = "adownloader";

  public interface StatusListener {
    void onExtensionReady();

    void onExtensionError(String message);
  }

  private final GeckoManifestBridge bridge;
  private final GeckoCookieBridge cookies = new GeckoCookieBridge();
  private final DetectionFailureWatchdog detectionWatchdog;
  private final GeckoRuntime runtime;
  private final BrowserSessionManager browser;
  private final Map<Integer, org.mozilla.geckoview.GeckoSession> tabSessions =
      new LinkedHashMap<>();
  private final Map<Integer, java.util.List<JSONObject>> pending = new LinkedHashMap<>();
  private final StatusListener statusListener;

  public MediaExtensionManager(
      android.content.Context context,
      GeckoRuntime runtime,
      BrowserSessionManager browser,
      StatusListener statusListener) {
    bridge = new GeckoManifestBridge(browser);
    current = this;
    detectionWatchdog =
        new DetectionFailureWatchdog(
            context,
            new android.os.Handler(android.os.Looper.getMainLooper()),
            id -> browser.detectorFor(tabSessions.get(id)),
            20000);
    this.runtime = runtime;
    this.browser = browser;
    this.statusListener = statusListener;
  }

  public void install() {
    com.adownloader.app.download.ObservationHealth.install(com.adownloader.app.download.ObservationHealth.Install.INSTALLING);
    runtime
        .getWebExtensionController()
        .ensureBuiltIn(EXTENSION_URI, EXTENSION_ID)
        .accept(
            extension -> {
              if (closed || ticket != generation.get()) return;
              installed = extension;
              com.adownloader.app.download.ObservationHealth.install(com.adownloader.app.download.ObservationHealth.Install.INSTALLED);
              extension.setMessageDelegate(
                  new WebExtension.MessageDelegate() {
                    @Override
                    public void onConnect(WebExtension.Port port) {
                      // Only the bundled extension's own background page opens this port
                      // (cookie_bridge.js); content-script ports are bound per session below.
                      if (closed
                          || port.sender.environmentType
                              != WebExtension.MessageSender.ENV_TYPE_EXTENSION) return;
                      cookies.connect(port);
                    }

                    @Override
                    public GeckoResult<Object> onMessage(
                        String nativeApp, Object message, WebExtension.MessageSender sender) {
                      if (closed
                          || !NATIVE_APP.equals(nativeApp)
                          || !(message instanceof JSONObject)) return null;
                      JSONObject json = (JSONObject) message;
                      com.adownloader.app.download.ObservationHealth.count("backgroundMessages");
                      if ("manifest-capture-start".equals(json.optString("kind")))
                        com.adownloader.app.download.ObservationHealth.count("captureStartMessages");
                      if ("manifest-capture-end".equals(json.optString("kind")))
                        com.adownloader.app.download.ObservationHealth.count("captureEndMessages");
                      if (json.optString("kind").startsWith("manifest-capture-"))
                        return GeckoResult.fromValue(bridge.capture(json));
                      // The live playback diagnostic's poll from playback_diag_bg.js: ingest
                      // its reduced batch and answer whether a session is active.
                      if ("diag-poll".equals(json.optString("kind"))) {
                        if (sender.environmentType
                            != WebExtension.MessageSender.ENV_TYPE_EXTENSION) {
                          android.util.Log.w(
                              "PlaybackDiag", "poll rejected: env=" + sender.environmentType);
                          return null;
                        }
                        // Replied as JSON text: GeckoView cannot convert a JSONObject reply
                        // ("Invalid event data for callback") and the poll would never settle.
                        return GeckoResult.fromValue(
                            JsonMaps.toJson(
                                    com.adownloader.app.playback.PlaybackDiagnostics.poll(
                                        JsonMaps.toMap(json)))
                                .toString());
                      }
                      route(json);
                      return null;
                    }
                  },
                  NATIVE_APP);
              com.adownloader.app.download.ObservationHealth.delegateRegistered(true);
              browser.setSessionObserver(this::sessionChanged);
              if (statusListener != null) statusListener.onExtensionReady();
            },
            error -> {
              if (closed) return;
              com.adownloader.app.download.ObservationHealth.install(com.adownloader.app.download.ObservationHealth.Install.FAILED);
              var diagnostic =
                  new com.adownloader.app.download.FailureDiagnostics.Session(
                      0, "UNKNOWN", "", "", Map.of());
              diagnostic.phase(com.adownloader.app.download.FailureDiagnostics.Stage.GECKO_BRIDGE);
              diagnostic.fail(
                  error,
                  com.adownloader.app.download.DownloadError.Category.UNKNOWN,
                  "BRIDGE_INSTALL_FAILED");
              diagnostic.complete();
              Log.e(TAG, "Unable to install built-in media extension");
              if (statusListener != null) statusListener.onExtensionError(error.getMessage());
            });
  }

  private static volatile MediaExtensionManager current;

  /** The live extension manager of the running activity, or null. */
  public static MediaExtensionManager current() {
    return current;
  }

  /** Sends a play-while-saving command (mse-start / mse-stop) to every frame of the session. */
  public int capture(org.mozilla.geckoview.GeckoSession session, org.json.JSONObject command) {
    return closed ? 0 : bridge.broadcast(session, command);
  }

  /** Asks the frames of this session to report their media again; see GeckoManifestBridge. */
  public int rescan(org.mozilla.geckoview.GeckoSession session) {
    return closed ? 0 : bridge.rescan(session);
  }

  private void sessionChanged(org.mozilla.geckoview.GeckoSession session, boolean opened) {
    if (installed == null) return;
    if (!opened) {
      session.getWebExtensionController().setMessageDelegate(installed, null, NATIVE_APP);
      tabSessions
          .entrySet()
          .removeIf(
              entry -> {
                if (entry.getValue() != session) return false;
                detectionWatchdog.discard(entry.getKey());
                bridge.discardTab(entry.getKey());
                pending.remove(entry.getKey());
                return true;
              });
      return;
    }
    session
        .getWebExtensionController()
        .setMessageDelegate(
            installed,
            new WebExtension.MessageDelegate() {
              @Override
              public void onConnect(WebExtension.Port port) {
                bridge.connect(session, port);
              }

              @Override
              public GeckoResult<Object> onMessage(
                  String app, Object message, WebExtension.MessageSender sender) {
                if (closed
                    || !NATIVE_APP.equals(app)
                    || sender.session != session
                    || !sender.isTopLevel()
                    || sender.environmentType != WebExtension.MessageSender.ENV_TYPE_CONTENT_SCRIPT
                    || !(message instanceof JSONObject)) return null;
                JSONObject binding = (JSONObject) message;
                com.adownloader.app.download.ObservationHealth.count("contentMessages");
                int id = binding.optInt("tabId", -1);
                if (!"bind".equals(binding.optString("kind"))
                    || id < 0
                    || browser.detectorFor(session) == null) return null;
                tabSessions.put(id, session);
                com.adownloader.app.download.ObservationHealth.count("sessionPortsBound");
                java.util.List<JSONObject> queued = pending.remove(id);
                if (queued != null)
                  for (JSONObject item : queued) handleMessage(item, browser.detectorFor(session));
                return null;
              }
            },
            NATIVE_APP);
  }

  private void route(JSONObject json) {
    int id = json.optInt("tabId", -1);
    if (id < 0) {
      // A background message with no tab (a request webRequest could not attribute to a tab)
      // cannot reach a page's detector; it is counted so a report shows it was seen.
      com.adownloader.app.download.ObservationHealth.count("unattributedMessages");
      return;
    }
    if ("media-error".equals(json.optString("kind"))) {
      // A player request of this tab failed without a status: kept by a capture on that page.
      com.adownloader.app.capture.MseCapture.requestError(tabSessions.get(id), json.optString("error"));
      return;
    }
    MediaDetector detector = browser.detectorFor(tabSessions.get(id));
    if (detector == null) {
      // A direct media document can respond before its isolated content script binds the tab.
      if (pending.size() >= 5 && !pending.containsKey(id))
        pending.remove(pending.keySet().iterator().next());
      java.util.List<JSONObject> queued =
          pending.computeIfAbsent(id, key -> new java.util.ArrayList<>());
      if (queued.size() >= 200) queued.remove(0);
      queued.add(json);
      return;
    }
    handleMessage(json, detector);
  }

  private void handleMessage(JSONObject json, MediaDetector detector) {
    bridge.observe(json);
    switch (json.optString("kind")) {
      case "page-meta" -> com.adownloader.app.download.ObservationHealth.count("pageBindings");
      case "media-observed" -> com.adownloader.app.download.ObservationHealth.count("playerMediaFailure");
      case "candidate" -> com.adownloader.app.download.ObservationHealth.count("candidateMessages");
      default -> {}
    }
    if (json.optBoolean("mediaSuccess")) com.adownloader.app.download.ObservationHealth.count("playerMediaSuccess");
    int diagnosticTab = json.optInt("tabId", -1);
    if ("page-meta".equals(json.optString("kind")))
      detectionWatchdog.page(diagnosticTab, json.optString("pageUrl"));
    if ("manifest-invalidate".equals(json.optString("kind"))) {
      detectionWatchdog.discard(diagnosticTab);
      MediaNetworkSession.clearPlayerOutcomes();
    }
    if ("media-observed".equals(json.optString("kind"))) {
      // Privacy-safe outcome of the live player's own media request (host + status only) so a
      // failed download can tell a server block from a candidate that is not the playing stream.
      MediaNetworkSession.observePlayerRequest(json.optString("host"), json.optInt("status"));
      com.adownloader.app.capture.MseCapture.requestFailed(json.optInt("status"));
      return;
    }
    if ("element-playing".equals(json.optString("kind"))) {
      com.adownloader.app.download.ObservationHealth.count("elementPlayingReports");
      detector.markPlaying(json.optString("url", "").trim(), json.optString("pageUrl", null));
      return;
    }
    if ("detection".equals(json.optString("kind"))) {
      JSONObject metrics = json.optJSONObject("metrics");
      if (metrics != null && metrics.optInt("playbackObserved") > 0)
        com.adownloader.app.download.ObservationHealth.count("playbackReports");
      detector.detectionDiagnostics = json.optJSONObject("metrics");
      detectionWatchdog.metrics(diagnosticTab, detector.detectionDiagnostics);
      return;
    }
    if ("performance".equals(json.optString("kind"))) {
      detector.performanceMetrics = json.optJSONObject("metrics");
      return;
    }
    if ("page-meta".equals(json.optString("kind"))) {
      org.json.JSONArray titles = json.optJSONArray("titles");
      if (titles != null) {
        java.util.List<String> list = new java.util.ArrayList<>();
        for (int i = 0; i < titles.length() && i < 8; i++) {
          String t = titles.optString(i, "").trim();
          if (!t.isEmpty()) list.add(t.substring(0, Math.min(300, t.length())));
        }
        detector.pageTitles(json.optString("pageUrl"), list);
      }
      detector.pageTitle(json.optString("pageUrl"), json.optString("title"));
      return;
    }
    String url = json.optString("url", "").trim();
    if (url.isEmpty()) return;

    String contentType = json.optString("contentType", "");
    String source = json.optString("source", "extension");
    String pageUrl = json.optString("pageUrl", null);
    Map<String, String> headers = new LinkedHashMap<>();
    JSONObject headerJson = json.optJSONObject("headers");
    if (headerJson != null) {
      Iterator<String> keys = headerJson.keys();
      while (keys.hasNext()) {
        String key = keys.next();
        String value = headerJson.optString(key, "");
        if ((com.adownloader.app.download.MediaHeaders.allowed(key)
                && (json.optBoolean("mediaSuccess")
                    || !com.adownloader.app.download.MediaHeaders.sensitive(key)
                    || key.equalsIgnoreCase("cookie")))
            && !value.isBlank()
            && value.length() <= 32768
            && !value.contains("\r")
            && !value.contains("\n")) headers.put(key, value);
      }
    }
    detector.rememberContext(url, pageUrl, headers, json.optBoolean("mediaSuccess"));
    if ("resource-context".equals(json.optString("kind"))) return;
    Map<String, String> metadata = new LinkedHashMap<>();
    JSONObject meta = json.optJSONObject("metadata");
    if (meta != null)
      for (String key :
          java.util.List.of(
              "title",
              "mime",
              "disposition",
              "etag",
              "modified",
              "length",
              "mediaObservedAt",
              "frameScore",
              "frameHost",
              "transportProtection",
              "frameId",
              "domOrigin",
              "playerPath")) {
        String value = meta.optString(key);
        if (!value.isBlank() && value.length() <= 4096) metadata.put(key, value);
      }
    if (json.optBoolean("mediaSuccess")) metadata.put("requestContextVerified", "true");
    metadata.put("browserTabId", String.valueOf(json.optInt("tabId", -1)));
    detector.capture(url, contentType, source, pageUrl, headers, metadata);
    if ("protected-response".equals(source)
        && "encrypted-relay".equals(metadata.get("transportProtection"))
        && !com.adownloader.app.download.RelayTransport.supportedRoot(url))
      detectionWatchdog.unsupportedTransport(diagnosticTab, url, pageUrl);
    if (!detector.snapshot().isEmpty()) detectionWatchdog.candidate(diagnosticTab);
  }

  @Override
  public void close() {
    closed = true;
    if (current == this) current = null;
    detectionWatchdog.close();
    bridge.close();
    cookies.close();
    browser.setSessionObserver(null);
    for (var tab : browser.tabs())
      if (installed != null)
        tab.session.getWebExtensionController().setMessageDelegate(installed, null, NATIVE_APP);
    tabSessions.clear();
    pending.clear();
    if (installed != null && ticket == generation.get())
      installed.setMessageDelegate(null, NATIVE_APP);
    installed = null;
  }
}
