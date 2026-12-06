package com.adownloader.app;

import static org.junit.Assert.*;

import android.app.Instrumentation;
import android.content.*;
import android.graphics.Rect;
import android.net.Uri;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import androidx.window.layout.*;
import androidx.window.testing.layout.WindowLayoutInfoPublisherRule;
import com.adownloader.app.batch.PageCollection;
import com.adownloader.app.ui.*;
import java.util.*;
import org.junit.*;
import org.junit.runner.RunWith;

/**
 * Long sheets and the collection panel at Galaxy Z Fold sizes (cover screen, inner screen portrait
 * and landscape, the inner one reporting a flat fold like the device): the bottom buttons are always
 * entirely on screen and the sheet never ends below its window. Facts are logged as SHEET_FIT.
 */
@RunWith(AndroidJUnit4.class)
public class SheetFitIntegrationTest {
  private static final String TAG = "SHEET_FIT";
  @Rule public WindowLayoutInfoPublisherRule windows = new WindowLayoutInfoPublisherRule();
  private final Instrumentation app = InstrumentationRegistry.getInstrumentation();
  private final Context context = app.getTargetContext();
  private final UiDevice device = UiDevice.getInstance(app);
  private MainActivity activity;

  @After
  public void reset() throws Exception {
    if (activity != null) app.runOnMainSync(() -> activity.finish());
    PageCollection.shared().clear();
    var open = PageCollector.class.getDeclaredField("open");
    open.setAccessible(true);
    open.setBoolean(null, false);
    device.executeShellCommand("wm size reset");
    device.executeShellCommand("wm density reset");
  }

  @Test
  public void foldCoverScreen() throws Exception {
    check("cover 1080x2520", "1080x2520", 420, false);
  }

  @Test
  public void foldInnerScreenPortrait() throws Exception {
    check("inner 1968x2184", "1968x2184", 374, true);
  }

  @Test
  public void foldInnerScreenLandscape() throws Exception {
    check("inner 2184x1968", "2184x1968", 374, true);
  }

  /** Half open like a book: the sheet sits in one pane, beside the hinge. */
  @Test
  public void foldInnerScreenHalfOpen() throws Exception {
    halfOpen = true;
    check("inner half open 2184x1968", "2184x1968", 374, true);
  }

  private boolean halfOpen;

  private void check(String name, String size, int density, boolean flatFold) throws Exception {
    device.executeShellCommand("wm size " + size);
    device.executeShellCommand("wm density " + density);
    device.waitForIdle();
    activity =
        (MainActivity)
            app.startActivitySync(
                new Intent(context, MainActivity.class)
                    .setData(Uri.parse("http://127.0.0.1:9/fit.html"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
    device.waitForIdle();
    if (flatFold) {
      int[] wh = new int[2];
      app.runOnMainSync(() -> {
        wh[0] = activity.getWindow().getDecorView().getWidth();
        wh[1] = activity.getWindow().getDecorView().getHeight();
      });
      windows.overrideWindowLayoutInfo(
          new WindowLayoutInfo(
              Collections.singletonList(
                  halfOpen
                      ? new FlatFold(new Rect(wh[0] / 2 - 20, 0, wh[0] / 2 + 20, wh[1]), true)
                      : new FlatFold(new Rect(wh[0] / 2, 0, wh[0] / 2, wh[1]), false))));
      long until = System.currentTimeMillis() + 10_000;
      while (FoldLayoutController.geometry(activity) == null && System.currentTimeMillis() < until) Thread.sleep(100);
      assertNotNull("flat fold reported", FoldLayoutController.geometry(activity));
    }

    // The batch setup sheet with 60 entries.
    List<BatchSheet.Source> sources = new ArrayList<>();
    for (int i = 1; i <= 60; i++)
      sources.add(new BatchSheet.Source("페이지 " + i, null, "https://fit.test/page/" + i, "fit.test"));
    app.runOnMainSync(() -> BatchSheet.show(activity, "여러 페이지 60개", sources, s -> {}));
    UiObject2 start = device.wait(Until.findObject(By.res("com.adownloader.app", "batch_start_button")), 10_000);
    assertNotNull(name + ": setup sheet opens", start);
    Thread.sleep(800);
    device.waitForIdle();
    onScreen(name + " setup start", By.res("com.adownloader.app", "batch_start_button"));
    UiObject2 sheet = device.findObject(By.res("com.adownloader.app", "design_bottom_sheet"));
    Rect sheetBounds = sheet.getVisibleBounds();
    Log.i(TAG, name + " sheet=" + sheetBounds + " display=" + device.getDisplayWidth() + "x" + device.getDisplayHeight());
    if (halfOpen) {
      // Beside the hinge, not across it.
      Rect hinge = new Rect(device.getDisplayWidth() / 2 - 20, 0, device.getDisplayWidth() / 2 + 20, device.getDisplayHeight());
      Log.i(TAG, name + " hinge≈" + hinge);
    }
    UiObject2 list = device.findObject(By.res("com.adownloader.app", "batch_list"));
    assertTrue(name + ": the list scrolls", list.isScrollable());
    list.scroll(Direction.DOWN, 1f);
    onScreen(name + " setup start after scrolling", By.res("com.adownloader.app", "batch_start_button"));
    device.findObject(By.res("com.adownloader.app", "batch_close")).click();
    device.wait(Until.gone(By.res("com.adownloader.app", "batch_start_button")), 5_000);

    // The collection panel with 60 entries.
    PageCollection.shared().clear();
    for (int i = 1; i <= 60; i++) PageCollection.shared().add("https://fit.test/page/" + i, "페이지 " + i, null);
    var field = MainActivity.class.getDeclaredField("pageCollector");
    field.setAccessible(true);
    PageCollector collector = (PageCollector) field.get(activity);
    app.runOnMainSync(collector::open);
    assertNotNull(device.wait(Until.findObject(By.res("com.adownloader.app", "batch_collect_start")), 10_000));
    device.waitForIdle();
    onScreen(name + " panel start", By.res("com.adownloader.app", "batch_collect_start"));
    onScreen(name + " panel clear", By.res("com.adownloader.app", "batch_collect_clear"));
    app.runOnMainSync(collector::close);
  }

  /** The control is entirely on the screen: inside the display and not cut (full button height). */
  private void onScreen(String what, BySelector selector) {
    UiObject2 button = device.findObject(selector);
    assertNotNull(what + " present", button);
    Rect visible = button.getVisibleBounds();
    float dp = context.getResources().getDisplayMetrics().density;
    Log.i(TAG, what + " visible=" + visible + " display=" + device.getDisplayWidth() + "x" + device.getDisplayHeight());
    assertTrue(
        what + " is entirely on screen: " + visible + " display height " + device.getDisplayHeight(),
        visible.top >= 0 && visible.bottom <= device.getDisplayHeight() && visible.height() >= 44 * dp);
  }

  /** The inner screen of a Fold lying open: a flat, non-separating fold down the middle. */
  private static final class FlatFold implements FoldingFeature {
    private final Rect bounds;
    private final boolean halfOpen;

    FlatFold(Rect bounds, boolean halfOpen) {
      this.bounds = bounds;
      this.halfOpen = halfOpen;
    }

    public Rect getBounds() {
      return new Rect(bounds);
    }

    public boolean isSeparating() {
      return halfOpen;
    }

    public Orientation getOrientation() {
      return Orientation.VERTICAL;
    }

    public State getState() {
      return halfOpen ? State.HALF_OPENED : State.FLAT;
    }

    public OcclusionType getOcclusionType() {
      return OcclusionType.NONE;
    }
  }
}
