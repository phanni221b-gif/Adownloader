package com.adownloader.app.batch;

import com.adownloader.app.MediaCandidate;
import java.util.*;

/**
 * Videos gathered while browsing for one multi-page batch, in the order they were added: each one
 * picked in a page's media list (downloads exactly like that list's own download button), or a page
 * known only by address, opened and resolved later. Kept for the app process (it survives rotation
 * and folding, not the app being closed).
 */
public final class PageCollection {
  public enum Added {
    ADDED,
    DUPLICATE,
    /** This video is already in the list (for another page or the same one). */
    SAME_VIDEO,
    INVALID
  }

  public static final class Page {
    public final String url, title;
    /** The video detected on the page when it was added, or null (resolved from the address). */
    public final MediaCandidate video;

    Page(String url, String title, MediaCandidate video) {
      this.url = url;
      this.title = title;
      this.video = video;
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
    pages.add(new Page(clean, title == null ? "" : title.trim(), video));
    return Added.ADDED;
  }

  /** For SAME_VIDEO / DUPLICATE results: the 0-based position of the page it matched, else -1. */
  public synchronized int sameAs() {
    return sameAs;
  }

  public synchronized void remove(int index) {
    if (index >= 0 && index < pages.size()) pages.remove(index);
  }

  public synchronized void clear() {
    pages.clear();
  }

  public synchronized List<Page> pages() {
    return new ArrayList<>(pages);
  }

  public synchronized int size() {
    return pages.size();
  }
}
