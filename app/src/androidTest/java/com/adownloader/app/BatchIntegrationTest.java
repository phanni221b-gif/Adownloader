package com.adownloader.app;

import static org.junit.Assert.*;

import android.app.Instrumentation;
import android.content.*;
import android.net.Uri;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import com.adownloader.app.browser.BrowserSessionManager;
import com.adownloader.app.download.CandidateAccess;
import com.adownloader.app.jobs.*;
import com.adownloader.app.media.MediaDetector;
import com.adownloader.app.tasks.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;

/**
 * Batch downloads on permitted, self-served pages: one page with several videos (started from the
 * media list's batch button) and several pages with one video each, including a page the server
 * refuses, a page whose video the server refuses, a page without video and a duplicate address.
 * Facts are logged as BATCH_FACTS.
 */
@RunWith(AndroidJUnit4.class)
public class BatchIntegrationTest {
  private static final String TAG = "BATCH_FACTS";
  private final Instrumentation app = InstrumentationRegistry.getInstrumentation();
  private final Context context = app.getTargetContext();
  private ServerSocket server;
  private ExecutorService network;
  private MainActivity activity;
  private int port;
  private volatile long slowClipMs, holdFirstUntilThirdBatch = -1;
  private int parallelBefore = -1;
  private final List<String> requests = Collections.synchronizedList(new ArrayList<>());

  @Before
  public void start() throws Exception {
    app.getUiAutomation().executeShellCommand("pm grant com.adownloader.app android.permission.POST_NOTIFICATIONS").close();
    CandidateAccess.clear();
    server = new ServerSocket(0, 32, InetAddress.getByName("0.0.0.0"));
    port = server.getLocalPort();
    network = Executors.newCachedThreadPool();
    network.execute(() -> {
      while (!server.isClosed())
        try {
          Socket socket = server.accept();
          network.execute(() -> serve(socket));
        } catch (IOException ignored) {
        }
    });
  }

  @After
  public void stop() throws Exception {
    if (activity != null) app.runOnMainSync(() -> activity.finish());
    // The page collection and its panel are kept for the process: start the next test without them.
    com.adownloader.app.batch.PageCollection.shared().clear();
    var open = com.adownloader.app.ui.PageCollector.class.getDeclaredField("open");
    open.setAccessible(true);
    open.setBoolean(null, false);
    var offered = com.adownloader.app.ui.PageCollector.class.getDeclaredField("offered");
    offered.setAccessible(true);
    ((Set<?>) offered.get(null)).clear();
    TaskManager tasks = TaskManager.get(context);
    DownloadJobs jobs = DownloadJobs.get(context);
    if (parallelBefore > 0) jobs.setParallelLimit(parallelBefore);
    for (TaskStore.Task t : tasks.store.tasks()) {
      for (TaskStore.Item i : tasks.store.items(t.id)) {
        if (t.kind == TaskStore.Kind.BATCH && i.job > 0) {
          DownloadJobStore.Job job = jobs.store.get(i.job);
          if (job != null && !job.uri.isEmpty())
            try {
              context.getContentResolver().delete(Uri.parse(job.uri), null, null);
            } catch (RuntimeException ignored) {
            }
          jobs.store.state(i.job, DownloadJobStore.State.CANCELED, "");
          jobs.store.cleanup(i.job);
        }
      }
      String output = t.settings.optString("output");
      if (!output.isEmpty())
        try {
          context.getContentResolver().delete(Uri.parse(output), null, null);
        } catch (RuntimeException ignored) {
        }
      tasks.store.delete(t.id);
    }
    jobs.store.clearTerminal(DownloadJobStore.State.CANCELED);
    server.close();
    network.shutdownNow();
    CandidateAccess.clear();
  }

  private String base() {
    return "http://127.0.0.1:" + port;
  }

