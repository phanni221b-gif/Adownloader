package com.adownloader.app.media;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SiteTitlesTest {
  @Test
  public void aTitleOfTwoPagesOfOneSiteIsSiteWide() {
    SiteTitles.clear();
    String a = "https://site.test/?_Action=items&items_id=1", b = "https://site.test/?_Action=items&items_id=2";
    SiteTitles.seen(a, "사이트 공통 제목");
    assertFalse(SiteTitles.shared(a, "사이트 공통 제목"));
    SiteTitles.seen(a + "#x", "사이트 공통 제목");
    assertFalse("the same page again is not another post", SiteTitles.shared(a, "사이트 공통 제목"));
    SiteTitles.seen(b, "사이트  공통 제목");
    assertTrue(SiteTitles.shared(a, "사이트 공통 제목"));
    SiteTitles.seen("https://other.test/1", "게시물");
    SiteTitles.seen("https://site.test/3", "게시물");
    assertFalse("other sites do not count", SiteTitles.shared("https://site.test/3", "게시물"));
  }
}
