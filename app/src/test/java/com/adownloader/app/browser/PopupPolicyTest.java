package com.adownloader.app.browser;

import static org.junit.Assert.*;

import android.content.Context;
import androidx.test.core.app.ApplicationProvider;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** Always-allow / always-block rules for new windows, from the prompt and from settings. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class PopupPolicyTest {
  private PopupPolicy policy;

  @Before
  public void open() {
    Context context = ApplicationProvider.getApplicationContext();
    context.getSharedPreferences("popup_policy", 0).edit().clear().commit();
    policy = new PopupPolicy(context);
  }

  @Test
  public void typedSitesBecomeRuleKeys() {
    assertEquals("example.com", PopupPolicy.siteKey(" Example.COM "));
    assertEquals("www.example.com", PopupPolicy.siteKey("www.example.com/watch?v=1"));
    assertEquals("https://example.com", PopupPolicy.siteKey("https://Example.com/path"));
    assertEquals("http://host.test:8080", PopupPolicy.siteKey("http://host.test:8080/x"));
    assertEquals("host.test:8080", PopupPolicy.siteKey("host.test:8080"));
    assertNull(PopupPolicy.siteKey(""));
    assertNull(PopupPolicy.siteKey("not a site"));
    assertNull(PopupPolicy.siteKey("localhost"));
    assertNull(PopupPolicy.siteKey("ftp://example.com"));
    assertNull(PopupPolicy.siteKey("javascript:alert(1)"));
  }

  @Test
  public void promptRulesMatchTheirOriginAndTypedHostsCoverBothSchemes() {
    assertNull("no rule: ask", policy.rule("https://ask.test"));
    policy.set("https://ads.test", PopupPolicy.Rule.BLOCK);
    assertEquals(PopupPolicy.Rule.BLOCK, policy.rule("https://ads.test"));
    assertNull("an origin rule is for that origin only", policy.rule("http://ads.test"));
    policy.set("video.test", PopupPolicy.Rule.ALLOW);
    assertEquals(PopupPolicy.Rule.ALLOW, policy.rule("https://video.test"));
    assertEquals(PopupPolicy.Rule.ALLOW, policy.rule("http://video.test"));
    assertNull("not a different site", policy.rule("https://sub.video.test"));
    policy.set("https://video.test", PopupPolicy.Rule.BLOCK);
    assertEquals("the exact origin wins", PopupPolicy.Rule.BLOCK, policy.rule("https://video.test"));
    policy.set("port.test:8080", PopupPolicy.Rule.BLOCK);
    assertEquals(PopupPolicy.Rule.BLOCK, policy.rule("http://port.test:8080"));
    assertNull(policy.rule("http://port.test"));
    assertEquals(4, policy.all().size());
    policy.remove("video.test");
    assertNull(policy.rule("http://video.test"));
  }

  @Test
  public void grantsSavedByEarlierVersionsStillAllow() {
    ApplicationProvider.getApplicationContext()
        .getSharedPreferences("popup_policy", 0)
        .edit()
        .putBoolean("https://old.test", true)
        .commit();
    assertEquals(PopupPolicy.Rule.ALLOW, policy.rule("https://old.test"));
    assertEquals("https://old.test", PopupPolicy.origin("https://OLD.test/page?x=1"));
  }
}
