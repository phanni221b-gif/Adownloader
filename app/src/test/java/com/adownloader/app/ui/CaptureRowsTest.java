package com.adownloader.app.ui;

import static org.junit.Assert.*;

import com.adownloader.app.tasks.*;
import java.util.*;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** A one-page play-while-saving entry is listed as an ordinary download row. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class CaptureRowsTest {
  private static TaskStore.Task task() throws Exception {
    TaskStore.Task t = new TaskStore.Task();
    t.id = 7;
    t.kind = TaskStore.Kind.BATCH;
    t.title = "게시물 제목";
    t.state = TaskManager.ACTIVE;
    t.settings = new JSONObject().put("capture", true);
    t.created = 1000;
    t.updated = 2000;
    return t;
  }

  private static TaskStore.Item item(String state) {
    TaskStore.Item i = new TaskStore.Item();
    i.id = 11;
    i.task = 7;
    i.label = "게시물 제목";
    i.pageHost = "example.test";
    i.state = state;
    i.error = "";
    i.uri = "content://media/external/video/media/5";
    i.bytes = 1234;
    i.percent = 40;
    i.durationMs = 600_000;
    return i;
  }

  @Test
  public void statesMapToDownloadStates() throws Exception {
    JSONObject running = CaptureRows.row(task(), item(TaskManager.DOWNLOADING));
    assertEquals("DOWNLOADING", running.getString("jobState"));
    assertEquals(40, running.getInt("percent"));
    assertEquals("", running.getString("uri"));
    assertEquals(600_000, running.getLong("duration"));
    assertTrue(running.getBoolean("capture"));
    assertTrue(running.getLong("job") < 0);

    JSONObject done = CaptureRows.row(task(), item(TaskManager.DONE));
    assertEquals("COMPLETED", done.getString("jobState"));
    assertEquals("완료", done.getString("state"));
    assertEquals("content://media/external/video/media/5", done.getString("uri"));
    assertEquals("게시물 제목", done.getString("name"));

    assertEquals("QUEUED", CaptureRows.jobState(TaskManager.WAITING));
    assertEquals("FAILED", CaptureRows.jobState(TaskManager.NO_MEDIA));
    assertEquals("FAILED", CaptureRows.jobState(TaskManager.BLOCKED));
    assertEquals("CANCELED", CaptureRows.jobState(TaskManager.I_CANCELED));
  }

  @Test
  public void runningFirstThenWaitingThenNewest() throws Exception {
    List<JSONObject> rows = new ArrayList<>();
    rows.add(new JSONObject().put("jobState", "COMPLETED").put("created", 1));
    rows.add(new JSONObject().put("jobState", "QUEUED").put("created", 2));
    rows.add(new JSONObject().put("jobState", "COMPLETED").put("created", 3));
    rows.add(new JSONObject().put("jobState", "DOWNLOADING").put("created", 0));
    CaptureRows.sort(rows);
    assertEquals("DOWNLOADING", rows.get(0).getString("jobState"));
    assertEquals("QUEUED", rows.get(1).getString("jobState"));
    assertEquals(3, rows.get(2).getLong("created"));
    assertEquals(1, rows.get(3).getLong("created"));
  }
}