  private void serve(Socket socket) {
    try (Socket client = socket) {
      BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.ISO_8859_1));
      String first = in.readLine();
      if (first == null) return;
      String path = first.split(" ")[1].replaceAll("\\?.*", "");
      String range = null;
      for (String line; (line = in.readLine()) != null && !line.isEmpty(); )
        if (line.toLowerCase(Locale.ROOT).startsWith("range:")) range = line.substring(6).trim();
      requests.add(path);
      String status = "200 OK", type = "text/html; charset=utf-8";
      byte[] body;
      if (path.equals("/multi.html"))
        body = html("<video src='/clip/0.mp4' preload='metadata'></video><video src='/clip/1.mp4' preload='metadata'></video><video src='/clip/2.mp4' preload='metadata'></video>");
      else if (path.matches("/page/[0-9]+\\.html"))
        body = html("<h1>Episode " + path.replaceAll("\\D", "") + "</h1><video src='/clip/" + path.replaceAll("\\D", "") + ".mp4' preload='metadata'></video>");
      else if (path.matches("/page/same-[a-z]\\.html"))
        // Different page, different media address, same bytes (like a clip every page carries).
        body = html("<video src='/same/" + path.charAt("/page/same-".length()) + ".mp4' preload='metadata'></video>");
      else if (path.equals("/page/media-blocked.html")) body = html("<video src='/forbidden/x.mp4' preload='metadata'></video>");
      else if (path.equals("/page/empty.html")) body = html("<p>No video on this page.</p>");
      else if (path.equals("/page/blocked.html") || path.startsWith("/forbidden/")) {
        status = "403 Forbidden";
        type = "text/plain";
        body = "forbidden".getBytes(StandardCharsets.UTF_8);
      } else if (path.matches("/same/[a-z]\\.mp4")) {
        type = "video/mp4";
        try (InputStream asset = app.getContext().getAssets().open("fixtures/merge/c5.mp4")) {
          body = asset.readAllBytes();
        }
        if (path.equals("/same/b.mp4")) {
          // The same video wrapped again: only the container's creation time differs (same size,
          // different bytes, identical samples), as when a server writes the file per request.
          int box = indexOf(body, "mvhd".getBytes(StandardCharsets.US_ASCII));
          for (int k = 0; k < 4; k++) body[box + 8 + k] = (byte) (0x5a + k);
        }
      } else if (path.matches("/clip/[0-9]+\\.mp4")) {
        // "/clip/12.mp4" → 12 (not "124": the 4 of "mp4" is a digit too).
        int n = Integer.parseInt(path.substring("/clip/".length(), path.length() - ".mp4".length()));
        if (n == 1 && holdFirstUntilThirdBatch > 0) holdFirstClip();
        if (slowClipMs > 0) Thread.sleep(slowClipMs);
        type = "video/mp4";
        try (InputStream asset = app.getContext().getAssets().open("fixtures/merge/c" + (n % 10) + ".mp4")) {
          body = asset.readAllBytes();
        }
      } else {
        status = "404 Not Found";
        type = "text/plain";
        body = new byte[0];
      }
      int start = 0, end = body.length - 1;
      if (range != null && status.startsWith("200") && type.equals("video/mp4")) {
        String[] bounds = range.replace("bytes=", "").split("-");
        start = Integer.parseInt(bounds[0]);
        if (bounds.length > 1 && !bounds[1].isEmpty()) end = Math.min(end, Integer.parseInt(bounds[1]));
        status = "206 Partial Content";
      }
      String header =
          "HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + Math.max(0, end - start + 1)
              + (type.equals("video/mp4") ? "\r\nAccept-Ranges: bytes" : "")
              + (status.startsWith("206") ? "\r\nContent-Range: bytes " + start + "-" + end + "/" + body.length : "")
              + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
      OutputStream out = client.getOutputStream();
      out.write(header.getBytes(StandardCharsets.US_ASCII));
      if (body.length > 0) out.write(body, start, end - start + 1);
      out.flush();
    } catch (Exception ignored) {
    }
  }

  /**
   * Holds every request for video 1 (at most 40 s) until video 3 (item number 4) has finished, so
   * completion order really differs from the numbers.
   */
  private void holdFirstClip() throws InterruptedException {
    TaskManager tasks = TaskManager.get(context);
    long batch = holdFirstUntilThirdBatch;
    long until = System.currentTimeMillis() + 40_000; // below the downloader's 45 s read timeout
    while (System.currentTimeMillis() < until) {
      TaskStore.Item first = null, third = null;
      for (TaskStore.Item i : tasks.store.items(batch)) {
        if (i.number == 1) first = i;
        if (i.number == 4) third = i;
      }
      // Every request for video 1 waits (the download can start before the item records its job).
      if (first == null) return;
      if (third != null && !TaskManager.WAITING.equals(third.state) && !TaskManager.CHECKING.equals(third.state)
          && !TaskManager.I_QUEUED.equals(third.state) && !TaskManager.DOWNLOADING.equals(third.state)) return;
      Thread.sleep(200);
    }
  }

  private static int indexOf(byte[] data, byte[] part) {
    outer:
    for (int i = 0; i + part.length <= data.length; i++) {
      for (int k = 0; k < part.length; k++) if (data[i + k] != part[k]) continue outer;
      return i;
    }
    throw new IllegalStateException("not found");
  }

  private static byte[] html(String inner) {
    return ("<!DOCTYPE html><meta charset='utf-8'><title>batch fixture</title>" + inner).getBytes(StandardCharsets.UTF_8);
  }

  private void launch(String path) {
    activity =
        (MainActivity)
            app.startActivitySync(
                new Intent(context, MainActivity.class)
                    .setData(Uri.parse(base() + path))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
  }

  private MediaDetector detector() throws Exception {
    var f = MainActivity.class.getDeclaredField("browser");
    f.setAccessible(true);
    return ((BrowserSessionManager) f.get(activity)).getDetector();
  }

  private void waitFor(String what, long ms, Callable<Boolean> done) throws Exception {
    long until = System.currentTimeMillis() + ms;
    while (System.currentTimeMillis() < until) {
      if (done.call()) return;
      Thread.sleep(250);
    }
    fail("timed out: " + what);
  }

  private TaskStore.Task newestBatch(TaskManager tasks) {
    for (TaskStore.Task t : tasks.store.tasks()) if (t.kind == TaskStore.Kind.BATCH) return t;
    return null;
  }

  private TaskStore.Task child(TaskManager tasks, long parent) {
    for (TaskStore.Task t : tasks.store.tasks()) if (t.parent == parent) return t;
    return null;
  }

  private static List<Integer> colours(Uri uri, int clips) throws Exception {
    List<Integer> out = new ArrayList<>();
    try (android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever()) {
      r.setDataSource(MergeFixtures.target(), uri);
      for (int i = 0; i < clips; i++) {
        android.graphics.Bitmap f = r.getFrameAtTime(i * 2_000_000L + 1_000_000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST);
        assertNotNull(f);
        out.add(MergeFixtures.nearest(f.getPixel(f.getWidth() / 2, f.getHeight() / 2)));
      }
    }
    return out;
  }

  private JSONObject facts(TaskManager tasks, long id) throws Exception {
    JSONArray items = new JSONArray();
    for (TaskStore.Item i : tasks.store.items(id))
      items.put(new JSONObject().put("number", i.number).put("state", i.state).put("error", i.error).put("percent", i.percent));
    TaskStore.Task t = tasks.store.task(id);
    return new JSONObject().put("state", t.state).put("phase", t.phase).put("percent", t.percent).put("items", items);
  }

  /** Where the address sheet, its "다음" button and the keyboard are on screen. */
  private int[] sheetGeometry(com.google.android.material.bottomsheet.BottomSheetDialog d) {
    int[] out = new int[4];
    app.runOnMainSync(
        () -> {
          android.view.View sheet = d.findViewById(com.google.android.material.R.id.design_bottom_sheet);
          android.view.View next = d.findViewById(R.id.batch_pages_next);
          android.view.View root = sheet.getRootView();
          int[] at = new int[2];
          sheet.getLocationOnScreen(at);
          out[0] = at[1];
          next.getLocationOnScreen(at);
          out[1] = at[1] + next.getHeight();
          android.view.WindowInsets insets = root.getRootWindowInsets();
          boolean keyboard = insets != null && insets.isVisible(android.view.WindowInsets.Type.ime());
          root.getLocationOnScreen(at);
          out[2] = keyboard ? at[1] + root.getHeight() - insets.getInsets(android.view.WindowInsets.Type.ime()).bottom : -1;
          out[3] = keyboard ? 1 : 0;
        });
    return out;
  }

  /**
   * The multi-page address sheet with the keyboard open: typing addresses and pressing Enter keeps
   * the sheet where it is and the "다음" button above the keyboard (it used to slide down behind it).
   */
  @Test
  public void pageAddressSheetStaysAboveTheKeyboardWhileTypingNewLines() throws Exception {
    // Show the on-screen keyboard even when the emulator reports a hardware keyboard.
    app.getUiAutomation().executeShellCommand("settings put secure show_ime_with_hard_keyboard 1").close();
    launch("/page/9.html");
    UiDevice device = UiDevice.getInstance(app);
    device.waitForIdle();
    com.google.android.material.bottomsheet.BottomSheetDialog[] dialog = {null};
    app.runOnMainSync(() -> dialog[0] = com.adownloader.app.ui.BatchSheet.askPages(activity, s -> {}));
    UiObject2 field = device.wait(Until.findObject(By.res("com.adownloader.app", "batch_pages_input")), 10_000);
    assertNotNull(field);
    field.click();
    android.widget.EditText input = dialog[0].findViewById(R.id.batch_pages_input);
    app.runOnMainSync(() -> {
      input.requestFocus();
      input.getWindowInsetsController().show(android.view.WindowInsets.Type.ime());
    });
    waitFor("keyboard shown", 15_000, () -> sheetGeometry(dialog[0])[3] == 1);
    Thread.sleep(1000); // let the sheet settle with the keyboard open
    int[] before = sheetGeometry(dialog[0]);
    Log.i(TAG, "address-sheet before sheetTop=" + before[0] + " nextBottom=" + before[1] + " keyboardTop=" + before[2]);
    assertTrue("다음 above the keyboard before typing", before[1] <= before[2]);
    for (int i = 1; i <= 8; i++) {
      int n = i;
      app.runOnMainSync(() -> input.append("https://example.com/video.php?slug=%EB%84%A3%EC%96%B4&fid=42887&ep=" + n));
      device.pressEnter();
      device.waitForIdle();
      Thread.sleep(300);
      int[] now = sheetGeometry(dialog[0]);
      Log.i(TAG, "address-sheet line " + n + " sheetTop=" + now[0] + " nextBottom=" + now[1] + " keyboardTop=" + now[2]);
      assertEquals("keyboard still open after line " + n, 1, now[3]);
      assertTrue("sheet did not slide down after line " + n + ": " + before[0] + " → " + now[0], now[0] <= before[0] + 4);
      assertTrue("다음 above the keyboard after line " + n, now[1] <= now[2]);
    }
    String text = input.getText().toString();
    assertEquals("Enter typed a new line each time", 8, text.split("\n", -1).length - 1);
    app.runOnMainSync(() -> dialog[0].dismiss());
  }

  private boolean detected(String clip) throws Exception {
    for (MediaCandidate c : detector().snapshot()) if (c.getUrl().endsWith(clip)) return true;
    return false;
  }

  /** In the open media list, "모음에 추가" on the only entry; the list is then closed. */
  private void collectFromMediaList(UiDevice device, int expected) throws Exception {
    device.findObject(By.res("com.adownloader.app", "batch_collect_add")).click();
    UiObject2 collect = device.wait(Until.findObject(By.res("com.adownloader.app", "media_collect")), 10_000);
    assertNotNull("media list offers 모음에 추가 while collecting", collect);
    assertNotNull("download button stays next to it", device.findObject(By.res("com.adownloader.app", "media_download")));
    collect.click();
    waitFor("video " + expected + " collected", 10_000, () -> com.adownloader.app.batch.PageCollection.shared().size() == expected);
    device.pressBack();
    device.wait(Until.gone(By.res("com.adownloader.app", "media_collect")), 5_000);
  }

  /**
   * Browser menu → "여러 페이지 일괄 다운로드" opens a panel beside the page (the page shrinks, it is not
   * covered); the media list's "모음에 추가" picks the exact video, and a video detected later is
   * offered in a popup ("추가" adds it, "취소" does not, and it is not offered twice); start → setup → the
   * batch downloads exactly those videos in the order added, and the merged video is named after
   * the first one.
   */
  @Test
  public void collectingVideosWhileBrowsingKeepsThePickedVideosAndNamesTheMergeAfterTheFirst() throws Exception {
    launch("/page/1.html");
    TaskManager tasks = TaskManager.get(context);
    assertTrue(tasks.waitReady(30_000));
    com.adownloader.app.batch.PageCollection.shared().clear();
    UiDevice device = UiDevice.getInstance(app);
    waitFor("page 1 video detected", 30_000, () -> detected("/clip/1.mp4"));
    assertNull("no 모음에 추가 before collecting", device.findObject(By.res("com.adownloader.app", "media_collect")));
    int[] before = new int[2];
    app.runOnMainSync(() -> {
      android.view.View g = activity.findViewById(R.id.gecko_host);
      before[0] = g.getWidth();
      before[1] = g.getHeight();
    });
    device.findObject(By.res("com.adownloader.app", "browser_menu")).click();
    BySelector entry = By.text("여러 페이지 일괄 다운로드");
    UiObject2 item = device.wait(Until.findObject(entry), 3_000);
    if (item == null) {
      // The last menu entry: on a short screen the menu scrolls.
      UiObject2 menu = device.wait(Until.findObject(By.scrollable(true)), 5_000);
      assertNotNull("browser menu is open", menu);
      for (int i = 0; i < 6 && item == null; i++) {
        menu.scroll(Direction.DOWN, 1f);
        item = device.findObject(entry);
      }
    }
    assertNotNull("menu offers 여러 페이지 일괄 다운로드", item);
    item.click();
    assertNotNull("collection panel opens", device.wait(Until.findObject(By.res("com.adownloader.app", "batch_collect_panel")), 10_000));
    device.waitForIdle();
    int[] after = new int[2];
    app.runOnMainSync(() -> {
      android.view.View g = activity.findViewById(R.id.gecko_host);
      after[0] = g.getWidth();
      after[1] = g.getHeight();
    });
    Log.i(TAG, "collector page before=" + Arrays.toString(before) + " after=" + Arrays.toString(after));
    assertTrue("the page makes room for the panel", after[0] < before[0] || after[1] < before[1]);
    collectFromMediaList(device, 1);
    var f = MainActivity.class.getDeclaredField("browser");
    f.setAccessible(true);
    BrowserSessionManager browser = (BrowserSessionManager) f.get(activity);
    // A new video while collecting: a popup offers it; "추가" puts it in the list.
    app.runOnMainSync(() -> browser.load(base() + "/page/2.html"));
    waitFor("page 2 video detected", 30_000, () -> detected("/clip/2.mp4") && !detected("/clip/1.mp4"));
    UiObject2 addButton = device.wait(Until.findObject(By.text("추가")), 15_000);
    assertNotNull("popup offers the new video", addButton);
    assertTrue(device.hasObject(By.text("새 영상이 감지되었습니다")));
    addButton.click();
    waitFor("video 2 collected from the popup", 10_000, () -> com.adownloader.app.batch.PageCollection.shared().size() == 2);
    // "취소" leaves the list as it is, and the same video is not offered again.
    app.runOnMainSync(() -> browser.load(base() + "/page/3.html"));
    waitFor("page 3 video detected", 30_000, () -> detected("/clip/3.mp4"));
    UiObject2 cancelButton = device.wait(Until.findObject(By.text("취소")), 15_000);
    assertNotNull("popup offers the next new video", cancelButton);
    cancelButton.click();
    Thread.sleep(2_500);
    assertEquals(2, com.adownloader.app.batch.PageCollection.shared().size());
    assertFalse("not offered twice", device.hasObject(By.text("새 영상이 감지되었습니다")));
    List<com.adownloader.app.batch.PageCollection.Page> collected = com.adownloader.app.batch.PageCollection.shared().pages();
    assertTrue(collected.get(0).video.getUrl().endsWith("/clip/1.mp4"));
    assertTrue(collected.get(1).video.getUrl().endsWith("/clip/2.mp4"));
    // Kept on the device (sealed with the keystore key): a new process reads the same list back.
    com.adownloader.app.batch.PageCollection reread = new com.adownloader.app.batch.PageCollection();
    reread.attach(new com.adownloader.app.batch.PageCollectionFile(context));
    assertEquals(2, reread.size());
    assertEquals(collected.get(1).video.getIdentityKey(), reread.pages().get(1).video.getIdentityKey());
    device.findObject(By.res("com.adownloader.app", "batch_collect_start")).click();
    UiObject2 start = device.wait(Until.findObject(By.res("com.adownloader.app", "batch_start_button")), 10_000);
    assertNotNull("batch setup opens", start);
    assertTrue(device.findObject(By.res("com.adownloader.app", "batch_summary")).getText().contains("전체 2개"));
    device.findObject(By.text("개별 + 병합 모두")).click();
    device.findObject(By.res("com.adownloader.app", "batch_start_button")).click();
    waitFor("batch created", 15_000, () -> newestBatch(tasks) != null);
    long id = newestBatch(tasks).id;
    waitFor("batch downloaded and merged", 180_000, () -> {
      String s = tasks.store.task(id).state;
      return TaskManager.COMPLETED.equals(s) || TaskManager.COMPLETED_WITH_FAILURES.equals(s) || TaskManager.NEEDS_DECISION.equals(s) || TaskManager.MERGE_FAILED.equals(s);
    });
    Log.i(TAG, "collector " + facts(tasks, id));
    assertEquals(TaskManager.COMPLETED, tasks.store.task(id).state);
    List<TaskStore.Item> items = tasks.store.items(id);
    assertEquals(2, items.size());
    for (TaskStore.Item i : items) assertEquals(TaskManager.DONE, i.state);
    assertEquals("the picked videos, in the order added", List.of(1, 2), List.of(colours(Uri.parse(items.get(0).uri), 1).get(0), colours(Uri.parse(items.get(1).uri), 1).get(0)));
    assertEquals("MULTI_PAGE", tasks.store.task(id).settings.optString("kind"));
    TaskStore.Task merge = child(tasks, id);
    assertNotNull(merge);
    Log.i(TAG, "collector merge name=" + merge.settings.optString("name") + " first=" + items.get(0).label);
    assertEquals("merged video named after the first video", items.get(0).label, merge.settings.optString("name"));
    assertEquals(List.of(1, 2), colours(Uri.parse(merge.settings.getString("output")), 2));
    assertNull("panel closed after starting", device.findObject(By.res("com.adownloader.app", "batch_collect_panel")));
    // The collected entries stayed until their batch (merge included) completed, then left the list.
    waitFor("collection emptied after the batch completed", 15_000, () -> com.adownloader.app.batch.PageCollection.shared().size() == 0);
  }
  /** A button is entirely on screen (not pushed below the bottom or cut off). */
  private void fullyVisible(UiDevice device, UiObject2 button, String what) {
    android.graphics.Rect visible = button.getVisibleBounds();
    float density = context.getResources().getDisplayMetrics().density;
    Log.i(TAG, "long-list " + what + " visible=" + visible + " display=" + device.getDisplayHeight());
    assertTrue(what + " is on screen: " + visible, visible.bottom <= device.getDisplayHeight() && visible.height() >= 44 * density);
  }

  /**
   * With many entries, the collection panel and the batch setup sheet keep their bottom buttons on
   * screen; only the list part scrolls.
   */
  @Test
  public void longListsScrollWhileTheirButtonsStayOnScreen() throws Exception {
    launch("/page/9.html");
    assertTrue(TaskManager.get(context).waitReady(30_000));
    UiDevice device = UiDevice.getInstance(app);
    // The page's own video is known before collecting starts, so no "new video" popup comes up.
    waitFor("page 9 video detected", 30_000, () -> detected("/clip/9.mp4"));
    var collection = com.adownloader.app.batch.PageCollection.shared();
    collection.clear();
    for (int i = 0; i < 60; i++) collection.add(base() + "/page/" + (100 + i) + ".html", "긴 목록 페이지 " + (i + 1), null);
    var f = MainActivity.class.getDeclaredField("pageCollector");
    f.setAccessible(true);
    com.adownloader.app.ui.PageCollector collector = (com.adownloader.app.ui.PageCollector) f.get(activity);
    app.runOnMainSync(collector::open);
    UiObject2 start = device.wait(Until.findObject(By.res("com.adownloader.app", "batch_collect_start")), 10_000);
    assertNotNull(start);
    fullyVisible(device, start, "panel start");
    fullyVisible(device, device.findObject(By.res("com.adownloader.app", "batch_collect_clear")), "panel clear");
    boolean[] scrolls = {false};
    app.runOnMainSync(() -> scrolls[0] = ((android.view.View) activity.findViewById(R.id.batch_collect_list).getParent()).canScrollVertically(1));
    assertTrue("the panel's list scrolls", scrolls[0]);
    start.click();
    UiObject2 setup = device.wait(Until.findObject(By.res("com.adownloader.app", "batch_start_button")), 10_000);
    assertNotNull("batch setup opens", setup);
    device.waitForIdle();
    assertTrue(device.findObject(By.res("com.adownloader.app", "batch_summary")).getText().contains("전체 60개"));
    fullyVisible(device, device.findObject(By.res("com.adownloader.app", "batch_start_button")), "setup start");
    UiObject2 list = device.findObject(By.res("com.adownloader.app", "batch_list"));
    assertTrue("the setup list scrolls", list.isScrollable());
    list.scroll(Direction.DOWN, 1f);
    fullyVisible(device, device.findObject(By.res("com.adownloader.app", "batch_start_button")), "setup start after scrolling");
    device.findObject(By.res("com.adownloader.app", "batch_close")).click();
    assertEquals("closing the setup without starting keeps every entry waiting", 60, collection.waiting().size());
  }

  /**
   * Two pages whose videos have different addresses and the same encoded video and sound, the second
   * wrapped with another creation time (like a clip every page of a site plays, written per request):
   * the batch keeps that content once and the merge holds each different video once, in number
   * order. With "merged only" the copy is removed.
   */
  @Test
  public void identicalFilesFromDifferentPagesAreMergedOnce() throws Exception {
    launch("/page/9.html");
    TaskManager tasks = TaskManager.get(context);
    assertTrue(tasks.waitReady(30_000));
    String[] pages = {"/page/1.html", "/page/same-a.html", "/page/same-b.html", "/page/2.html"};
    List<TaskManager.BatchSource> sources = new ArrayList<>();
    for (int i = 0; i < pages.length; i++) sources.add(new TaskManager.BatchSource(i + 1, pages[i], null, base() + pages[i]));
    JSONObject settings = new JSONObject().put("save", "MERGED").put("mergeMode", "AUTO").put("mergeName", "same-content");
    CountDownLatch created = new CountDownLatch(1);
    long[] result = {-1};
    app.runOnMainSync(() -> tasks.createBatch("same-content", settings, sources, (task, queued, dupes) -> {
      result[0] = task;
      created.countDown();
    }));
    assertTrue(created.await(30, TimeUnit.SECONDS));
    long id = result[0];
    waitFor("batch merged", 240_000, () -> {
      String s = tasks.store.task(id).state;
      return TaskManager.COMPLETED.equals(s) || TaskManager.MERGE_FAILED.equals(s) || TaskManager.NEEDS_DECISION.equals(s);
    });
    Log.i(TAG, "same-content " + facts(tasks, id));
    assertEquals(TaskManager.COMPLETED, tasks.store.task(id).state);
    Map<Integer, TaskStore.Item> byNumber = new HashMap<>();
    for (TaskStore.Item i : tasks.store.items(id)) byNumber.put(i.number, i);
    // Whichever of the two finished second is the excluded copy.
    TaskStore.Item a = byNumber.get(2), b = byNumber.get(3);
    TaskStore.Item copy = TaskManager.EXCLUDED.equals(a.state) ? a : b;
    assertEquals(TaskManager.EXCLUDED, copy.state);
    assertEquals("DUPLICATE_CONTENT", copy.error);
    assertTrue("the copy's file is removed (merged only)", copy.uri.isEmpty());
    TaskStore.Task merge = child(tasks, id);
    assertNotNull(merge);
    assertEquals(TaskManager.COMPLETED, merge.state);
    assertEquals("each different video once, in number order", List.of(1, 5, 2), colours(Uri.parse(merge.settings.getString("output")), 3));
  }

  /** Download popup → batch button → batch setup → start: downloads, then merges in the chosen order. */
  @Test
  public void singlePageBatchFromTheMediaListKeepsPartsAndMergesInTheChosenOrder() throws Exception {
    launch("/multi.html");
    waitFor("three candidates", 30_000, () -> detector().snapshot().size() >= 3);
    UiDevice device = UiDevice.getInstance(app);
    device.findObject(By.res("com.adownloader.app", "media_action")).click();
    UiObject2 batch = device.wait(Until.findObject(By.res("com.adownloader.app", "media_batch")), 10_000);
    assertNotNull("download popup offers batch download", batch);
    batch.click();
    UiObject2 startButton = device.wait(Until.findObject(By.res("com.adownloader.app", "batch_start_button")), 10_000);
    assertNotNull(startButton);
    assertTrue(device.findObject(By.res("com.adownloader.app", "batch_summary")).getText().contains("전체 3개"));
    device.findObject(By.text("개별 + 병합 모두")).click();
    device.findObject(By.text("번호 내림차순")).click();
    device.findObject(By.res("com.adownloader.app", "batch_start_button")).click();
    TaskManager tasks = TaskManager.get(context);
    waitFor("batch created", 15_000, () -> newestBatch(tasks) != null);
    long id = newestBatch(tasks).id;
    waitFor("batch downloaded and merged", 180_000, () -> TaskManager.COMPLETED.equals(tasks.store.task(id).state) || TaskManager.MERGE_FAILED.equals(tasks.store.task(id).state) || TaskManager.NEEDS_DECISION.equals(tasks.store.task(id).state));
    Log.i(TAG, "single-page " + facts(tasks, id));
    assertEquals(TaskManager.COMPLETED, tasks.store.task(id).state);
    List<TaskStore.Item> items = tasks.store.items(id);
    assertEquals(3, items.size());
    List<Integer> numbers = new ArrayList<>();
    for (TaskStore.Item i : items) {
      numbers.add(i.number);
      assertEquals(TaskManager.DONE, i.state);
      assertTrue("individual file kept (save both)", MergeFixtures.exists(Uri.parse(i.uri)));
    }
    assertEquals("descending number order", List.of(2, 1, 0), numbers);
    List<Integer> parts = new ArrayList<>();
    for (TaskStore.Item i : items) parts.add(colours(Uri.parse(i.uri), 1).get(0));
    TaskStore.Task merge = child(tasks, id);
    assertNotNull(merge);
    Log.i(TAG, "single-page parts=" + parts + " merge settings=" + merge.settings + " report=" + merge.report);
    assertEquals("each downloaded part is its own video", List.of(2, 1, 0), parts);
    assertEquals(TaskManager.COMPLETED, merge.state);
    assertEquals("merge follows the chosen order", List.of(2, 1, 0), colours(Uri.parse(merge.settings.getString("output")), 3));
    // The batch's member jobs are listed in the batch, not as single downloads.
    Set<Long> members = tasks.store.memberJobs();
    for (TaskStore.Item i : items) assertTrue(members.contains(i.job));

    // Same videos again: no second download (the existing jobs are reused).
    int jobsBefore = DownloadJobs.get(context).store.list().size();
    List<TaskManager.BatchSource> again = new ArrayList<>();
    int n = 0;
    for (MediaCandidate c : detector().snapshot()) again.add(new TaskManager.BatchSource(n++, "again", detector().forDownload(c), null));
    CountDownLatch created = new CountDownLatch(1);
    long[] second = {-1};
    app.runOnMainSync(() -> tasks.createBatch("again", new JSONObject(), again, (task, queued, dupes) -> {
      second[0] = task;
      created.countDown();
    }));
    assertTrue(created.await(30, TimeUnit.SECONDS));
    waitFor("reused batch completes", 30_000, () -> TaskManager.COMPLETED.equals(tasks.store.task(second[0]).state));
    assertEquals("no duplicate download jobs", jobsBefore, DownloadJobs.get(context).store.list().size());
  }

  /**
   * Each video on its own page. Page and media addresses are separate; a refused page, a refused
   * video and a page without video are classified and stop; nothing is merged with a gap until the
   * user decides; the merge follows the numbers even though video 1 finishes last.
   */
  @Test
  public void multiPageBatchClassifiesRefusalsAndMergesByNumberNotCompletionOrder() throws Exception {
    launch("/page/9.html");
    TaskManager tasks = TaskManager.get(context);
    assertTrue(tasks.waitReady(30_000));
    // Parallel downloads (the user setting defaults to one at a time, which finishes in queue order).
    DownloadJobs downloads = DownloadJobs.get(context);
    parallelBefore = downloads.parallelLimit();
    downloads.setParallelLimit(DownloadJobs.MAX_PARALLEL);
    String[] pages = {"/page/1.html", "/page/2.html", "/page/blocked.html", "/page/3.html", "/page/media-blocked.html", "/page/empty.html", "/page/1.html"};
    List<TaskManager.BatchSource> sources = new ArrayList<>();
    for (int i = 0; i < pages.length; i++) sources.add(new TaskManager.BatchSource(i + 1, pages[i], null, base() + pages[i]));
    JSONObject settings = new JSONObject().put("save", "BOTH").put("mergeMode", "AUTO").put("mergeName", "multi-page");
    CountDownLatch created = new CountDownLatch(1);
    long[] result = {-1, -1, -1};
    app.runOnMainSync(() -> tasks.createBatch("multi-page", settings, sources, (task, queued, dupes) -> {
      result[0] = task;
      result[1] = queued;
      result[2] = dupes;
      created.countDown();
    }));
    assertTrue(created.await(30, TimeUnit.SECONDS));
    long id = result[0];
    holdFirstUntilThirdBatch = id;
    assertEquals("duplicate page registered once", 1, result[2]);
    assertEquals(6, result[1]);
    waitFor("pages resolved and downloaded", 240_000, () -> TaskManager.NEEDS_DECISION.equals(tasks.store.task(id).state));
    Log.i(TAG, "multi-page " + facts(tasks, id));
    Map<Integer, TaskStore.Item> byNumber = new HashMap<>();
    for (TaskStore.Item i : tasks.store.items(id)) byNumber.put(i.number, i);
    for (int ok : new int[] {1, 2, 4}) assertEquals("item " + ok, TaskManager.DONE, byNumber.get(ok).state);
    assertEquals(TaskManager.BLOCKED, byNumber.get(3).state);
    assertEquals("PAGE_BLOCKED_HTTP_403", byNumber.get(3).error);
    assertEquals(TaskManager.BLOCKED, byNumber.get(5).state);
    assertTrue(byNumber.get(5).error, byNumber.get(5).error.startsWith("MEDIA_"));
    assertEquals(TaskManager.NO_MEDIA, byNumber.get(6).state);
    JSONObject secret = tasks.store.secret(byNumber.get(1).id);
    assertTrue(secret.getString("page").endsWith("/page/1.html"));
    assertTrue(secret.getString("media").endsWith("/clip/1.mp4"));
    DownloadJobStore jobs = DownloadJobs.get(context).store;
    long firstDone = jobs.get(byNumber.get(1).job).updated, thirdDone = jobs.get(byNumber.get(4).job).updated;
    Log.i(TAG, "multi-page completion video1=" + firstDone + " video3=" + thirdDone + " requests=" + requests);
    assertTrue(
        "video 1 completed after video 3 (completion order differs from the numbers): " + firstDone + " vs " + thirdDone,
        firstDone > thirdDone);
    TaskStore.Task waiting = tasks.store.task(id);
    assertNull("no merge with a gap before the user decides", child(tasks, id));
    assertEquals(TaskManager.NEEDS_DECISION, waiting.state);

    // Retrying never retries a server refusal; the page without video is checked again.
    long emptyBefore = tasks.store.item(byNumber.get(6).id).updated;
    Thread.sleep(5); // the retry's updates get a later timestamp
    tasks.retry(id, null);
    // retry() is asynchronous: wait until the empty page was really checked again, not for the
    // state it already had before the retry ran.
    waitFor("retry settles", 120_000, () -> {
      TaskStore.Item empty = tasks.store.item(byNumber.get(6).id);
      return empty.updated > emptyBefore && TaskManager.NO_MEDIA.equals(empty.state)
          && TaskManager.NEEDS_DECISION.equals(tasks.store.task(id).state);
    });
    assertEquals(TaskManager.BLOCKED, tasks.store.item(byNumber.get(3).id).state);

    tasks.decide(id, TaskManager.Decision.MERGE_WITHOUT_FAILED);
    waitFor("merged without the failed items", 120_000, () -> TaskManager.COMPLETED.equals(tasks.store.task(id).state) || TaskManager.MERGE_FAILED.equals(tasks.store.task(id).state));
    Log.i(TAG, "multi-page after decision " + facts(tasks, id));
    assertEquals(TaskManager.COMPLETED, tasks.store.task(id).state);
    TaskStore.Task merge = child(tasks, id);
    assertEquals(TaskManager.COMPLETED, merge.state);
    assertEquals("number order 1, 2, 3", List.of(1, 2, 3), colours(Uri.parse(merge.settings.getString("output")), 3));
    File report = TaskDiagnostics.export(context, id);
    String text = new String(java.nio.file.Files.readAllBytes(report.toPath()), StandardCharsets.UTF_8);
    Log.i(TAG, "diagnostic " + text.replace('\n', ' '));
    JSONObject task = new JSONObject(text).getJSONObject("task");
    assertEquals(id, task.getLong("groupId"));
    assertEquals(7 - 1, task.getInt("totalItems"));
    assertTrue(task.getJSONArray("blockedNumbers").toString().contains("3"));
    assertFalse("no addresses in diagnostics", text.contains("127.0.0.1") || text.contains("/page/") || text.contains("/clip/"));
  }

  @Test
  public void batchPausesAndResumes() throws Exception {
    slowClipMs = 4_000;
    launch("/multi.html");
    waitFor("three candidates", 30_000, () -> detector().snapshot().size() >= 3);
    TaskManager tasks = TaskManager.get(context);
    List<TaskManager.BatchSource> sources = new ArrayList<>();
    int n = 1;
    for (MediaCandidate c : detector().snapshot()) sources.add(new TaskManager.BatchSource(n++, "pause " + n, detector().forDownload(c), null));
    CountDownLatch created = new CountDownLatch(1);
    long[] id = {-1};
    JSONObject settings = new JSONObject().put("save", "EACH");
    app.runOnMainSync(() -> tasks.createBatch("pause", settings, sources, (task, q, d) -> {
      id[0] = task;
      created.countDown();
    }));
    assertTrue(created.await(30, TimeUnit.SECONDS));
    tasks.pause(id[0]);
    waitFor("batch paused", 20_000, () -> TaskManager.PAUSED.equals(tasks.store.task(id[0]).state));
    waitFor("jobs paused", 30_000, () -> {
      for (TaskStore.Item i : tasks.store.items(id[0]))
        if (!(TaskManager.I_PAUSED.equals(i.state) || TaskManager.DONE.equals(i.state))) return false;
      return true;
    });
    Log.i(TAG, "paused " + facts(tasks, id[0]));
    slowClipMs = 0;
    tasks.resume(id[0]);
    waitFor("resumed batch completes", 90_000, () -> TaskManager.COMPLETED.equals(tasks.store.task(id[0]).state));
    for (TaskStore.Item i : tasks.store.items(id[0])) assertEquals(TaskManager.DONE, i.state);
  }
}
