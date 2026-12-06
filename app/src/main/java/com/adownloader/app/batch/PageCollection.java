package com.adownloader.app.batch;

import com.adownloader.app.MediaCandidate;
import java.util.*;
import org.json.*;

/**
 * Videos gathered while browsing for multi-page batches, in the order they were added: each one
 * picked in a page's media list (downloads exactly like that list's own download button), or a page
 * known only by address, opened and resolved later.
 *
 * <p>The list is kept on the device (through {@link Storage}) so a crash, the app being closed or the
 * user doing something else does not lose it. Entries leave only when the user removes them or when
 * the batch started from them completes (merge included); if that batch is canceled or deleted they
 * wait again and can be started anew.
 */
public final class PageCollection {
  public enum Added {
    ADDED,
    DUPLICATE,
    /** This video is already in the list (for another page or the same one). */
    SAME_VIDEO,
    INVALID
  }

  /** Where the list is kept between runs (encrypted by the app; plain JSON here). */
  public interface Storage {
    String load() throws Exception;

    void save(String json) throws Exception;
  }

  public static final class Page {
    public final String id, url, title;
    /** The video picked in the media list, or null (resolved from the address). */
    public final MediaCandidate video;
    /** The batch started from this entry and not finished yet, or 0 (waiting to be started). */
    public final long batch;

    Page(String id, String url, String title, MediaCandidate video, long batch) {
      this.id = id;
      this.url = url;
      this.title = title;
      this.video = video;
      this.batch = batch;
    }

    Page withBatch(long value) {
      return new Page(id, url, title, video, value);
    }

    /** The page title when the page has one, else the readable part of its address. */
    public String label() {
      return title.isEmpty() ? BatchPlan.pageLabel(url) : title;
    }
  }

  private static final PageCollection SHARED = new PageCollection();

  public static PageCollection shared() {
    return SHARED;
  }

  private final List<Page> pages = new ArrayList<>();
  private int sameAs = -1;
  private Storage storage;

  /** Loads the kept list (once per process) and keeps every later change. */
  public synchronized void attach(Storage value) {
    if (storage != null || value == null) return;
    storage = value;
    try {
      String json = value.load();
      if (json != null && !json.isEmpty()) {
        pages.clear();
        pages.addAll(fromJson(json));
      }
    } catch (Exception unreadable) {
      // Nothing kept, or not readable with this install's key: start with an empty list.
    }
  }

  public synchronized Added add(String url, String title) {
    return add(url, title, null);
  }

  /**
   * Adds a video chosen in the media list (several videos of one page are fine), or, with no video,
   * a page address resolved later. The same video, or the same address-only page, is added once.
   */
  public synchronized Added add(String url, String title, MediaCandidate video) {
    sameAs = -1;
    List<String> valid = BatchPlan.pageUrls(url);
    if (valid.size() != 1) return Added.INVALID;
    String clean = valid.get(0);
    String key = BatchPlan.pageKey(clean);
    for (int i = 0; i < pages.size(); i++) {
      Page p = pages.get(i);
      boolean same =
          video != null
              ? p.video != null && p.video.getIdentityKey().equals(video.getIdentityKey())
              : p.video == null && BatchPlan.pageKey(p.url).equals(key);
      if (same) {
        sameAs = i;
        return video != null ? Added.SAME_VIDEO : Added.DUPLICATE;
      }
    }
    pages.add(new Page(UUID.randomUUID().toString(), clean, title == null ? "" : title.trim(), video, 0));
    save();
    return Added.ADDED;
  }

  /** True when this video (by identity) is already in the list. */
  public synchronized boolean contains(MediaCandidate video) {
    for (Page p : pages) if (p.video != null && p.video.getIdentityKey().equals(video.getIdentityKey())) return true;
    return false;
  }

  /** For SAME_VIDEO / DUPLICATE results: the 0-based position of the entry it matched, else -1. */
  public synchronized int sameAs() {
    return sameAs;
  }

  public synchronized void remove(int index) {
    if (index >= 0 && index < pages.size()) {
      pages.remove(index);
      save();
    }
  }

