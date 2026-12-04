package com.adownloader.app.download;

import java.util.*;

/**
 * The last checked outcome of reading each candidate's playlist (the media list preview or a
 * download probe), kept in memory per address. It separates what the server said from what the
 * content is: a refusal (with the refusal kind actually received), DRM read from a playlist, a
 * format the app does not support, an app/network failure, or readable with its content identity.
 * Nothing here is inferred from an address.
 */
public final class CandidateAccess {
  public enum State {
    UNCHECKED,
    READABLE,
    SERVER_REFUSED,
    DRM_PROTECTED,
    UNSUPPORTED,
    FAILED
  }

  /**
   * @param refusal for SERVER_REFUSED, what the refusal was: HTML_CHALLENGE, LOGIN_PAGE, HTML_PAGE,
   *     HTTP_401/403/407/429/451, or ACCESS_DENIED; "" otherwise
   * @param identity the content identity of a READABLE playlist; null otherwise
   */
  public record Assessment(State state, String refusal, ContentIdentity.Value identity, long at) {
    public static final Assessment UNCHECKED = new Assessment(State.UNCHECKED, "", null, 0);
  }

  private static final int LIMIT = 64;
  private static final LinkedHashMap<String, Assessment> BY_URL = new LinkedHashMap<>();

  private CandidateAccess() {}

  public static synchronized Assessment get(String url) {
    Assessment a = url == null ? null : BY_URL.get(url);
    return a == null ? Assessment.UNCHECKED : a;
  }

  static void readable(String url, MediaProbeResult result) {
    put(
        url,
        new Assessment(
            "DRM".equals(result.identity.protection()) ? State.DRM_PROTECTED : State.READABLE,
            "",
            result.identity,
            System.currentTimeMillis()));
  }

  static void failed(String url, Exception error) {
    put(url, classify(error));
  }

  static Assessment classify(Exception error) {
    DownloadError.Category category = FailureDiagnostics.category(error);
    HlsDiagnostic d = error instanceof DownloadError e ? e.diagnostic : null;
    long now = System.currentTimeMillis();
    return switch (category) {
      case ACCESS_BLOCKED, AUTH, EXPIRED_URL -> new Assessment(State.SERVER_REFUSED, refusal(d), null, now);
      case DRM -> new Assessment(State.DRM_PROTECTED, "", null, now);
      case ENCRYPTION_UNSUPPORTED,
          UNSUPPORTED_FORMAT,
          UNSUPPORTED_CODEC,
          LIVE_UNSUPPORTED,
          HLS_UNSUPPORTED,
          HLS_GAP,
          HLS_DISCONTINUITY,
          DASH_MULTIPERIOD,
          MANIFEST_INVALID -> new Assessment(State.UNSUPPORTED, "", null, now);
      default -> new Assessment(State.FAILED, "", null, now);
    };
  }

  /** The refusal kind the server's response actually carried; never DRM. */
  public static String refusal(HlsDiagnostic d) {
    if (d == null) return "ACCESS_DENIED";
    switch (d.body) {
      case "challenge":
        return "HTML_CHALLENGE";
      case "login":
        return "LOGIN_PAGE";
      case "page":
        return "HTML_PAGE";
      default:
        return Set.of(401, 403, 407, 429, 451).contains(d.status) ? "HTTP_" + d.status : "ACCESS_DENIED";
    }
  }

  private static synchronized void put(String url, Assessment a) {
    if (url == null || url.isEmpty()) return;
    BY_URL.remove(url);
    BY_URL.put(url, a);
    while (BY_URL.size() > LIMIT) BY_URL.remove(BY_URL.keySet().iterator().next());
  }

  public static synchronized void clear() {
    BY_URL.clear();
  }

  /** Forgets what was learned about these addresses; they show as unchecked until read again. */
  public static synchronized void forget(Collection<String> urls) {
    BY_URL.keySet().removeAll(urls);
  }

  /** Test hook: record an outcome without a network read. */
  static void record(String url, Assessment a) {
    put(url, a);
  }
}
