package com.adownloader.app.download;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What the browser-side observation pipeline actually did in this process, as counts: whether the
 * extension was installed and its message delegate registered, how many messages arrived from the
 * background page and from content scripts, how many pages and frames bound, and how many player
 * media outcomes and manifest captures reached the app. A failure report carries this so "the
 * feature did not run", "it ran but saw nothing" and "it saw something the report dropped" can be
 * told apart. Counts and enum states only.
 */
public final class ObservationHealth {
  private ObservationHealth() {}

  public enum Install {
    NOT_STARTED,
    INSTALLING,
    INSTALLED,
    FAILED
  }

  private static volatile Install install = Install.NOT_STARTED;
  private static volatile boolean delegateRegistered;
  private static volatile long installedAt, lastBackgroundAt, lastContentAt;
  private static final Map<String, AtomicLong> counts = new java.util.concurrent.ConcurrentHashMap<>();

  public static final List<String> COUNTERS =
      List.of(
          "backgroundMessages",
          "contentMessages",
          "pageBindings",
          "frameBindings",
          "candidateMessages",
          "playerMediaSuccess",
          "playerMediaFailure",
          "captureStartMessages",
          "captureEndMessages",
          "sessionPortsBound",
          "unattributedMessages");

  public static void install(Install state) {
    install = state;
    if (state == Install.INSTALLED) installedAt = System.currentTimeMillis();
  }

  public static void delegateRegistered(boolean registered) {
    delegateRegistered = registered;
  }

  public static void count(String counter) {
    if (!COUNTERS.contains(counter)) return;
    counts.computeIfAbsent(counter, k -> new AtomicLong()).incrementAndGet();
    long now = System.currentTimeMillis();
    if (counter.equals("backgroundMessages")) lastBackgroundAt = now;
    if (counter.equals("contentMessages")) lastContentAt = now;
  }

  private static long ago(long at, long now) {
    return at == 0 ? -1 : Math.max(0, now - at);
  }

  public static Map<String, Object> snapshot() {
    long now = System.currentTimeMillis();
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("extensionState", install.name());
    out.put("messageDelegateRegistered", delegateRegistered);
    out.put("extensionAgeMs", ago(installedAt, now));
    out.put("lastBackgroundMessageAgoMs", ago(lastBackgroundAt, now));
    out.put("lastContentMessageAgoMs", ago(lastContentAt, now));
    for (String c : COUNTERS) {
      AtomicLong v = counts.get(c);
      out.put(c, v == null ? 0 : v.get());
    }
    return out;
  }

  /** Test support. */
  public static void reset() {
    install = Install.NOT_STARTED;
    delegateRegistered = false;
    installedAt = lastBackgroundAt = lastContentAt = 0;
    counts.clear();
  }
}
