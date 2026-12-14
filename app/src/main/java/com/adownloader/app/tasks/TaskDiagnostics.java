package com.adownloader.app.tasks;

import android.app.Activity;
import android.content.Context;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

/**
 * Diagnostic reports for batches and merges, saved with the existing "diagnostic file to Downloads"
 * path. Only counts, numbers, states, codes, formats and timings: no page or media address, host,
 * file name, cookie, header or token.
 */
public final class TaskDiagnostics {
  private TaskDiagnostics() {}

  static JSONObject batch(TaskStore.Task task, List<TaskStore.Item> items) {
    JSONObject o = new JSONObject();
    try {
      int total = 0, done = 0, failed = 0, blocked = 0, noMedia = 0, excluded = 0, active = 0;
      JSONArray failedNumbers = new JSONArray(), blockedNumbers = new JSONArray(), excludedNumbers = new JSONArray(),
          errors = new JSONArray();
      for (TaskStore.Item i : items) {
        total++;
        switch (i.state) {
          case TaskManager.DONE:
            done++;
            break;
          case TaskManager.BLOCKED:
            blocked++;
            blockedNumbers.put(i.number);
            break;
          case TaskManager.NO_MEDIA:
            noMedia++;
            failedNumbers.put(i.number);
            break;
          case TaskManager.EXCLUDED:
            excluded++;
            excludedNumbers.put(i.number);
            // "Merge without the failed items" keeps the original failure as "<STATE>:<code>": the
            // diagnostic still names those numbers under their category.
            String before = i.error.contains(":") ? i.error.substring(0, i.error.indexOf(':')) : i.error;
            if (TaskManager.BLOCKED.equals(before)) {
              blocked++;
              blockedNumbers.put(i.number);
            } else if (TaskManager.NO_MEDIA.equals(before)
                || TaskManager.I_FAILED.equals(before)
                || TaskManager.I_CANCELED.equals(before)) {
              failed++;
              failedNumbers.put(i.number);
            }
            break;
          case TaskManager.I_FAILED:
          case TaskManager.I_CANCELED:
            failed++;
            failedNumbers.put(i.number);
            break;
          default:
            active++;
        }
        if (!i.error.isEmpty()) errors.put(new JSONObject().put("number", i.number).put("state", i.state).put("error", i.error));
      }
      o.put("kind", "BATCH")
          .put("groupId", task.id)
          .put("mode", task.settings.optString("kind"))
          .put("save", task.settings.optString("save"))
          .put("mergeMode", task.settings.optString("mergeMode"))
          .put("capture", task.settings.optBoolean("capture"))
          .put("state", task.state)
          .put("totalItems", total)
          .put("completedItems", done)
          .put("failedItems", failed + noMedia)
          .put("blockedItems", blocked)
          .put("excludedItems", excluded)
          .put("activeItems", active)
          .put("failedNumbers", failedNumbers)
          .put("blockedNumbers", blockedNumbers)
          .put("excludedNumbers", excludedNumbers)
          .put("itemErrors", errors)
          .put("storageError", hasStorage(errors))
          .put("elapsedMs", Math.max(0, task.updated - task.created));
    } catch (JSONException impossible) {
    }
    return o;
  }

  private static boolean hasStorage(JSONArray errors) {
    for (int i = 0; i < errors.length(); i++)
      if (errors.optJSONObject(i).optString("error").contains("STORAGE")) return true;
    return false;
  }

