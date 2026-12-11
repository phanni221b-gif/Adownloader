package com.adownloader.app;

import static org.junit.Assert.*;

import android.content.Context;
import android.os.SystemClock;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.adownloader.app.tasks.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;
import org.junit.*;
import org.junit.runner.RunWith;

/**
 * Play-while-saving in the downloads tab: a capture started from the menu is a one-page capture
 * batch whose item follows the capture (progress, saved file, cancel), and the save queue's batches
 * hold page items that are never handed to the download engine.
 */
@RunWith(AndroidJUnit4.class)
public class CaptureQueueIntegrationTest {
  private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
  private TaskManager tasks;
  /** Tasks this test made: removed afterwards so other tests see the downloads list unchanged. */
  private final Set<Long> made = new HashSet<>();

  @Before
  public void ready() {
    tasks = TaskManager.get(context);
    assertTrue(tasks.waitReady(30_000));
  }

  @After
  public void removeTasks() throws Exception {
    for (long task : made) {
      tasks.cancel(task);
      waitFor(
          "stopped " + task,
          () -> {
            TaskStore.Task t = tasks.store.task(task);
            return t == null || !TaskManager.ACTIVE.equals(t.state);
          });
        waitFor("removed " + task, () -> tasks.store.task(task) == null);
    }
  }

  private long create(String page, boolean queued) throws Exception {
    AtomicLong id = new AtomicLong();
    CountDownLatch done = new CountDownLatch(1);
    tasks.createCapture(
        "capture test",
        page,
        queued,
        item -> {
          id.set(item);
          done.countDown();
        });
    assertTrue(done.await(20, TimeUnit.SECONDS));
    assertTrue("item created", id.get() > 0);
    made.add(tasks.store.item(id.get()).task);
    return id.get();
  }

  private void waitFor(String what, Callable<Boolean> done) throws Exception {
    long until = SystemClock.elapsedRealtime() + 20_000;
    while (SystemClock.elapsedRealtime() < until) {
      if (done.call()) return;
      Thread.sleep(100);
    }
    fail("timed out: " + what);
  }

  private TaskStore.Item item(long id) {
    return tasks.store.item(id);
  }

  @Test
  public void menuCaptureIsListedWithProgressAndItsSavedFile() throws Exception {
    long id = create("https://example.invalid/watch?v=1", false);
    TaskStore.Item started = item(id);
    assertEquals(TaskManager.DOWNLOADING, started.state);
    TaskStore.Task task = tasks.store.task(started.task);
    assertTrue(task.settings.optBoolean("capture"));
    assertTrue(task.settings.optBoolean("manual"));

    tasks.captureProgress(id, 42, 1_234_567);
    waitFor("progress", () -> item(id).percent == 42 && item(id).bytes == 1_234_567);

    String uri = MergeFixtures.file("noise.mp4").toString();
    tasks.captureDone(id, uri, 2_000_000, "");
    waitFor("saved", () -> TaskManager.DONE.equals(item(id).state));
    assertEquals(uri, item(id).uri);
    assertEquals(0, item(id).job);
    waitFor("batch completed", () -> TaskManager.COMPLETED.equals(tasks.store.task(started.task).state));

    // A late failure report never overwrites a saved capture.
    tasks.captureFailed(id, TaskManager.I_FAILED, "CAPTURE_STALLED");
    SystemClock.sleep(500);
    assertEquals(TaskManager.DONE, item(id).state);
  }

  @Test
  public void cancelingFromTheDownloadsTabStopsTheCapture() throws Exception {
    long id = create("https://example.invalid/watch?v=2", false);
    long task = item(id).task;
    assertFalse(tasks.captureCanceled(id));
    tasks.cancel(task);
    waitFor("canceled", () -> tasks.captureCanceled(id));
    assertEquals(TaskManager.I_CANCELED, item(id).state);
    tasks.captureDone(id, MergeFixtures.file("noise.mp4").toString(), 1, "");
    SystemClock.sleep(500);
    assertEquals("a canceled capture is not marked saved", TaskManager.I_CANCELED, item(id).state);
  }

  @Test
  public void queuedPagesAreNeverHandedToTheDownloadEngine() throws Exception {
    long id = create("http://127.0.0.1:9/never-served", true);
    TaskStore.Item queued = item(id);
    assertTrue(
        queued.state,
        Arrays.asList(TaskManager.WAITING, TaskManager.CHECKING, TaskManager.I_FAILED, TaskManager.NO_MEDIA)
            .contains(queued.state));
    assertEquals(0, queued.job);
    assertTrue(tasks.store.task(queued.task).settings.optBoolean("capture"));
    assertFalse(tasks.store.task(queued.task).settings.optBoolean("manual"));

    // A capture batch from the batch sheet: each page becomes a page item, even when the video
    // on it was already found, and two videos of one page are one page to save.
    MediaCandidate a =
        new MediaCandidate(
            "http://127.0.0.1:9/a.m3u8", MediaCandidate.MediaType.HLS, "test", "http://127.0.0.1:9/page-a", Collections.emptyMap(), 1);
    MediaCandidate b =
        new MediaCandidate(
            "http://127.0.0.1:9/b.m3u8", MediaCandidate.MediaType.HLS, "test", "http://127.0.0.1:9/page-a", Collections.emptyMap(), 2);
    List<TaskManager.BatchSource> sources =
        Arrays.asList(
            new TaskManager.BatchSource(1, "one", a, null),
            new TaskManager.BatchSource(2, "two", b, null),
            new TaskManager.BatchSource(3, "three", null, "http://127.0.0.1:9/page-c"));
    AtomicLong created = new AtomicLong();
    CountDownLatch done = new CountDownLatch(1);
    tasks.createBatch(
        "capture batch",
        new JSONObject().put("save", "EACH").put("capture", true),
        sources,
        (task, count, duplicates) -> {
          created.set(task);
          done.countDown();
        });
    assertTrue(done.await(20, TimeUnit.SECONDS));
    assertTrue(created.get() > 0);
    made.add(created.get());
    List<TaskStore.Item> items = tasks.store.items(created.get());
    assertEquals(2, items.size());
    for (TaskStore.Item i : items) {
      assertEquals(0, i.job);
      assertEquals("page", tasks.store.secret(i.id).optString("origin"));
    }
  }
}
