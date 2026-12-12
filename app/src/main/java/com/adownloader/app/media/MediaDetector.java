package com.adownloader.app.media;

import com.adownloader.app.MediaCandidate;
import java.net.URI;
import java.util.*;

/** A bounded logical list; every entry retains its newest complete URL and per-request context. */
public final class MediaDetector {
  public volatile org.json.JSONObject performanceMetrics;
  public volatile org.json.JSONObject detectionDiagnostics;

  public synchronized void clearPrivateState() {
    resourceHeaders.clear();
    resourcePages.clear();
    pageTitles.clear();
    groups.clear();
    exact.clear();
    playing.clear();
    performanceMetrics = null;
    detectionDiagnostics = null;
  }

  public interface Listener {
    void onCandidateAdded(MediaCandidate candidate, int totalCount);
  }

  private String boundPage;

  private static String pageKey(String value) {
    return value == null ? "" : value.split("#", 2)[0];
  }

  public synchronized void pageChanged(String page) {
    if (boundPage != null && !pageKey(boundPage).equals(pageKey(page))) reset();
    boundPage = page;
  }

  private final Map<String, String> pageTitles = new LinkedHashMap<>();
  private final Map<String, List<String>> pageTitleOptions = new LinkedHashMap<>();
  private final Map<String, String> resourcePages = new LinkedHashMap<>();
  private final LinkedHashMap<String, Map<String, String>> resourceHeaders = new LinkedHashMap<>();

  public synchronized void rememberContext(String url, String page, Map<String, String> headers) {
    rememberContext(url, page, headers, false);
  }

  public synchronized void rememberContext(
      String url, String page, Map<String, String> headers, boolean verified) {
    if ((!verified && headers.isEmpty())
        || boundPage != null && !pageKey(boundPage).equals(pageKey(page))) return;
    Map<String, String> merged =
        new LinkedHashMap<>(
            verified
                ? Collections.emptyMap()
                : resourceHeaders.getOrDefault(url, Collections.emptyMap()));
    merged.putAll(headers);
    resourceHeaders.put(url, merged);
    resourcePages.put(url, page);
    while (resourceHeaders.size() > 128) {
      String first = resourceHeaders.keySet().iterator().next();
      resourceHeaders.remove(first);
      resourcePages.remove(first);
    }
  }

  public synchronized MediaCandidate forDownload(MediaCandidate item) {
    MediaCandidate current = latest(item.getIdentityKey());
    if (current == null) return item;
    Map<String, String> meta = new LinkedHashMap<>(current.getMetadata());
    String title = pageTitles.get(pageKey(current.getPageUrl()));
    if (title != null && !title.isBlank()) meta.put("title", title);
    Map<String, Map<String, String>> scoped = new LinkedHashMap<>();
    resourceHeaders.forEach(
        (url, h) -> {
          if (Objects.equals(resourcePages.get(url), current.getPageUrl())) scoped.put(url, h);
        });
    meta.put("detectionSource", current.getSource());
    boolean pagePlayed =
        detectionDiagnostics != null && detectionDiagnostics.optInt("playbackObserved") > 0;
    if (detectionDiagnostics != null)
      meta.put("geckoPlaybackObserved", Boolean.toString(pagePlayed));
    // Per candidate: was this exact address the source of a media element seen playing, did
    // something on the page play, or was no playback seen at all.
    meta.put(
        "playbackState",
        playing.contains(current.getUrl())
            ? "ELEMENT_PLAYING"
            : pagePlayed ? "PAGE_PLAYING" : "NOT_OBSERVED");
    meta.put("candidateEvidence", CandidateEvidence.of(current).name());
    var access = com.adownloader.app.download.CandidateAccess.get(current.getUrl());
    meta.put("accessState", access.state().name());
    if (!access.refusal().isEmpty()) meta.put("accessRefusal", access.refusal());
    List<CandidateGroups.Group> grouped =
        CandidateGroups.group(snapshot(), com.adownloader.app.download.CandidateAccess::get);
    meta.put("candidatesOnPage", String.valueOf(grouped.size()));
    for (CandidateGroups.Group g : grouped)
      if (g.primary().getUrl().equals(current.getUrl())
          || g.related().stream().anyMatch(m -> m.candidate().getUrl().equals(current.getUrl())))
        meta.put("relatedCandidates", String.valueOf(g.related().size()));
    meta.put("requestContextVersion", "2");
    meta.put("requestContexts", new org.json.JSONObject(scoped).toString());
    Map<String, String> origins = new LinkedHashMap<>();
    scoped
        .keySet()
        .forEach(u -> origins.put(u, com.adownloader.app.download.MediaHeaders.origin(u)));
    meta.put("requestContextOrigins", new org.json.JSONObject(origins).toString());
    return new MediaCandidate(
        current.getUrl(),
        current.getType(),
        current.getSource(),
        current.getPageUrl(),
        current.getHeaders(),
        current.getDetectedAt(),
        meta);
  }

