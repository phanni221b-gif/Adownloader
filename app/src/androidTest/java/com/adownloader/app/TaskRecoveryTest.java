package com.adownloader.app;

import static org.junit.Assert.*;

import android.app.Instrumentation;
import android.content.*;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.adownloader.app.jobs.DownloadJobs;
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
 * Batch and merge across a real process kill. Driven by ci/run-process-recovery.sh: a prepare case
 * starts the work and returns, adb force-stops the app (process and service gone), and the recover
 * case checks what the next start finds. Skipped unless run by that harness.
 */
@RunWith(AndroidJUnit4.class)
public class TaskRecoveryTest {
  private static final String BASE = "http://127.0.0.1:9009", FOLDER = "Movies/AdownloaderTest/";
  private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
  private final Context context = instrumentation.getTargetContext();

  @Before
  public void onlyFromHarness() {
    Assume.assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("externalRecovery")));
  }

  private TaskManager launch() throws Exception {
    instrumentation.getUiAutomation().executeShellCommand("pm grant com.adownloader.app android.permission.POST_NOTIFICATIONS").close();
    instrumentation.startActivitySync(
        new Intent(context, MainActivity.class).setData(Uri.parse(BASE + "/page")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    instrumentation.waitForIdleSync();
    TaskManager tasks = TaskManager.get(context);
    assertTrue(tasks.waitReady(30_000));
    return tasks;
  }

  private File state() {
    return new File(context.getFilesDir(), "task-recovery.json");
  }

  private void save(JSONObject value) throws Exception {
    try (Writer w = new OutputStreamWriter(new FileOutputStream(state()), StandardCharsets.UTF_8)) {
      w.write(value.toString());
    }
  }

  private JSONObject load() throws Exception {
    return new JSONObject(new String(java.nio.file.Files.readAllBytes(state().toPath()), StandardCharsets.UTF_8));
  }

  private void waitFor(String what, long ms, Callable<Boolean> done) throws Exception {
    long until = SystemClock.elapsedRealtime() + ms;
    while (SystemClock.elapsedRealtime() < until) {
      if (done.call()) return;
      Thread.sleep(200);
    }
    fail("timed out: " + what);
  }

  @Test
  public void prepareMergeKill() throws Exception {
    MergeFixtures.deleteFolder(FOLDER);
    TaskManager tasks = launch();
    Uri noise = MergeFixtures.file("noise.mp4");
    String hash = MergeFixtures.sha256(noise);
    List<TaskManager.MergeSource> sources = new ArrayList<>();
    for (int i = 0; i < 30; i++) sources.add(new TaskManager.MergeSource(noise, "noise " + i, 8000));
    JSONObject settings = new JSONObject().put("mode", "AUTO").put("name", "kill-test").put("relativePath", FOLDER);
    long[] id = {-1};
    CountDownLatch created = new CountDownLatch(1);
    instrumentation.runOnMainSync(() -> tasks.createMerge("kill-test", sources, settings, value -> {
      id[0] = value;
      created.countDown();
    }));
    assertTrue(created.await(30, TimeUnit.SECONDS));
    waitFor("merge running with an unpublished output", 90_000, () -> {
      TaskStore.Task t = tasks.store.task(id[0]);
      return TaskManager.RUNNING.equals(t.state) && t.settings.has("pendingOutput") && t.percent >= 20;
    });
    TaskStore.Task running = tasks.store.task(id[0]);
    Log.i("Adownloader", "TASK_RECOVERY merge before kill state=" + running.state + " percent=" + running.percent);
    save(new JSONObject().put("merge", id[0]).put("pending", running.settings.getString("pendingOutput")).put("hash", hash));
    // The harness force-stops the app now, in the middle of the merge.
  }

  @Test
  public void recoverMergeKill() throws Exception {
    JSONObject saved = load();
    long id = saved.getLong("merge");
    TaskManager tasks = launch();
    TaskStore.Task t = tasks.store.task(id);
    Log.i("Adownloader", "TASK_RECOVERY merge after kill state=" + t.state + " error=" + t.error);
    assertEquals(TaskManager.INTERRUPTED, t.state);
    assertFalse("unpublished output of the killed merge removed", MergeFixtures.exists(Uri.parse(saved.getString("pending"))));
    assertEquals("original untouched", saved.getString("hash"), MergeFixtures.sha256(MergeFixtures.file("noise.mp4")));
    File work = new File(context.getFilesDir(), "merge-work/" + id);
    assertFalse("temporary files removed", work.exists() && Objects.requireNonNull(work.list()).length > 0);
    tasks.restartMerge(id);
    // The report is written after the final state (in the merge's finally block), so wait for both.
    waitFor("restarted merge completes", 140_000, () -> {
      TaskStore.Task now = tasks.store.task(id);
      boolean finished = TaskManager.COMPLETED.equals(now.state) || TaskManager.FAILED.equals(now.state);
      return finished && now.report != null && now.report.has("integrity");
    });
    TaskStore.Task done = tasks.store.task(id);
    Log.i("Adownloader", "TASK_RECOVERY merge after restart state=" + done.state + " error=" + done.error + " report=" + done.report);
    assertEquals(TaskManager.COMPLETED, done.state);
    assertTrue(done.report.getJSONObject("integrity").getBoolean("passed"));
    assertEquals(30, done.report.getJSONObject("integrity").getInt("clipsFound"));
    context.getContentResolver().delete(Uri.parse(done.settings.getString("output")), null, null);
    tasks.store.delete(id);
  }

  private static MediaCandidate candidate(String path) {
    return new MediaCandidate(BASE + path, MediaCandidate.MediaType.VIDEO, "test", BASE + "/page", Collections.emptyMap(), System.currentTimeMillis());
  }

  private void reset() throws Exception {
    HttpURLConnection c = (HttpURLConnection) new URL(BASE + "/reset").openConnection();
    try (InputStream in = c.getInputStream()) {
      in.readAllBytes();
    } finally {
      c.disconnect();
    }
  }

  @Test
  public void prepareBatchKill() throws Exception {
    reset();
    TaskManager tasks = launch();
    List<TaskManager.BatchSource> sources =
        List.of(
            new TaskManager.BatchSource(1, "kill 1", candidate("/process/direct"), null),
            new TaskManager.BatchSource(2, "kill 2", candidate("/process/asset-123.mp4"), null),
            new TaskManager.BatchSource(3, "kill 3", candidate("/process/fail-once"), null));
    long[] id = {-1};
    CountDownLatch created = new CountDownLatch(1);
    JSONObject settings = new JSONObject().put("save", "EACH");
    instrumentation.runOnMainSync(() -> tasks.createBatch("batch-kill", settings, sources, (task, q, d) -> {
      id[0] = task;
      created.countDown();
    }));
    assertTrue(created.await(30, TimeUnit.SECONDS));
    waitFor("a batch item is downloading", 60_000, () -> {
      for (TaskStore.Item i : tasks.store.items(id[0]))
        if (TaskManager.DOWNLOADING.equals(i.state) && i.bytes > 0) return true;
      return false;
    });
    save(new JSONObject().put("batch", id[0]));
  }

  @Test
  public void recoverBatchKill() throws Exception {
    long id = load().getLong("batch");
    TaskManager tasks = launch();
    assertNotNull("batch survives the kill", tasks.store.task(id));
    waitFor("batch completes after restart", 140_000, () -> TaskManager.COMPLETED.equals(tasks.store.task(id).state));
    // The fixture serves the same bytes at all three addresses: every download completes, and the
    // batch then keeps that content once (the others are excluded as identical files).
    int kept = 0;
    for (TaskStore.Item i : tasks.store.items(id)) {
      assertEquals(
          "job of item " + i.number + " completed after the kill",
          com.adownloader.app.jobs.DownloadJobStore.State.COMPLETED,
          DownloadJobs.get(context).store.get(i.job).state);
      if (TaskManager.DONE.equals(i.state)) kept++;
      else {
        assertEquals(TaskManager.EXCLUDED, i.state);
        assertEquals("DUPLICATE_CONTENT", i.error);
      }
      assertTrue(MergeFixtures.exists(Uri.parse(i.uri)));
      context.getContentResolver().delete(Uri.parse(i.uri), null, null);
    }
    assertEquals("identical content kept once", 1, kept);
    Log.i("Adownloader", "TASK_RECOVERY batch after kill completed items=" + tasks.store.items(id).size());
    var jobs = DownloadJobs.get(context).store;
    for (TaskStore.Item i : tasks.store.items(id)) {
      jobs.state(i.job, com.adownloader.app.jobs.DownloadJobStore.State.CANCELED, "");
      jobs.cleanup(i.job);
    }
    tasks.store.delete(id);
  }
}
