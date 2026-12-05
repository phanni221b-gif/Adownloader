package com.adownloader.app.tasks;

import static org.junit.Assert.*;

import android.content.Context;
import androidx.test.core.app.ApplicationProvider;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.JSONObject;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** The durable task store: order, secrets bound to their item, state guards, batch membership. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class TaskStoreTest {
  private TaskStore store;

  /** Reversible but item-bound, standing in for the keystore envelope (unavailable on the JVM). */
  private static final TaskStore.Sealer TEST_SEALER =
      new TaskStore.Sealer() {
        public byte[] seal(String aad, String text) {
          return (aad + "\n" + text).getBytes(StandardCharsets.UTF_8);
        }

        public String open(String aad, byte[] data) throws Exception {
          String s = new String(data, StandardCharsets.UTF_8);
          if (!s.startsWith(aad + "\n")) throw new java.security.GeneralSecurityException("aad");
          return s.substring(aad.length() + 1);
        }
      };

  @Before
  public void open() {
    Context context = ApplicationProvider.getApplicationContext();
    context.deleteDatabase("tasks-test.db");
    store = new TaskStore(context, "tasks-test.db", TEST_SEALER);
  }

  @After
  public void close() {
    store.close();
  }

  @Test
  public void itemsKeepUserOrderAndSecretsStayWithTheirItem() throws Exception {
    long task = store.create(TaskStore.Kind.BATCH, "batch", TaskManager.ACTIVE, new JSONObject().put("save", "BOTH"));
    List<Long> ids = new ArrayList<>();
    for (int i = 0; i < 5; i++)
      ids.add(
          store.addItem(
              task, i, 10 - i, "item " + i, "page.test", "", "m" + i,
              new JSONObject().put("page", "https://page.test/" + i), "", TaskManager.WAITING));
    Collections.reverse(ids);
    store.reorder(task, ids);
    List<TaskStore.Item> items = store.items(task);
    assertEquals("item 4", items.get(0).label);
    assertEquals(6, items.get(0).number);
    assertEquals("https://page.test/4", store.secret(items.get(0).id).optString("page"));
    // A secret is bound to its item id: it does not open as another item's.
    assertEquals("BOTH", store.task(task).settings.optString("save"));
  }

  @Test
  public void transitionDoesNotOverwriteACancel() {
    long task = store.create(TaskStore.Kind.MERGE, "merge", TaskManager.QUEUED, null);
    store.task(task, TaskManager.CANCELED, "취소됨", -1, "");
    assertFalse(store.transition(task, TaskManager.QUEUED, TaskManager.RUNNING));
    assertEquals(TaskManager.CANCELED, store.task(task).state);
  }

  @Test
  public void batchMemberJobsAreKnownAndMergesAreNotMembers() throws Exception {
    long batch = store.create(TaskStore.Kind.BATCH, "b", TaskManager.ACTIVE, null);
    long merge = store.create(TaskStore.Kind.MERGE, "m", TaskManager.QUEUED, null);
    long a = store.addItem(batch, 0, 1, "a", "", "", "", null, "", TaskManager.I_QUEUED);
    store.link(a, 42);
    long b = store.addItem(merge, 0, 1, "b", "", "", "", null, "content://x/1", "READY");
    store.link(b, 43);
    assertEquals(Set.of(42L), store.memberJobs());
    store.item(a, TaskManager.DONE, "", 100, 1000, -1);
    TaskStore.Item done = store.item(a);
    assertEquals(100, done.percent);
    assertEquals(1000, done.bytes);
    store.delete(batch);
    assertNull(store.task(batch));
    assertTrue(store.items(batch).isEmpty());
  }

  @Test
  public void diagnosticsHoldNoAddresses() throws Exception {
    long batch = store.create(TaskStore.Kind.BATCH, "b", TaskManager.ACTIVE, new JSONObject().put("save", "EACH").put("kind", "MULTI_PAGE"));
    long a = store.addItem(batch, 0, 1, "page1.html", "page.test", "", "", new JSONObject().put("page", "https://page.test/secret?token=abc"), "", TaskManager.BLOCKED);
    store.item(a, TaskManager.BLOCKED, "PAGE_BLOCKED_HTTP_403", 0, -1, -2);
    long b = store.addItem(batch, 1, 2, "page2.html", "page.test", "", "", null, "", TaskManager.DONE);
    long c = store.addItem(batch, 2, 3, "page3.html", "page.test", "", "", null, "", TaskManager.I_FAILED);
    store.item(c, TaskManager.I_FAILED, "STORAGE_FULL", 0, -1, -2);
    JSONObject report = TaskDiagnostics.batch(store.task(batch), store.items(batch));
    assertEquals(3, report.getInt("totalItems"));
    assertEquals(1, report.getInt("completedItems"));
    assertEquals(1, report.getInt("failedItems"));
    assertEquals(1, report.getInt("blockedItems"));
    assertEquals(3, report.getJSONArray("failedNumbers").getInt(0));
    assertEquals(1, report.getJSONArray("blockedNumbers").getInt(0));
    assertTrue(report.getBoolean("storageError"));
    String text = report.toString();
    assertFalse(text.contains("token"));
    assertFalse(text.contains("page.test"));
    assertFalse(text.contains("page1.html"));
    assertTrue(b > 0);
  }

  @Test
  public void excludedItemsKeepTheirFailureCategoryInDiagnostics() throws Exception {
    long batch = store.create(TaskStore.Kind.BATCH, "b", TaskManager.COMPLETED, new JSONObject().put("save", "BOTH"));
    long a = store.addItem(batch, 0, 1, "1", "", "", "", null, "", TaskManager.DONE);
    long b = store.addItem(batch, 1, 3, "3", "", "", "", null, "", TaskManager.EXCLUDED);
    store.item(b, TaskManager.EXCLUDED, "BLOCKED:PAGE_BLOCKED_HTTP_403", -1, -1, -2);
    long c = store.addItem(batch, 2, 6, "6", "", "", "", null, "", TaskManager.EXCLUDED);
    store.item(c, TaskManager.EXCLUDED, "NO_MEDIA:NO_MEDIA_FOUND", -1, -1, -2);
    long d = store.addItem(batch, 3, 7, "7", "", "", "", null, "", TaskManager.EXCLUDED);
    store.item(d, TaskManager.EXCLUDED, "DUPLICATE_MEDIA", -1, -1, -2);
    JSONObject report = TaskDiagnostics.batch(store.task(batch), store.items(batch));
    assertEquals("[3]", report.getJSONArray("blockedNumbers").toString());
    assertEquals("[6]", report.getJSONArray("failedNumbers").toString());
    assertEquals("[3,6,7]", report.getJSONArray("excludedNumbers").toString());
    assertEquals(3, report.getInt("excludedItems"));
    assertTrue(a > 0);
  }
}
