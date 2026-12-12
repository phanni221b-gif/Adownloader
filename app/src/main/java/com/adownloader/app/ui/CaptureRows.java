package com.adownloader.app.ui;

import com.adownloader.app.tasks.*;
import java.util.*;
import org.json.JSONObject;

/**
 * Play-while-saving entries shown exactly like ordinary downloads: a one-page capture (from the media
 * list or the menu) becomes a download row with the same states, name, thumbnail and actions. Only
 * the method on its status line differs. Multi-page capture batches stay batch cards like any batch.
 */
final class CaptureRows {
  private CaptureRows() {}

  /** Takes the one-page capture tasks out of {@code tasks} and returns them as download rows. */
  static List<JSONObject> take(TaskStore store, List<TaskStore.Task> tasks) {
    List<JSONObject> rows = new ArrayList<>();
    for (Iterator<TaskStore.Task> it = tasks.iterator(); it.hasNext(); ) {
      TaskStore.Task t = it.next();
      if (t.kind != TaskStore.Kind.BATCH || !t.settings.optBoolean("capture")) continue;
      List<TaskStore.Item> items = store.items(t.id);
      if (items.size() != 1) continue;
      it.remove();
      JSONObject row;
      try {
        row = row(t, items.get(0));
      } catch (Exception unreadable) {
        continue; // JSON put only fails on NaN numbers; never expected
      }
      try {
        int height = store.secret(items.get(0).id).optInt("height");
        if (height > 0) row.put("height", height);
      } catch (Exception noSecret) {
        // Shown without its picture height rather than not at all.
      }
      rows.add(row);
    }
    return rows;
  }

  static JSONObject row(TaskStore.Task t, TaskStore.Item i) throws Exception {
    String jobState = jobState(i.state);
    JSONObject row =
        new JSONObject()
            .put("capture", true)
            .put("captureTask", t.id)
            .put("captureItem", i.id)
            // Never a real job id: actions of these rows go to the task system.
            .put("job", -i.id)
            .put("recovering", false)
            .put("jobState", jobState)
            .put("state", DownloadHistory.label(jobState))
            .put("name", i.label.isBlank() ? t.title : i.label)
            .put("host", i.pageHost)
            .put("type", "VIDEO")
            .put("mime", "video/mp4")
            .put("created", t.created)
            .put("time", Math.max(t.updated, i.updated))
            .put("bytes", i.bytes)
            .put("total", -1)
            .put("phase", phase(i.state))
            .put("segments", 0)
            .put("segment", 0)
            .put("error", i.error)
            .put("uri", TaskManager.DONE.equals(i.state) ? i.uri : "")
            .put("canOpenPage", true);
    if (TaskManager.DOWNLOADING.equals(i.state)) row.put("percent", i.percent);
    if (i.durationMs > 0) row.put("duration", i.durationMs);
    return row;
  }

  static String jobState(String item) {
    switch (item) {
      case TaskManager.WAITING:
        return "QUEUED";
      case TaskManager.CHECKING:
        return "PREPARING";
      case TaskManager.DOWNLOADING:
        return "DOWNLOADING";
      case TaskManager.DONE:
        return "COMPLETED";
      case TaskManager.I_CANCELED:
        return "CANCELED";
      default:
        return "FAILED";
    }
  }

  private static String phase(String item) {
    switch (item) {
      case TaskManager.WAITING:
        return "저장 대기열에서 차례를 기다리는 중";
      case TaskManager.CHECKING:
        return "페이지 여는 중";
      case TaskManager.DOWNLOADING:
        return "플레이어가 받는 영상 저장 중";
      default:
        return "";
    }
  }

  /** Download list order: running, then waiting, then the rest newest first. */
  static void sort(List<JSONObject> rows) {
    rows.sort(
        (a, b) -> {
          int ra = rank(a), rb = rank(b);
          if (ra != rb) return Integer.compare(ra, rb);
          return ra == 2 ? Long.compare(b.optLong("created"), a.optLong("created")) : 0;
        });
  }

  private static int rank(JSONObject row) {
    String s = row.optString("jobState");
    if (s.equals("PREPARING") || s.equals("DOWNLOADING") || s.equals("FINALIZING")) return 0;
    return s.equals("QUEUED") ? 1 : 2;
  }
}