  private final LinkedHashMap<String, MediaCandidate> groups = new LinkedHashMap<>();
  private final Map<String, String> exact = new HashMap<>();
  // Addresses a media element of this page was seen playing (its currentSrc while time advanced).
  private final LinkedHashSet<String> playing = new LinkedHashSet<>();

  /**
   * A media element of the bound page played {@code url} (time advanced with this as its source).
   * Marks the candidate with exactly that address; any other candidate keeps its own state.
   */
  public synchronized void markPlaying(String url, String page) {
    if (url == null || boundPage != null && !pageKey(boundPage).equals(pageKey(page))) return;
    if (!playing.add(url)) return;
    while (playing.size() > 16) playing.remove(playing.iterator().next());
    for (Map.Entry<String, MediaCandidate> entry : groups.entrySet()) {
      MediaCandidate c = entry.getValue();
      if (!c.getUrl().equals(url)) continue;
      Map<String, String> meta = new LinkedHashMap<>(c.getMetadata());
      meta.put("playbackState", "ELEMENT_PLAYING");
      MediaCandidate marked =
          new MediaCandidate(
              c.getUrl(), c.getType(), c.getSource(), c.getPageUrl(), c.getHeaders(), c.getDetectedAt(), meta);
      entry.setValue(marked);
      if (listener != null) listener.onCandidateAdded(marked, groups.size());
    }
  }
  private final Listener listener;

  public MediaDetector(Listener listener) {
    this.listener = listener;
  }

  /**
   * The page is being loaded again: drop its candidates and its page-level playback summary, which
   * would otherwise report the old document's playback for the reloaded one.
   */
  public synchronized void reloaded() {
    detectionDiagnostics = null;
    reset();
  }

  public synchronized void reset() {
    resourceHeaders.clear();
    resourcePages.clear();
    pageTitles.clear();
    performanceMetrics = null;
    groups.clear();
    exact.clear();
    playing.clear();
    if (listener != null) listener.onCandidateAdded(null, 0);
  }

  public void capture(
      String url, String mime, String source, String page, Map<String, String> headers) {
    capture(url, mime, source, page, headers, Collections.emptyMap());
  }

  private static boolean networkSource(String source) {
    return "network-response".equals(source)
        || "response-signature".equals(source)
        || "redirect-observation".equals(source)
        || "protected-response".equals(source);
  }

