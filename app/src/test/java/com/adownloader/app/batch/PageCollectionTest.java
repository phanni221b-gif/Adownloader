package com.adownloader.app.batch;

import static org.junit.Assert.*;

import com.adownloader.app.MediaCandidate;
import java.util.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** Pages collected while browsing, and how a page's own video is told apart from a shared one. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class PageCollectionTest {
  private static MediaCandidate video(String url, String page) {
    return new MediaCandidate(url, MediaCandidate.MediaType.VIDEO, "test", page, Collections.emptyMap(), 1);
  }

  @Test
  public void pagesKeepOrderAndTheirDetectedVideo() {
    PageCollection c = new PageCollection();
    String p1 = "https://site.test/video.php?slug=a&ep=1", p2 = "https://site.test/video.php?slug=a&ep=2";
    assertEquals(PageCollection.Added.ADDED, c.add(p1, "Episode 1", video("https://cdn.test/1.mp4", p1)));
    assertEquals(PageCollection.Added.ADDED, c.add(p2, "", null));
    assertEquals(PageCollection.Added.INVALID, c.add("about:blank", "", null));
    List<PageCollection.Page> pages = c.pages();
    assertEquals(2, pages.size());
    assertEquals("Episode 1", pages.get(0).label());
    assertEquals("https://cdn.test/1.mp4", pages.get(0).video.getUrl());
    assertNull("address only: resolved when the batch starts", pages.get(1).video);
    assertEquals("video.php", pages.get(1).label());
  }

  @Test
  public void severalVideosOfOnePageButEachVideoAndAddressOnce() {
    PageCollection c = new PageCollection();
    String p = "https://site.test/watch/7";
    assertEquals(PageCollection.Added.ADDED, c.add(p, "", null));
    assertEquals(PageCollection.Added.DUPLICATE, c.add(p + "#t=3", "", null));
    // A page whose episodes switch without a new address: each picked video is its own entry.
    assertEquals(PageCollection.Added.ADDED, c.add(p, "Seven A", video("https://cdn.test/7a.mp4", p)));
    assertEquals(PageCollection.Added.ADDED, c.add(p, "Seven B", video("https://cdn.test/7b.mp4", p)));
    assertEquals(PageCollection.Added.SAME_VIDEO, c.add(p, "", video("https://cdn.test/7a.mp4", p)));
    assertEquals(1, c.sameAs());
    assertEquals(3, c.size());
    assertEquals("Seven B", c.pages().get(2).label());
  }

  @Test
  public void theSameVideoOnAnotherPageIsReported() {
    PageCollection c = new PageCollection();
    MediaCandidate shared = video("https://cdn.test/promo.mp4", "https://site.test/1");
    assertEquals(PageCollection.Added.ADDED, c.add("https://site.test/1", "", shared));
    assertEquals(
        PageCollection.Added.SAME_VIDEO,
        c.add("https://site.test/2", "", video("https://cdn.test/promo.mp4", "https://site.test/2")));
    assertEquals(0, c.sameAs());
    assertEquals(1, c.size());
  }

  @Test
  public void aVideoChosenForAnotherPageOfTheBatchRanksBelowThePagesOther() {
    MediaCandidate promo = video("https://cdn.test/promo.mp4?p=1", "https://site.test/2");
    MediaCandidate own = video("https://cdn.test/episode-2.mp4", "https://site.test/2");
    List<MediaCandidate> found = List.of(promo, own);
    assertSame(own, PageResolver.choose(found, Set.of(PageResolver.mediaPath(promo.getUrl()))));
    assertSame(promo, PageResolver.choose(found, Set.of(PageResolver.mediaPath(own.getUrl()))));
    // Only the shared video on the page: still chosen (the content check after download decides).
    assertSame(promo, PageResolver.choose(List.of(promo), Set.of(PageResolver.mediaPath(promo.getUrl()))));
    // Real videos that differ only by query are different videos.
    assertNotEquals(
        PageResolver.mediaPath("https://cdn.test/stream?id=1"), PageResolver.mediaPath("https://cdn.test/stream?id=2"));
  }
}
