package com.adownloader.app.media;

import java.net.URI;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Learns site-wide titles: a title one site reports for two different pages is the site's name,
 * not a post title (some sites give every post the same og:title and document title).
 */
public final class SiteTitles {
  private static final Map<String, Set<String>> pages = new LinkedHashMap<>();

  private SiteTitles() {}

  static String host(String page) {
    try {
      String h = URI.create(page).getHost();
      return h == null ? "" : h.toLowerCase();
    } catch (RuntimeException bad) {
      return "";
    }
  }

  private static String key(String page, String title) {
    return host(page) + "\n" + title.replaceAll("\\s+", " ").trim().toLowerCase();
  }

  /** Notes that {@code page} reported {@code title}. */
  public static synchronized void seen(String page, String title) {
    if (page == null || title == null || title.isBlank()) return;
    String k = key(page, title);
    Set<String> set = pages.computeIfAbsent(k, x -> new HashSet<>());
    if (set.size() < 4) set.add(page.split("#", 2)[0]);
    while (pages.size() > 500) pages.remove(pages.keySet().iterator().next());
  }

  /** True when this title was reported by another page of the same site. */
  public static synchronized boolean shared(String page, String title) {
    if (page == null || title == null || title.isBlank()) return false;
    Set<String> set = pages.get(key(page, title));
    if (set == null) return false;
    String self = page.split("#", 2)[0];
    for (String other : set) if (!other.equals(self)) return true;
    return false;
  }

  static synchronized void clear() {
    pages.clear();
  }
}