  public synchronized void capture(
      String url,
      String mime,
      String source,
      String page,
      Map<String, String> headers,
      Map<String, String> metadata) {
    if (url == null || boundPage != null && !pageKey(boundPage).equals(pageKey(page))) return;
    String clean = url.trim(), path;
    try {
      URI uri = URI.create(clean);
      if (!Set.of("http", "https").contains(uri.getScheme())
          || uri.getHost() == null
          || uri.getUserInfo() != null) return;
      path = uri.getPath().toLowerCase(Locale.ROOT);
    } catch (Exception invalid) {
      return;
    }
    if (path.matches(".*[.](m4s|ts|cmfv|cmfa)$") && !"protected-response".equals(source)) return;
    MediaCandidate.MediaType type =
        "protected-response".equals(source)
                && "encrypted-relay".equals(metadata.get("transportProtection"))
            ? com.adownloader.app.download.RelayTransport.supportedRoot(clean)
                ? MediaCandidate.MediaType.RELAY_HLS
                : MediaCandidate.MediaType.PROTECTED
            : classify(path, mime);
    if (type == MediaCandidate.MediaType.UNKNOWN) return;
    for (Iterator<Map.Entry<String, MediaCandidate>> iterator = groups.entrySet().iterator();
        iterator.hasNext(); ) {
      MediaCandidate prior = iterator.next().getValue();
      if (prior.getUrl().equals(clean) && prior.getType() != type) {
        if (networkSource(prior.getSource()) && !networkSource(source)) return;
        if (networkSource(source)
            && (!networkSource(prior.getSource())
                || prior.getType() == MediaCandidate.MediaType.PROTECTED
                || prior.getType() == MediaCandidate.MediaType.RELAY_HLS
                || type == MediaCandidate.MediaType.PROTECTED
                || type == MediaCandidate.MediaType.RELAY_HLS)) {
          exact.remove(prior.getExactKey());
          iterator.remove();
        }
      }
    }
    Map<String, String> safe =
        com.adownloader.app.download.MediaHeaders.select(
            headers == null ? Collections.emptyMap() : headers);
    if (!"true".equals(metadata.get("requestContextVerified")))
      safe.keySet()
          .removeIf(
              n ->
                  com.adownloader.app.download.MediaHeaders.sensitive(n)
                      && !n.equalsIgnoreCase("cookie"));
    Map<String, String> meta = new LinkedHashMap<>(metadata);
    if (mime != null && !mime.isBlank()) meta.put("mime", mime);
    if (playing.contains(clean)) meta.put("playbackState", "ELEMENT_PLAYING");
    MediaCandidate next =
        new MediaCandidate(clean, type, source, page, safe, System.currentTimeMillis(), meta);
    String exactKey = next.getExactKey(), key = exact.getOrDefault(exactKey, next.getIdentityKey());
    MediaCandidate previous = groups.get(key);
    boolean authoritative =
        previous != null && networkSource(previous.getSource()) && !networkSource(source);
    if (authoritative && !previous.getUrl().equals(clean)) return;
    if (previous != null && previous.getUrl().equals(clean)) {
      Map<String, String> merged =
          new LinkedHashMap<>(
              networkSource(source) && "true".equals(metadata.get("requestContextVerified"))
                  ? Collections.emptyMap()
                  : previous.getHeaders());
      merged.putAll(safe);
      Map<String, String> combined = new LinkedHashMap<>(previous.getMetadata());
      meta.forEach(
          (k, v) -> {
            // A later DOM/Performance hint may describe another frame. It cannot rebind
            // successful network evidence to that frame or observation generation.
            if (authoritative
                && Set.of(
                        "browserTabId",
                        "frameId",
                        "frameHost",
                        "mediaObservedAt",
                        "requestContextVerified")
                    .contains(k)) return;
            if (v != null && !v.isBlank()) combined.put(k, v);
          });
      next =
          new MediaCandidate(
              clean,
              type,
              authoritative ? previous.getSource() : source,
              page == null ? previous.getPageUrl() : page,
              merged,
              System.currentTimeMillis(),
              combined);
    }
    if (previous != null) exact.remove(previous.getExactKey());
    groups.put(key, next);
    exact.put(exactKey, key);
    while (groups.size() > 200) {
      String oldest = groups.keySet().iterator().next();
      exact.remove(groups.remove(oldest).getExactKey());
    }
    if (listener != null) listener.onCandidateAdded(next, groups.size());
  }

  /** The title the page reported for itself (post title), or null. */
  public synchronized String titleOf(String page) {
    if (page == null) return null;
    // A site-wide title (the same for other posts of the site) does not name this post: the next
    // title the page offered (its heading, ...) is used instead.
    List<String> options = pageTitleOptions.get(pageKey(page));
    if (options != null)
      for (String option : options) if (!SiteTitles.shared(page, option)) return option;
    String title = pageTitles.get(pageKey(page));
    return SiteTitles.shared(page, title) ? null : title;
  }

  /** Every title the page offered, best first (og:title, headings, document title, ...). */
  public synchronized void pageTitles(String page, List<String> titles) {
    if (page == null || titles == null || titles.isEmpty()) return;
    for (String t : titles) SiteTitles.seen(page, t);
    pageTitleOptions.put(pageKey(page), new ArrayList<>(titles));
    while (pageTitleOptions.size() > 10)
      pageTitleOptions.remove(pageTitleOptions.keySet().iterator().next());
  }

  /** Every title the page offered, best first (site-wide ones included). */
  public synchronized List<String> titleOptions(String page) {
    List<String> out = new ArrayList<>();
    if (page == null) return out;
    List<String> options = pageTitleOptions.get(pageKey(page));
    if (options != null) out.addAll(options);
    String title = pageTitles.get(pageKey(page));
    if (title != null && !title.isBlank() && !out.contains(title)) out.add(title);
    return out;
  }

  /** The title the page reported, site-wide or not. */
  public synchronized String reportedTitleOf(String page) {
    return page == null ? null : pageTitles.get(pageKey(page));
  }

