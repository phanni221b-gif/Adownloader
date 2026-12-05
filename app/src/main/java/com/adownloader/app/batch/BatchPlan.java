package com.adownloader.app.batch;

import com.adownloader.app.tasks.NaturalOrder;
import java.util.*;

/**
 * Pure selection and ordering for a batch: numbering, natural sort, start/end range, custom order
 * and de-duplication. No Android types, so every rule is unit tested.
 */
public final class BatchPlan {
  private BatchPlan() {}

  public enum Sort {
    NUMBER_ASC("번호 오름차순"),
    NUMBER_DESC("번호 내림차순"),
    CUSTOM("사용자 지정 순서");

    public final String label;

    Sort(String label) {
      this.label = label;
    }
  }

  /** How the finished batch is saved. */
  public enum Save {
    EACH("각각의 영상으로 저장"),
    MERGED("모든 영상을 하나로 병합"),
    BOTH("개별 영상과 병합 영상 모두 저장");

    public final String label;

    Save(String label) {
      this.label = label;
    }

    public boolean merges() {
      return this != EACH;
    }
  }

  public static final class Entry {
    /** Identity used for de-duplication: the media identity, or the normalized page address. */
    public final String key;

    public final String label;
    public int number;
    public boolean selected = true;
    /** Known size in bytes, or -1. */
    public long bytes = -1;
    /** Opaque reference for the caller (candidate index, page address...). */
    public final Object ref;

    public Entry(String key, String label, int number, Object ref) {
      this.key = key == null ? "" : key;
      this.label = label == null ? "" : label;
      this.number = number;
      this.ref = ref;
    }
  }

  /**
   * Numbers entries: an entry whose label carries a number keeps it ("Episode 12" → 12); the rest
   * get their position (1-based). Duplicated numbers fall back to position so each stays unique.
   */
  public static void number(List<Entry> entries) {
    Set<Integer> used = new HashSet<>();
    boolean allNumbered = true;
    for (Entry e : entries) {
      long n = NaturalOrder.lastNumber(stem(e.label));
      if (n < 0 || n > Integer.MAX_VALUE || !used.add((int) n)) {
        allNumbered = false;
        break;
      }
    }
    for (int i = 0; i < entries.size(); i++) {
      long n = NaturalOrder.lastNumber(stem(entries.get(i).label));
      entries.get(i).number = allNumbered ? (int) n : i + 1;
    }
  }

  /** A label without a file extension, so "clip.mp4" is not numbered 4. */
  static String stem(String label) {
    return label.replaceFirst("\\.[A-Za-z][A-Za-z0-9]{1,4}$", "");
  }

  /** Removes later entries with a key already seen (and empty keys); returns how many were removed. */
  public static int dedupe(List<Entry> entries) {
    Set<String> seen = new HashSet<>();
    int removed = 0;
    for (Iterator<Entry> it = entries.iterator(); it.hasNext(); ) {
      Entry e = it.next();
      if (e.key.isEmpty() || !seen.add(e.key)) {
        it.remove();
        removed++;
      }
    }
    return removed;
  }

  /** Numeric order by item number (ties by natural label order); CUSTOM keeps the given order. */
  public static List<Entry> sorted(List<Entry> entries, Sort sort) {
    List<Entry> out = new ArrayList<>(entries);
    if (sort == Sort.CUSTOM) return out;
    Comparator<Entry> order =
        Comparator.<Entry>comparingInt(e -> e.number)
            .thenComparing((x, y) -> NaturalOrder.INSTANCE.compare(x.label, y.label));
    out.sort(sort == Sort.NUMBER_DESC ? order.reversed() : order);
    return out;
  }

  /** Selects exactly the entries numbered start..end (inclusive, either direction). */
  public static void selectRange(List<Entry> entries, int start, int end) {
    int low = Math.min(start, end), high = Math.max(start, end);
    for (Entry e : entries) e.selected = e.number >= low && e.number <= high;
  }

  public static void selectAll(List<Entry> entries, boolean selected) {
    for (Entry e : entries) e.selected = selected;
  }

  /** The selected entries in the given (display) order: this is the download and merge order. */
  public static List<Entry> chosen(List<Entry> ordered) {
    List<Entry> out = new ArrayList<>();
    for (Entry e : ordered) if (e.selected) out.add(e);
    return out;
  }

  public static int minNumber(List<Entry> entries) {
    int min = Integer.MAX_VALUE;
    for (Entry e : entries) min = Math.min(min, e.number);
    return entries.isEmpty() ? 0 : min;
  }

  public static int maxNumber(List<Entry> entries) {
    int max = Integer.MIN_VALUE;
    for (Entry e : entries) max = Math.max(max, e.number);
    return entries.isEmpty() ? 0 : max;
  }

  /** Known bytes of the selection and how many selected entries have no known size. */
  public static long[] estimate(List<Entry> entries) {
    long bytes = 0, unknown = 0;
    for (Entry e : entries)
      if (e.selected) {
        if (e.bytes > 0) bytes += e.bytes;
        else unknown++;
      }
    return new long[] {bytes, unknown};
  }

  /**
   * Page addresses from free text: one per line (or separated by spaces), http/https only, with the
   * fragment removed; duplicates (same address) are dropped in order.
   */
  public static List<String> pageUrls(String text) {
    List<String> out = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    if (text == null) return out;
    for (String raw : text.split("[\\s]+")) {
      String value = raw.trim();
      if (value.isEmpty()) continue;
      if (!value.startsWith("http://") && !value.startsWith("https://")) continue;
      int hash = value.indexOf('#');
      if (hash >= 0) value = value.substring(0, hash);
      String key = pageKey(value);
      if (key.isEmpty() || !seen.add(key)) continue;
      out.add(value);
    }
    return out;
  }

  /** A page address compared case-insensitively in scheme/host, without fragment or trailing '/'. */
  public static String pageKey(String url) {
    try {
      java.net.URI uri = new java.net.URI(url);
      if (uri.getHost() == null) return "";
      String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
      if (!scheme.equals("http") && !scheme.equals("https")) return "";
      String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
      if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
      int port = uri.getPort();
      return scheme
          + "://"
          + uri.getHost().toLowerCase(Locale.ROOT)
          + (port < 0 || (scheme.equals("http") && port == 80) || (scheme.equals("https") && port == 443) ? "" : ":" + port)
          + path
          + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    } catch (Exception invalid) {
      return "";
    }
  }

  /** A readable label for a page address: its last path segment, else its host. */
  public static String pageLabel(String url) {
    try {
      java.net.URI uri = new java.net.URI(url);
      String path = uri.getPath() == null ? "" : uri.getPath();
      while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
      int slash = path.lastIndexOf('/');
      String last = slash >= 0 ? path.substring(slash + 1) : path;
      return last.isEmpty() ? String.valueOf(uri.getHost()) : last;
    } catch (Exception invalid) {
      return url;
    }
  }
}