  static JSONObject merge(TaskStore.Task task, JSONObject engine) throws JSONException {
    JSONObject o = new JSONObject();
    if (task == null) return o;
    JSONObject plan = engine.optJSONObject("plan");
    o.put("kind", "MERGE")
        .put("groupId", task.id)
        .put("parentBatch", task.parent)
        .put("state", task.state)
        .put("error", task.error)
        .put("mergeMode", task.settings.optString("mode"))
        .put("method", plan == null ? "" : plan.optString("method"))
        .put("totalItems", engine.optInt("inputs"))
        .put("failedStage", engine.optString("failedStage"))
        .put("failure", engine.optString("failure"))
        .put("failureDetail", engine.optString("failureDetail"))
        .put("fallback", engine.optJSONObject("fallback") == null ? JSONObject.NULL : engine.optJSONObject("fallback"))
        .put("publishedAs", engine.optString("publishedAs"))
        .put("publishAttempts", engine.optJSONArray("publishAttempts") == null ? new JSONArray() : engine.optJSONArray("publishAttempts"))
        .put("codecCompatibility", plan == null ? JSONObject.NULL : new JSONObject()
            .put("streamCopyCompatible", plan.optBoolean("streamCopyCompatible"))
            .put("incompatibilities", plan.optJSONArray("incompatibilities"))
            .put("notes", plan.optJSONArray("notes"))
            .put("target", plan.optJSONObject("target") == null ? JSONObject.NULL : plan.optJSONObject("target")))
        .put("timestampIssues", engine.optJSONArray("timestampIssues") == null ? new JSONArray() : engine.optJSONArray("timestampIssues"))
        .put("storage", engine.optJSONObject("storage") == null ? JSONObject.NULL : engine.optJSONObject("storage"))
        .put("integrity", engine.optJSONObject("verification") == null ? JSONObject.NULL : engine.optJSONObject("verification"))
        .put("stageMs", engine.optJSONObject("timingsMs") == null ? new JSONObject() : engine.optJSONObject("timingsMs"))
        .put("clips", engine.optJSONArray("clips") == null ? new JSONArray() : engine.optJSONArray("clips"))
        .put("transcode", engine.optJSONObject("transcode") == null ? JSONObject.NULL : engine.optJSONObject("transcode"))
        .put("outputBytes", engine.optLong("outputBytes"))
        .put("outputDurationMs", engine.optLong("outputDurationMs"))
        .put("deletedSources", engine.optInt("deletedSources"))
        .put("keptSources", engine.optInt("keptSources"))
        .put("sourcesKept", engine.optString("sourcesKept"))
        .put("outputConfirmed", engine.optString("outputConfirmed"))
        .put("scanned", engine.has("scanned") ? engine.optBoolean("scanned") : JSONObject.NULL)
        .put("renamed", engine.has("renamed") ? engine.optBoolean("renamed") : JSONObject.NULL);
    return o;
  }

  /** The whole report for one task (a batch includes its merge), as a file in the cache. */
  public static File export(Context context, long id) throws Exception {
    TaskManager tasks = TaskManager.get(context);
    TaskStore.Task task = tasks.store.task(id);
    if (task == null) throw new FileNotFoundException("task");
    JSONObject out = new JSONObject();
    out.put("schema", "adownloader-task-diagnostic/1")
        .put("app", com.adownloader.app.BuildConfig.VERSION_NAME)
        .put("generatedAt", System.currentTimeMillis())
        .put(
            "device",
            new JSONObject()
                .put("model", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL)
                .put("sdk", android.os.Build.VERSION.SDK_INT)
                .put("soc", android.os.Build.VERSION.SDK_INT >= 31 ? android.os.Build.SOC_MODEL : ""))
        .put("task", task.kind == TaskStore.Kind.BATCH ? batch(task, tasks.store.items(id)) : task.report);
    if (task.kind == TaskStore.Kind.MERGE) out.put("items", task.report.optInt("totalItems"));
    if (task.settings.optBoolean("capture")) {
      // Play-while-saving: each page's capture report (formats, sizes, timings; no addresses).
      JSONArray captures = new JSONArray();
      for (TaskStore.Item i : tasks.store.items(id)) {
        JSONObject report;
        try {
          report = tasks.store.secret(i.id).optJSONObject("captureReport");
        } catch (Exception unreadable) {
          report = null;
        }
        captures.put(
            new JSONObject()
                .put("number", i.number)
                .put("state", i.state)
                .put("error", i.error)
                .put("bytes", i.bytes)
                .put("report", report == null ? JSONObject.NULL : report));
      }
      out.put("captures", captures);
    }
    JSONArray merges = new JSONArray();
    for (TaskStore.Task t : tasks.store.tasks()) if (t.parent == id) merges.put(t.report);
    if (merges.length() > 0) out.put("merges", merges);
    File dir = new File(context.getCacheDir(), "task-diagnostics");
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("directory");
    File file = new File(dir, "adownloader-task-" + id + "-" + System.currentTimeMillis() + ".json");
    try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
      w.write(out.toString(2));
    }
    return file;
  }

  /** Saves the report to Downloads/ADownloader/Diagnostics and shows where. */
  public static void download(Activity activity, long id) {
    Context app = activity.getApplicationContext();
    TaskManager.get(app)
        .execute(
            () -> {
              try {
                File file = export(app, id);
                var saved = com.adownloader.app.ui.DiagnosticDownloads.save(app, file);
                activity.runOnUiThread(() -> com.adownloader.app.ui.DiagnosticDownloads.showSaved(activity, saved));
              } catch (Exception failed) {
                activity.runOnUiThread(() -> com.adownloader.app.ui.DiagnosticDownloads.showFailed(activity, failed));
              }
            });
  }
}