  public synchronized void pageTitle(String page, String title) {
    SiteTitles.seen(page, title);
    if (page != null && title != null && !title.isBlank()) {
      pageTitles.put(pageKey(page), title.substring(0, Math.min(300, title.length())));
      while (pageTitles.size() > 10) pageTitles.remove(pageTitles.keySet().iterator().next());
    }
    if (title == null || title.isBlank()) return;
    MediaCandidate latest = null;
    for (Map.Entry<String, MediaCandidate> entry : groups.entrySet()) {
      MediaCandidate previous = entry.getValue();
      if (pageKey(previous.getPageUrl()).equals(pageKey(page))) {
        Map<String, String> meta = new LinkedHashMap<>(previous.getMetadata());
        meta.put("title", title.substring(0, Math.min(300, title.length())));
        latest =
            new MediaCandidate(
                previous.getUrl(),
                previous.getType(),
                previous.getSource(),
                previous.getPageUrl(),
                previous.getHeaders(),
                previous.getDetectedAt(),
                meta);
        entry.setValue(latest);
      }
    }
    if (latest != null && listener != null) listener.onCandidateAdded(latest, groups.size());
  }

  public synchronized List<MediaCandidate> snapshot() {
    List<MediaCandidate> ordered = new ArrayList<>(groups.values());
    ordered.sort(
        Comparator.comparingInt(MediaDetector::evidence)
            .reversed()
            .thenComparing((a, b) -> Integer.compare(frameScore(b), frameScore(a))));
    return ordered;
  }

  /**
   * How strongly a candidate is known to be a working media response, used only for ordering so the
   * stream the player actually fetched successfully is offered first; unverified hints stay listed.
   * 2: the browser received this URL with a success status and a confirmed media body or a
   * successful media response context; 1: a network response with a media type; 0: a page hint
   * (DOM attribute, resource timing) that may be a placeholder or relay never fetched as media.
   */
  static int evidence(MediaCandidate item) {
    String source = item.getSource();
    if ("response-signature".equals(source)
        || "redirect-observation".equals(source)
        || "true".equals(item.getMetadata().get("requestContextVerified"))) return 2;
    return networkSource(source) ? 1 : 0;
  }

  private static int frameScore(MediaCandidate item) {
    try {
      return Math.max(
          0, Math.min(100, Integer.parseInt(item.getMetadata().getOrDefault("frameScore", "0"))));
    } catch (Exception ignored) {
      return 0;
    }
  }

  public synchronized MediaCandidate latest(String identity) {
    MediaCandidate hit = groups.get(identity);
    if (hit != null) return hit;
    for (MediaCandidate item : groups.values())
      if (item.getIdentityKey().equals(identity)) return item;
    return null;
  }

  private static MediaCandidate.MediaType classify(String path, String contentType) {
    String mime =
        contentType == null ? "" : contentType.toLowerCase(Locale.ROOT).split(";", 2)[0].trim();
    // Many servers label playlists text/plain or text/html. The address names a playlist and its
    // body is parsed (and an HTML page rejected) before anything is downloaded, so the label alone
    // must not drop it.
    if (Set.of("text/plain", "text/html").contains(mime)) {
      if (path.endsWith(".m3u8")) return MediaCandidate.MediaType.HLS;
      if (path.endsWith(".mpd")) return MediaCandidate.MediaType.DASH;
    }
    if (mime.contains("mpegurl")) return MediaCandidate.MediaType.HLS;
    if (mime.contains("dash+xml")) return MediaCandidate.MediaType.DASH;
    if (mime.startsWith("video/")) return MediaCandidate.MediaType.VIDEO;
    if (mime.startsWith("audio/")) return MediaCandidate.MediaType.AUDIO;
    if (!mime.isEmpty()
        && !Set.of(
                "application/octet-stream",
                "application/force-download",
                "binary/octet-stream",
                "application/mp4")
            .contains(mime)) return MediaCandidate.MediaType.UNKNOWN;
    if (path.endsWith(".m3u8")) return MediaCandidate.MediaType.HLS;
    if (path.endsWith(".mpd")) return MediaCandidate.MediaType.DASH;
    if (path.matches(".*[.](mp4|webm|m4v|mov|mkv)$")) return MediaCandidate.MediaType.VIDEO;
    if (path.matches(".*[.](m4a|mp3|aac|ogg|opus)$")) return MediaCandidate.MediaType.AUDIO;
    return MediaCandidate.MediaType.UNKNOWN;
  }
}
