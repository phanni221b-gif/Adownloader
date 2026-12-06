package com.adownloader.app.batch;

import com.adownloader.app.MediaCandidate;
import java.util.*;

/**
 * Pages gathered while browsing for one multi-page batch, in the order they were added. A page added
 * from the open tab keeps the video detected there (the one the user saw or played), so it downloads
 * exactly like the tab's own download button; a page known only by address is opened and resolved
 * later. Kept for the app process (it survives rotation and folding, not the app being closed).
 */
public final class PageCollection {
  public enum Added {
    ADDED,
    /** The page was already in the list; its video is now the one detected on it. */
    UPDATED,
    DUPLICATE,
    /** The video detected on this page is the one already collected for another page. */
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

  public synchronized Added add(String url, String title, MediaCandidate video) {
    sameAs = -1;
    List<String> valid = BatchPlan.pageUrls(url);
    if (valid.size() != 1) return Added.INVALID;
    String clean = valid.get(0);
    String key = BatchPlan.pageKey(clean);
    int existing = -1;
    for (int i = 0; i < pages.size(); i++) if (BatchPlan.pageKey(pages.get(i).url).equals(key)) existing = i;
    if (video != null)
      for (int i = 0; i < pages.size(); i++) {
        MediaCandidate other = pages.get(i).video;
        if (i != existing && other != null && other.getIdentityKey().equals(video.getIdentityKey())) {
          sameAs = i;
          return Added.SAME_VIDEO;
        }
      }
    String name = title == null ? "" : title.trim();
    if (existing >= 0) {
      Page old = pages.get(existing);
      if (video == null || (old.video != null && old.video.getIdentityKey().equals(video.getIdentityKey())))
        return Added.DUPLICATE;
      pages.set(existing, new Page(old.url, name.isEmpty() ? old.title : name, video));
      return Added.UPDATED;
    }
    pages.add(new Page(clean, name, video));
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
