package com.adownloader.app;

import static org.junit.Assert.*;

import android.app.*;
import android.content.*;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import com.adownloader.app.ui.DownloadHistory;
import java.io.*;
import java.lang.reflect.Field;
import java.util.*;
import org.json.JSONObject;
import org.junit.*;
import org.junit.runner.RunWith;
import org.mozilla.geckoview.GeckoView;

/**
 * Real UI navigation and screenshots backed by actual downloaded synthetic video, no invented media
 * facts.
 */
@RunWith(AndroidJUnit4.class)
public class UiFlowTest {
  private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
  private final UiDevice device = UiDevice.getInstance(instrumentation);
  private final Context context = instrumentation.getTargetContext();
  private DownloadIntegrationTest server;
  private String base;
  private MainActivity activity;

  @Before
  public void setup() throws Exception {
    server = new DownloadIntegrationTest();
    server.start();
    Field field = DownloadIntegrationTest.class.getDeclaredField("base");
    field.setAccessible(true);
    base = (String) field.get(server);
    context.getSharedPreferences("popup_policy", 0).edit().clear().commit();
    context
        .getSharedPreferences("appearance", 0)
        .edit()
        .putInt("theme", AppCompatDelegate.MODE_NIGHT_NO)
        .commit();
    com.adownloader.app.jobs.DownloadJobs jobs = com.adownloader.app.jobs.DownloadJobs.get(context);
    java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(1);
    jobs.whenReady(ready::countDown);
    assertTrue(ready.await(15, java.util.concurrent.TimeUnit.SECONDS));
    for (com.adownloader.app.jobs.DownloadJobStore.State terminal :
        new com.adownloader.app.jobs.DownloadJobStore.State[] {
          com.adownloader.app.jobs.DownloadJobStore.State.COMPLETED,
          com.adownloader.app.jobs.DownloadJobStore.State.FAILED,
          com.adownloader.app.jobs.DownloadJobStore.State.CANCELED
        }) jobs.store.clearTerminal(terminal);
    context.getSharedPreferences("downloads", 0).edit().clear().commit();
    instrumentation
        .getUiAutomation()
        .executeShellCommand("pm grant com.adownloader.app android.permission.POST_NOTIFICATIONS")
        .close();
    activity =
        (MainActivity)
            instrumentation.startActivitySync(
                new Intent(context, MainActivity.class)
                    .setData(Uri.parse(base + "index.html"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    instrumentation.waitForIdleSync();
    waitDetected();
  }

  @After
  public void teardown() throws Exception {
    if (activity != null) instrumentation.runOnMainSync(activity::finish);
    server.stop();
    if (Build.FINGERPRINT.contains("generic") || Build.HARDWARE.contains("ranchu")) {
      device.executeShellCommand("wm size reset");
      device.executeShellCommand("wm density reset");
    }
  }

  private UiObject2 view(String id) {
    UiObject2 object = device.wait(Until.findObject(By.res("com.adownloader.app", id)), 15000);
    assertNotNull("Missing UI control " + id, object);
    return object;
  }

  private void tab(String name) {
    UiObject2 item = device.wait(Until.findObject(By.res("com.adownloader.app", name)), 10000);
    assertNotNull(item);
    item.click();
    device.waitForIdle();
  }

  private void waitDetected() throws Exception {
    long deadline = System.currentTimeMillis() + 60000;
    boolean[] found = {false};
    while (System.currentTimeMillis() < deadline) {
      instrumentation.runOnMainSync(
          () -> {
            TextView action = activity.findViewById(R.id.media_action);
            found[0] = action != null && action.getText().toString().matches("[1-9][0-9]*");
          });
      if (found[0]) return;
      Thread.sleep(200);
    }
    fail("No Gecko media detection");
  }

  private Object session() {
    final Object[] session = {null};
    instrumentation.runOnMainSync(
        () ->
            session[0] =
                ((GeckoView)
                        ((android.widget.FrameLayout) activity.findViewById(R.id.gecko_host))
                            .getChildAt(0))
                    .getSession());
    return session[0];
  }

  private void navigate(String url) throws Exception {
    view("address_bar").click();
    device.waitForIdle();
    Thread.sleep(600);
    view("address_bar").setText(url);
    device.waitForIdle();
    instrumentation.runOnMainSync(
        () ->
            assertTrue(
                "Address retains native focus while typing",
                activity.findViewById(R.id.address_bar).hasFocus()));
    device.pressEnter();
    long deadline = System.currentTimeMillis() + 15000;
    while (System.currentTimeMillis() < deadline) {
      if (view("address_bar").getText().equals(MainActivity.displayUrl(url)) && canGoBack()) {
        Thread.sleep(250);
        return;
      }
      Thread.sleep(100);
    }
    snapshot("navigation-failed");
    Field location = MainActivity.class.getDeclaredField("currentUrl");
    location.setAccessible(true);
    fail(
        "Address navigation failed: input="
            + view("address_bar").getText()
            + ", actual="
            + location.get(activity)
            + ", back="
            + canGoBack());
  }

  /** Phone widths have no back/forward buttons: system back and the menu replace them. */
  private boolean canGoBack() throws Exception {
    Field field = MainActivity.class.getDeclaredField("canBack");
    field.setAccessible(true);
    boolean[] value = new boolean[1];
    instrumentation.runOnMainSync(
        () -> {
          try {
            value[0] = field.getBoolean(activity);
          } catch (IllegalAccessException e) {
            throw new AssertionError(e);
          }
        });
    return value[0];
  }

  private void goBack() {
    device.pressBack();
  }

  private void goForward() {
    view("browser_menu").click();
    UiObject2 item = device.wait(Until.findObject(By.text("앞으로")), 5000);
    assertNotNull("Forward is in the browser menu on compact widths", item);
    item.click();
  }

  private void snapshot(String name) throws Exception {
    device.waitForIdle();
    device.wait(Until.gone(By.res("com.adownloader.app", "snackbar_text")), 4000);
    Thread.sleep(300);
    File folder = new File(context.getExternalFilesDir(null), "ui-proof");
    folder.mkdirs();
    File image = new File(folder, name + ".png"), hierarchy = new File(folder, name + ".xml");
    Bitmap bitmap = instrumentation.getUiAutomation().takeScreenshot();
    assertNotNull(bitmap);
    try (OutputStream out = new FileOutputStream(image)) {
      bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
    }
    bitmap.recycle();
    device.dumpWindowHierarchy(hierarchy);
    device.executeShellCommand("mkdir -p /sdcard/Download/Adownloader-ui-proof");
    device.executeShellCommand(
        "cp " + image.getAbsolutePath() + " /sdcard/Download/Adownloader-ui-proof/");
    device.executeShellCommand(
        "cp " + hierarchy.getAbsolutePath() + " /sdcard/Download/Adownloader-ui-proof/");
  }

  private void safeInsets() {
    instrumentation.runOnMainSync(
        () -> {
          View root = activity.findViewById(R.id.app_root);
          android.graphics.Insets safe =
              activity
                  .getWindow()
                  .getDecorView()
                  .getRootWindowInsets()
                  .getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
          assertTrue(root.getPaddingTop() >= safe.top);
          assertTrue(root.getPaddingBottom() >= safe.bottom);
          assertTrue(root.getPaddingLeft() >= safe.left);
          assertTrue(root.getPaddingRight() >= safe.right);
        });
  }

  private void theme(String label) throws Exception {
    tab("nav_settings");
    new UiScrollable(new UiSelector().scrollable(true))
        .scrollIntoView(new UiSelector().resourceId("com.adownloader.app:id/setting_theme"));
    view("setting_theme").click();
    UiObject2 choice = device.wait(Until.findObject(By.text(label)), 5000);
    assertNotNull(choice);
    choice.click();
    device.waitForIdle();
    Thread.sleep(500);
  }

  @Test
  public void addressEntryNavigationAndPublicSearch() throws Exception {
    navigate(base + "second.html");
    assertTrue(canGoBack());
    goBack();
    device.waitForIdle();
    Thread.sleep(500);
    assertEquals(base + "index.html", view("address_bar").getText());
    goForward();
    device.waitForIdle();
    Thread.sleep(500);
    assertEquals(base + "second.html", view("address_bar").getText());
    view("browser_refresh").click();
    waitDetected();
    tab("nav_browser");
    navigate("https://example.com/");
    Thread.sleep(2000);
    snapshot("public-https-example");
    view("address_bar").click();
    device.waitForIdle();
    Thread.sleep(600);
    view("address_bar").setText("Adownloader");
    device.waitForIdle();
    device.pressEnter();
    Thread.sleep(3500);
    assertTrue(
        "Search input navigates to Google",
        // The idle address bar shows the short form (no https://www.).
        view("address_bar").getText().startsWith("google.com/"));
    snapshot("public-search");
  }

  @Test
  public void screensKeepSessionDownloadAndLibraryPersistWithAdaptiveThemes() throws Exception {
    Object original = session();
    snapshot("phone-light-browser");
    safeInsets();
    tab("nav_downloads");
    snapshot("phone-light-downloads-empty");
    tab("nav_browser");
    assertSame(original, session());
    assertEquals(base + "index.html", view("address_bar").getText());

    view("media_action").click();
    view("sheet_title");
    snapshot("phone-light-media-sheet");
    view("media_download").click();
    view("action_confirm").click();
    long deadline = System.currentTimeMillis() + 45000;
    JSONObject completed = null;
    while (System.currentTimeMillis() < deadline) {
      for (JSONObject item : DownloadHistory.read(context))
        if (DownloadHistory.done(item)
            && item.optLong("created") > System.currentTimeMillis() - 60000) completed = item;
      if (completed != null) break;
      Thread.sleep(250);
    }
    assertNotNull("UI download must complete", completed);
    tab("nav_downloads");
    Thread.sleep(500);
    snapshot("phone-light-downloads");
    assertTrue(device.hasObject(By.textContains(completed.optString("name"))));
    // The merge tab lists only what the user put there.
    assertEquals(1, com.adownloader.app.ui.MergeWorkspace.addSaved(context, java.util.Collections.singletonList(completed)));
    tab("nav_library");
    Thread.sleep(500);
    snapshot("phone-light-library");
    IntentFilter openFilter = new IntentFilter(Intent.ACTION_VIEW);
    openFilter.addDataType("video/*");
    openFilter.addDataScheme("content");
    Instrumentation.ActivityMonitor monitor =
        instrumentation.addMonitor(
            openFilter, new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true);
    view("library_thumbnail").click();
    Thread.sleep(300);
    assertTrue("External ACTION_VIEW must be used", monitor.getHits() > 0);
    instrumentation.removeMonitor(monitor);
    tab("nav_settings");
    snapshot("phone-light-settings");
    theme("다크");
    instrumentation.runOnMainSync(
        () ->
            assertEquals(
                Configuration.UI_MODE_NIGHT_YES,
                activity.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK));
    assertSame(original, session());
    snapshot("phone-dark-settings");
    tab("nav_downloads");
    snapshot("phone-dark-downloads");
    tab("nav_library");
    snapshot("phone-dark-library");
    tab("nav_browser");
    assertSame(original, session());
    snapshot("phone-dark-browser");
    view("address_bar").click();
    device.waitForIdle();
    Thread.sleep(400);
    instrumentation.runOnMainSync(
        () -> {
          android.graphics.Rect rect = new android.graphics.Rect();
          activity.findViewById(R.id.address_bar).getGlobalVisibleRect(rect);
          assertTrue(rect.top >= activity.findViewById(R.id.app_root).getPaddingTop());
          assertTrue(rect.height() > 0);
        });
    snapshot("phone-dark-keyboard");
    device.pressBack();
    if (Build.HARDWARE.contains("ranchu") || Build.FINGERPRINT.contains("generic")) {
      device.executeShellCommand("wm size 1768x2208");
      device.executeShellCommand("wm density 320");
      Thread.sleep(800);
      assertSame(original, session());
      safeInsets();
      tab("nav_downloads");
      snapshot("fold-dark-downloads");
      tab("nav_library");
      snapshot("fold-dark-library");
      tab("nav_settings");
      snapshot("fold-dark-settings");
      tab("nav_browser");
      snapshot("fold-dark-browser");
      view("media_action").click();
      snapshot("fold-dark-media-sheet");
      device.executeShellCommand("wm size 2208x1768");
      Thread.sleep(800);
      snapshot("fold-dark-media-sheet-landscape");
      android.graphics.Rect sheet = view("design_bottom_sheet").getVisibleBounds();
      assertTrue(
          "Sheet remains bounded after rotation",
          sheet.height() <= device.getDisplayHeight() * 0.9f);
      assertTrue("Sheet width stays capped", sheet.width() <= 1280);
      device.pressBack();
      safeInsets();
      snapshot("fold-dark-landscape");
      assertSame(original, session());
      theme("라이트");
      snapshot("fold-light-settings");
      tab("nav_downloads");
      snapshot("fold-light-downloads");
      tab("nav_library");
      snapshot("fold-light-library");
      tab("nav_browser");
      snapshot("fold-light-browser");
    }
    String uri = completed.optString("uri");
    instrumentation.runOnMainSync(activity::finish);
    activity =
        (MainActivity)
            instrumentation.startActivitySync(
                new Intent(context, MainActivity.class)
                    .setData(Uri.parse(base + "index.html"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    tab("nav_library");
    Thread.sleep(500);
    assertTrue(
        "History must persist across Activity restart",
        DownloadHistory.read(context).stream().anyMatch(row -> uri.equals(row.optString("uri"))));
    snapshot("library-after-relaunch");
  }

  @Test
  public void popupBlockOnceAndInitiatingSiteGrant() throws Exception {
    Object original = session();
    snapshot("popup-browser");
    for (int action = 0; action < 3; action++) {
      if (action > 0) Thread.sleep(2600); // Respect the UI's repeated-popup debounce window.
      // Exercise the frozen browser listener boundary; Gecko's virtual DOM is not exposed to
      // UiAutomator.
      instrumentation.runOnMainSync(() -> activity.onPopupRequested(base + "popup.html"));
      view("action_title");
      if (action == 0) {
        snapshot("popup-block");
        view("action_cancel").click();
        assertEquals(base + "index.html", view("address_bar").getText());
      } else {
        view(action == 1 ? "action_confirm" : "action_extra").click();
        Thread.sleep(500);
        assertEquals(base + "popup.html", view("address_bar").getText());
        goBack();
        Thread.sleep(500);
      }
    }
    assertTrue(
        context
            .getSharedPreferences("popup_policy", 0)
            .getBoolean("http://127.0.0.1:" + Uri.parse(base).getPort(), false));
    instrumentation.runOnMainSync(() -> activity.onPopupRequested(base + "popup.html"));
    Thread.sleep(500);
    assertEquals(base + "popup.html", view("address_bar").getText());
    assertFalse(device.hasObject(By.res("com.adownloader.app", "action_title")));
    assertSame(original, session());
    tab("nav_settings");
    view("setting_popups").click();
    snapshot("popup-site-management");
    device.pressBack();
  }

  @Test
  public void popupAlwaysBlockAndSiteManagementInSettings() throws Exception {
    String origin = "http://127.0.0.1:" + Uri.parse(base).getPort();
    var policy = new com.adownloader.app.browser.PopupPolicy(context);
    instrumentation.runOnMainSync(() -> activity.onPopupRequested(base + "popup.html"));
    var always = view("action_extra2");
    assertEquals("이 사이트에서 항상 거부", always.getText());
    assertEquals("이 사이트에서 항상 허용", view("action_extra").getText());
    snapshot("popup-always-block");
    always.click();
    Thread.sleep(500);
    assertEquals(base + "index.html", view("address_bar").getText());
    assertEquals(com.adownloader.app.browser.PopupPolicy.Rule.BLOCK, policy.rule(origin));
    // Blocked from now on: nothing opens and nothing is asked.
    Thread.sleep(2600);
    instrumentation.runOnMainSync(() -> activity.onPopupRequested(base + "popup.html"));
    Thread.sleep(800);
    assertFalse(device.hasObject(By.res("com.adownloader.app", "action_title")));
    assertEquals(base + "index.html", view("address_bar").getText());

    // Settings: the rule is listed, can be switched and deleted, and sites can be added.
    tab("nav_settings");
    view("setting_popups").click();
    assertTrue(device.wait(Until.hasObject(By.text(origin)), 5000));
    assertTrue(device.hasObject(By.text("항상 거부")));
    device.findObject(By.text("허용으로 바꾸기")).click();
    assertTrue(device.wait(Until.hasObject(By.text("항상 허용")), 5000));
    assertEquals(com.adownloader.app.browser.PopupPolicy.Rule.ALLOW, policy.rule(origin));
    view("popup_site_add").click();
    var input = view("popup_site_input");
    input.setText("ads.example.com");
    view("popup_site_block").click();
    device.findObject(By.text("추가")).click();
    assertTrue(device.wait(Until.hasObject(By.text("ads.example.com")), 5000));
    assertEquals(com.adownloader.app.browser.PopupPolicy.Rule.BLOCK, policy.rule("https://ads.example.com"));
    assertEquals(com.adownloader.app.browser.PopupPolicy.Rule.BLOCK, policy.rule("http://ads.example.com"));
    snapshot("popup-site-management-rules");
    // An invalid entry is refused and nothing is added.
    view("popup_site_add").click();
    view("popup_site_input").setText("not a site");
    device.findObject(By.text("추가")).click();
    assertTrue(device.hasObject(By.res("com.adownloader.app", "popup_site_input")));
    device.findObject(By.text("취소")).click();
    assertEquals(2, policy.all().size());
    device.waitForIdle();
    // The "삭제" button in the row that shows this site.
    UiObject2 title = device.wait(Until.findObject(By.text(origin)), 5000);
    assertNotNull(title);
    UiObject2 row = title.getParent().getParent();
    UiObject2 delete = row.findObject(By.text("삭제"));
    assertNotNull("delete button in the row of " + origin, delete);
    delete.click();
    assertTrue(device.wait(Until.gone(By.text(origin)), 5000));
    assertNull(policy.rule(origin));
    assertEquals(1, policy.all().size());
    device.pressBack();
  }

  @Test
  public void failedDownloadOpensOriginalPageAndRetainsRetry() throws Exception {
    var store = com.adownloader.app.jobs.DownloadJobs.get(context).store;
    String originalPage = base + "second.html";
    long id =
        store.enqueue(
            "failed-page-" + UUID.randomUUID(),
            "HLS",
            "Failed source fixture",
            "127.0.0.1",
            new JSONObject().put("url", base + "playlist.m3u8").put("page", originalPage));
    try {
      store.state(id, com.adownloader.app.jobs.DownloadJobStore.State.FAILED, "NETWORK");
      tab("nav_downloads");
      var page = view("item_open");
      assertEquals("페이지 열기", page.getText());
      assertEquals("재시도", view("item_primary").getText());
      page.click();
      assertTrue(
          device.wait(
              Until.hasObject(By.res("com.adownloader.app", "address_bar").text(originalPage)),
              15000));
      assertEquals(com.adownloader.app.jobs.DownloadJobStore.State.FAILED, store.get(id).state);
    } finally {
      store.clearFailedOrCanceled(id);
    }
  }

  @Test
  public void cleanupMenuConfirmsFailedCanceledAndBlockedAndCancelKeepsRecords() throws Exception {
    var jobs = com.adownloader.app.jobs.DownloadJobs.get(context);
    var store = jobs.store;
    var states =
        List.of(
            com.adownloader.app.jobs.DownloadJobStore.State.FAILED,
            com.adownloader.app.jobs.DownloadJobStore.State.FAILED,
            com.adownloader.app.jobs.DownloadJobStore.State.CANCELED,
            com.adownloader.app.jobs.DownloadJobStore.State.CANCELED,
            com.adownloader.app.jobs.DownloadJobStore.State.PAUSED,
            com.adownloader.app.jobs.DownloadJobStore.State.NEEDS_REFRESH,
            com.adownloader.app.jobs.DownloadJobStore.State.COMPLETED);
    List<Long> ids = new ArrayList<>();
    try {
      for (var state : states) {
        long id =
            store.enqueue(
                "cleanup-ui-" + UUID.randomUUID(),
                "VIDEO",
                "정리 테스트 " + state,
                "fixture.test",
                new JSONObject()
                    .put("url", "https://fixture.test/cleanup")
                    .put("headers", new JSONObject()));
        store.state(id, state, "");
        ids.add(id);
      }
      tab("nav_downloads");
      assertTrue(device.wait(Until.hasObject(By.text("정리 테스트 COMPLETED")), 10000));
      long until;
      view("download_menu").click();
      var option = device.wait(Until.findObject(By.text("실패·취소 기록 정리")), 5000);
      assertNotNull(option);
      option.click();
      // Failed, canceled and blocked (NEEDS_REFRESH, counted as failures in the list): 5.
      assertTrue(device.wait(Until.hasObject(By.textContains("기록 5개를 정리할까요?")), 5000));
      snapshot("cleanup-failed-canceled-confirm");
      view("action_cancel").click();
      for (long id : ids) assertNotNull(store.get(id));
      view("download_menu").click();
      option = device.wait(Until.findObject(By.text("실패·취소 기록 정리")), 5000);
      assertNotNull(option);
      option.click();
      view("action_confirm").click();
      until = System.currentTimeMillis() + 10000;
      while (System.currentTimeMillis() < until && store.get(ids.get(0)) != null) Thread.sleep(50);
      for (int i = 0; i < ids.size(); i++) {
        var state = states.get(i);
        boolean removed = state != com.adownloader.app.jobs.DownloadJobStore.State.PAUSED
            && state != com.adownloader.app.jobs.DownloadJobStore.State.COMPLETED;
        if (removed) assertNull(store.get(ids.get(i)));
        else assertEquals(state, store.get(ids.get(i)).state);
      }
      snapshot("cleanup-failed-canceled-result");
    } finally {
      for (long id : ids) {
        var job = store.get(id);
        if (job == null) continue;
        if (job.state == com.adownloader.app.jobs.DownloadJobStore.State.COMPLETED)
          store.getWritableDatabase().delete("jobs", "id=?", new String[] {"" + id});
        else {
          store.state(id, com.adownloader.app.jobs.DownloadJobStore.State.CANCELED, "");
          store.clearFailedOrCanceled(id);
        }
      }
    }
  }
}
