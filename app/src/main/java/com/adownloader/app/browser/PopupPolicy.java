package com.adownloader.app.browser;

import android.content.Context;
import android.content.SharedPreferences;
import java.net.URI;
import java.util.*;

/**
 * Per-site rules for new windows and external apps: always allow or always block, keyed by the site
 * that asked. A site without a rule is asked about each time.
 *
 * <p>A rule's key is either an origin ("https://example.com", "http://host:8080"), as saved from the
 * prompt, or a bare host ("example.com"), as typed in settings, which covers both http and https.
 * Stored in the "popup_policy" preferences: true = allow (as before), false = block.
 */
public final class PopupPolicy {
  public enum Rule {
    ALLOW,
    BLOCK
  }

  private final SharedPreferences prefs;

  public PopupPolicy(Context context) {
    prefs = context.getSharedPreferences("popup_policy", 0);
  }

  /** The rule for the site that asked (its origin, as from {@link #origin}), or null to ask. */
  public Rule rule(String origin) {
    if (origin == null || origin.isEmpty()) return null;
    Rule exact = read(origin);
    if (exact != null) return exact;
    try {
      URI u = URI.create(origin);
      if (u.getHost() == null) return null;
      String host = u.getHost().toLowerCase(Locale.ROOT);
      Rule withPort = u.getPort() < 0 ? null : read(host + ":" + u.getPort());
      return withPort != null ? withPort : read(host);
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  private Rule read(String key) {
    Object value = prefs.getAll().get(key);
    if (!(value instanceof Boolean)) return null;
    return (Boolean) value ? Rule.ALLOW : Rule.BLOCK;
  }

  public void set(String key, Rule rule) {
    prefs.edit().putBoolean(key, rule == Rule.ALLOW).apply();
  }

  public void remove(String key) {
    prefs.edit().remove(key).apply();
  }

  public void clear() {
    prefs.edit().clear().apply();
  }

  /** Every rule, sorted by site. */
  public SortedMap<String, Rule> all() {
    SortedMap<String, Rule> out = new TreeMap<>();
    for (Map.Entry<String, ?> e : prefs.getAll().entrySet())
      if (e.getValue() instanceof Boolean) out.put(e.getKey(), (Boolean) e.getValue() ? Rule.ALLOW : Rule.BLOCK);
    return out;
  }

  /** "scheme://host[:port]" of a page address, or "" when it has none. */
  public static String origin(String url) {
    try {
      URI u = URI.create(url);
      return u.getHost() == null
          ? ""
          : u.getScheme().toLowerCase(Locale.ROOT)
              + "://"
              + u.getHost().toLowerCase(Locale.ROOT)
              + (u.getPort() < 0 ? "" : ":" + u.getPort());
    } catch (Exception invalid) {
      return "";
    }
  }

  /**
   * A site typed by the user as a rule key: an address with http/https becomes its origin, a bare
   * site name ("www.example.com", "example.com/path") its host. Null when it is not a site.
   */
  public static String siteKey(String typed) {
    if (typed == null) return null;
    String value = typed.trim();
    if (value.isEmpty() || value.contains(" ")) return null;
    if (value.contains("://")) {
      String scheme = value.substring(0, value.indexOf("://")).toLowerCase(Locale.ROOT);
      if (!scheme.equals("http") && !scheme.equals("https")) return null;
      String origin = origin(value);
      return origin.isEmpty() ? null : origin;
    }
    String host = value;
    for (char cut : new char[] {'/', '?', '#'}) {
      int at = host.indexOf(cut);
      if (at >= 0) host = host.substring(0, at);
    }
    host = host.toLowerCase(Locale.ROOT);
    if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
    if (!host.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+(:[0-9]{1,5})?")) return null;
    return host;
  }
}