  public synchronized void clear() {
    pages.clear();
    save();
  }

  public synchronized List<Page> pages() {
    return new ArrayList<>(pages);
  }

  /** Entries not yet started as a batch (or whose batch was canceled). */
  public synchronized List<Page> waiting() {
    List<Page> out = new ArrayList<>();
    for (Page p : pages) if (p.batch == 0) out.add(p);
    return out;
  }

  public synchronized int size() {
    return pages.size();
  }

  /** These entries were started as batch {@code task}. */
  public synchronized void started(Collection<String> ids, long task) {
    for (int i = 0; i < pages.size(); i++)
      if (ids.contains(pages.get(i).id)) pages.set(i, pages.get(i).withBatch(task));
    save();
  }

  /** Outcome of a batch, as far as this list is concerned. */
  public enum BatchOutcome {
    RUNNING,
    COMPLETED,
    GONE
  }

  /**
   * Applies batch outcomes: entries of a completed batch leave the list, entries of a canceled or
   * deleted batch wait again. Returns true when the list changed.
   */
  public synchronized boolean reconcile(java.util.function.LongFunction<BatchOutcome> outcome) {
    boolean changed = false;
    for (int i = pages.size() - 1; i >= 0; i--) {
      Page p = pages.get(i);
      if (p.batch == 0) continue;
      BatchOutcome o = outcome.apply(p.batch);
      if (o == BatchOutcome.COMPLETED) {
        pages.remove(i);
        changed = true;
      } else if (o == BatchOutcome.GONE) {
        pages.set(i, p.withBatch(0));
        changed = true;
      }
    }
    if (changed) save();
    return changed;
  }

  private void save() {
    if (storage == null) return;
    try {
      storage.save(toJson(pages));
    } catch (Exception unwritable) {
      // Kept in memory; written with the next change.
    }
  }

  static String toJson(List<Page> list) throws JSONException {
    JSONArray out = new JSONArray();
    for (Page p : list) {
      JSONObject o = new JSONObject().put("id", p.id).put("url", p.url).put("title", p.title).put("batch", p.batch);
      if (p.video != null) {
        MediaCandidate v = p.video;
        o.put(
            "video",
            new JSONObject()
                .put("url", v.getUrl())
                .put("type", v.getType().name())
                .put("source", v.getSource())
                .put("page", v.getPageUrl() == null ? JSONObject.NULL : v.getPageUrl())
                .put("headers", new JSONObject(v.getHeaders()))
                .put("detected", v.getDetectedAt())
                .put("metadata", new JSONObject(v.getMetadata())));
      }
      out.put(o);
    }
    return new JSONObject().put("version", 1).put("pages", out).toString();
  }

  static List<Page> fromJson(String json) throws JSONException {
    List<Page> out = new ArrayList<>();
    JSONArray list = new JSONObject(json).optJSONArray("pages");
    if (list == null) return out;
    for (int i = 0; i < list.length(); i++) {
      JSONObject o = list.getJSONObject(i);
      MediaCandidate video = null;
      JSONObject v = o.optJSONObject("video");
      if (v != null) {
        MediaCandidate.MediaType type;
        try {
          type = MediaCandidate.MediaType.valueOf(v.optString("type"));
        } catch (IllegalArgumentException unknown) {
          type = MediaCandidate.MediaType.UNKNOWN;
        }
        video =
            new MediaCandidate(
                v.getString("url"),
                type,
                v.optString("source", "unknown"),
                v.isNull("page") ? null : v.optString("page"),
                map(v.optJSONObject("headers")),
                v.optLong("detected"),
                map(v.optJSONObject("metadata")));
      }
      out.add(
          new Page(
              o.optString("id", UUID.randomUUID().toString()),
              o.getString("url"),
              o.optString("title"),
              video,
              o.optLong("batch")));
    }
    return out;
  }

  private static Map<String, String> map(JSONObject o) {
    Map<String, String> out = new LinkedHashMap<>();
    if (o == null) return out;
    for (Iterator<String> keys = o.keys(); keys.hasNext(); ) {
      String k = keys.next();
      out.put(k, o.optString(k));
    }
    return out;
  }
}
