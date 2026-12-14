package com.adownloader.app.ui;

import android.app.Activity;
import android.net.Uri;
import android.view.*;
import android.widget.*;
import androidx.recyclerview.widget.*;
import com.adownloader.app.R;
import com.adownloader.app.tasks.*;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import java.util.*;

/**
 * Batch and merge tasks in the downloads tab, shown apart from single downloads: kind, state,
 * overall progress, and the actions the state allows. A card opens the per-item view (each item's
 * number, state, progress and failure reason; failed items can be retried individually).
 */
final class TaskCards extends RecyclerView.Adapter<TaskCards.Holder> {
  private final Activity activity;
  List<TaskStore.Task> rows = new ArrayList<>();

  TaskCards(Activity activity) {
    this.activity = activity;
  }

  private TaskManager tasks() {
    return TaskManager.get(activity);
  }

  @Override
  public int getItemCount() {
    return rows.size();
  }

  @Override
  public Holder onCreateViewHolder(ViewGroup parent, int type) {
    return new Holder(activity.getLayoutInflater().inflate(R.layout.item_task, parent, false));
  }

  @Override
  public void onBindViewHolder(Holder h, int position) {
    TaskStore.Task t = rows.get(position);
    boolean batch = t.kind == TaskStore.Kind.BATCH;
    String multi = "MULTI_PAGE".equals(t.settings.optString("kind")) ? " · 여러 페이지" : "";
    boolean capture = batch && t.settings.optBoolean("capture");
    h.kind.setText(
        capture
            ? (t.settings.optBoolean("manual") ? "재생 저장 · 이 탭" : "재생 저장 대기열") + multi
            : batch ? "일괄 다운로드" + multi : "영상 병합");
    h.icon.setImageResource(batch ? R.drawable.ic_download : R.drawable.ic_media);
    h.title.setText(t.title);
    String state = batch ? TaskText.batchState(t.state) : TaskText.mergeState(t.state);
    h.subtitle.setText(state + (t.phase.isEmpty() ? "" : " · " + t.phase));
    boolean failed = TaskText.failedTask(t.state);
    h.subtitle.setTextColor(activity.getColor(failed ? R.color.danger : R.color.ink_muted));
    boolean running = TaskText.activeTask(t.state);
    h.progress.setVisibility(running || TaskManager.PAUSED.equals(t.state) ? View.VISIBLE : View.GONE);
    h.progress.setProgressCompat(t.percent, true);
    String detail = TaskText.error(t.error);
    if (!batch && TaskManager.COMPLETED.equals(t.state))
      detail =
          t.settings.optString("outputName")
              + " · "
              + DownloadHistory.size(activity, t.settings.optLong("outputBytes"))
              + " · "
              + DownloadHistory.duration(t.settings.optLong("outputDurationMs"))
              + (t.settings.optInt("deletedSources") > 0 ? "\n원본 " + t.settings.optInt("deletedSources") + "개 삭제됨 (검증 후)" : "")
              + (t.settings.optString("sourcesKept").startsWith("OUTPUT_")
                  ? "\n결과 파일 저장을 다시 확인하지 못해 원본은 지우지 않았어요"
                  : "");
    if (detail.isEmpty()) detail = running ? t.percent + "%" : "";
    h.detail.setText(detail);
    h.detail.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
    h.diagnostic.setOnClickListener(v -> TaskDiagnostics.download(activity, t.id));
    h.itemView.setOnClickListener(v -> details(t));
    actions(h, t);
  }

  private void actions(Holder h, TaskStore.Task t) {
    h.primary.setVisibility(View.GONE);
    h.secondary.setVisibility(View.GONE);
    boolean batch = t.kind == TaskStore.Kind.BATCH;
    String s = t.state;
    if (batch) {
      if (TaskManager.ACTIVE.equals(s)) {
        // A capture follows the page's player and cannot be paused, only canceled.
        if (!t.settings.optBoolean("capture")) button(h.primary, "일시정지", () -> tasks().pause(t.id));
        button(h.secondary, "취소", () -> confirmCancel(t));
      } else if (TaskManager.PAUSED.equals(s)) {
        button(h.primary, "재개", () -> tasks().resume(t.id));
        button(h.secondary, "취소", () -> confirmCancel(t));
      } else if (TaskManager.NEEDS_DECISION.equals(s) || TaskManager.HELD.equals(s)) {
        button(h.primary, "선택", () -> decide(t));
        button(h.secondary, "취소", () -> confirmCancel(t));
      } else if (TaskManager.COMPLETED_WITH_FAILURES.equals(s)) {
        button(h.primary, "실패 재시도", () -> tasks().retry(t.id, null));
        button(h.secondary, "기록 삭제", () -> tasks().delete(t.id));
      } else if (TaskManager.MERGE_FAILED.equals(s)) {
        button(h.primary, "병합 다시 시작", () -> restartChild(t));
        button(h.secondary, "기록 삭제", () -> tasks().delete(t.id));
      } else if (TaskManager.MERGING.equals(s)) {
        button(h.secondary, "취소", () -> confirmCancel(t));
      } else button(h.secondary, "기록 삭제", () -> tasks().delete(t.id));
    } else {
      if (TaskManager.QUEUED.equals(s) || TaskManager.RUNNING.equals(s)) button(h.secondary, "병합 취소", () -> confirmCancel(t));
      else if (TaskManager.COMPLETED.equals(s)) {
        String output = t.settings.optString("output");
        if (!output.isEmpty()) button(h.primary, "열기", () -> MediaOpener.open(activity, output, "video/mp4"));
        button(h.secondary, "기록 삭제", () -> tasks().delete(t.id));
      } else {
        button(h.primary, "다시 시작", () -> tasks().restartMerge(t.id));
        button(h.secondary, "기록 삭제", () -> tasks().delete(t.id));
      }
    }
  }

  private void restartChild(TaskStore.Task batch) {
    tasks()
        .execute(
            () -> {
              for (TaskStore.Task child : tasks().store.tasks())
                if (child.parent == batch.id && child.kind == TaskStore.Kind.MERGE) {
                  tasks().restartMerge(child.id);
                  return;
                }
              tasks().decide(batch.id, TaskManager.Decision.MERGE_WITHOUT_FAILED);
            });
  }

  private static void button(MaterialButton b, String label, Runnable action) {
    b.setVisibility(View.VISIBLE);
    b.setText(label);
    b.setOnClickListener(v -> action.run());
  }

  private void confirmCancel(TaskStore.Task t) {
    boolean batch = t.kind == TaskStore.Kind.BATCH;
    UiSheets.action(
        activity,
        R.drawable.ic_block,
        batch ? "일괄 다운로드 취소" : "병합 취소",
        batch
            ? "아직 받지 않은 항목을 모두 취소합니다. 이미 받은 영상은 유지됩니다."
            : "병합을 중단하고 만들던 결과 파일과 임시 파일을 정리합니다. 원본 영상은 그대로입니다.",
        "계속",
        "취소",
        () -> tasks().cancel(t.id),
        null,
        null);
  }

  /** Some items failed in a batch that should be merged: the user chooses what happens. */
  void decide(TaskStore.Task t) {
    tasks()
        .execute(
            () -> {
              List<TaskStore.Item> items = tasks().store.items(t.id);
              List<String> failed = new ArrayList<>();
              for (TaskStore.Item i : items)
                if (TaskManagerStates.failed(i.state)) failed.add("#" + i.number + " " + TaskText.itemState(i.state));
              activity.runOnUiThread(
                  () -> {
                    LinearLayout root = new LinearLayout(activity);
                    root.setOrientation(LinearLayout.VERTICAL);
                    int pad = UiSheets.dp(activity, 24);
                    root.setPadding(pad, pad, pad, pad);
                    TextView title = new TextView(activity);
                    title.setTextAppearance(R.style.UiTitle);
                    title.setText("일부 영상을 받지 못했습니다");
                    root.addView(title);
                    TextView body = new TextView(activity);
                    body.setTextAppearance(R.style.UiBody);
                    body.setPadding(0, UiSheets.dp(activity, 8), 0, UiSheets.dp(activity, 8));
                    body.setText(
                        "누락된 채로 자동 병합하지 않았습니다.\n실패: "
                            + String.join(", ", failed.subList(0, Math.min(10, failed.size())))
                            + (failed.size() > 10 ? " 외 " + (failed.size() - 10) + "개" : ""));
                    root.addView(body);
                    BottomSheetDialog[] holder = new BottomSheetDialog[1];
                    for (Object[] option :
                        new Object[][] {
                          {"실패 항목 재시도", TaskManager.Decision.RETRY_FAILED},
                          {"실패 항목 제외 후 병합", TaskManager.Decision.MERGE_WITHOUT_FAILED},
                          {"병합 보류", TaskManager.Decision.HOLD},
                          {"작업 취소", TaskManager.Decision.CANCEL}
                        }) {
                      MaterialButton b = new MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
                      b.setText((String) option[0]);
                      b.setOnClickListener(
                          v -> {
                            if (holder[0] != null) holder[0].dismiss();
                            tasks().decide(t.id, (TaskManager.Decision) option[1]);
                          });
                      root.addView(b, new LinearLayout.LayoutParams(-1, UiSheets.dp(activity, 52)));
                    }
                    holder[0] = UiSheets.show(activity, root, false);
                  });
            });
  }

  /** Per-item view: number, label, state, progress and reason; failed items can be retried. */
  void details(TaskStore.Task t) {
    tasks()
        .execute(
            () -> {
              List<TaskStore.Item> items = tasks().store.items(t.id);
              activity.runOnUiThread(() -> showDetails(t, items));
            });
  }

  private void showDetails(TaskStore.Task t, List<TaskStore.Item> items) {
    View content = activity.getLayoutInflater().inflate(R.layout.sheet_list, null);
    boolean batch = t.kind == TaskStore.Kind.BATCH;
    boolean capture = batch && t.settings.optBoolean("capture");
    ((TextView) content.findViewById(R.id.sheet_title)).setText(t.title);
    int done = 0, failed = 0;
    for (TaskStore.Item i : items) {
      if (TaskManager.DONE.equals(i.state)) done++;
      if (TaskManagerStates.failed(i.state)) failed++;
    }
    ((TextView) content.findViewById(R.id.sheet_subtitle))
        .setText(
            batch
                ? "전체 " + items.size() + "개 · 완료 " + done + " · 실패 " + failed + " · 진행률 " + t.percent + "%"
                : "영상 " + items.size() + "개 · " + TaskText.mergeState(t.state) + " · " + t.percent + "%");
    Set<Long> selected = new HashSet<>();
    RecyclerView list = content.findViewById(R.id.sheet_list);
    list.setLayoutManager(new LinearLayoutManager(activity));
    list.setAdapter(
        new RecyclerView.Adapter<BatchSheet.Holder>() {
          @Override
          public int getItemCount() {
            return items.size();
          }

          @Override
          public BatchSheet.Holder onCreateViewHolder(ViewGroup parent, int type) {
            return new BatchSheet.Holder(activity.getLayoutInflater().inflate(R.layout.item_batch_entry, parent, false));
          }

          @Override
          public void onBindViewHolder(BatchSheet.Holder h, int position) {
            TaskStore.Item i = items.get(position);
            h.handle.setVisibility(View.GONE);
            h.number.setText("#" + i.number);
            h.title.setText(i.label);
            boolean retryable =
                batch
                    && (TaskManager.I_FAILED.equals(i.state) || TaskManager.NO_MEDIA.equals(i.state) || TaskManager.I_CANCELED.equals(i.state));
            h.check.setVisibility(retryable ? View.VISIBLE : View.INVISIBLE);
            h.check.setOnCheckedChangeListener(null);
            h.check.setChecked(selected.contains(i.id));
            h.check.setOnCheckedChangeListener((b, on) -> {
              if (on) selected.add(i.id);
              else selected.remove(i.id);
            });
            List<String> info = new ArrayList<>();
            info.add(
                batch
                    ? (capture ? TaskText.captureItemState(i.state) : TaskText.itemState(i.state))
                    : (i.durationMs > 0 ? DownloadHistory.duration(i.durationMs) : ""));
            if (batch && i.percent > 0 && !TaskManager.DONE.equals(i.state)) info.add(i.percent + "%");
            if (i.bytes > 0)
              info.add(
                  DownloadHistory.size(activity, i.bytes)
                      + (i.total > 0 && !capture ? " / " + DownloadHistory.size(activity, i.total) : ""));
            if (!i.pageHost.isEmpty()) info.add(i.pageHost);
            String reason = TaskText.error(i.error);
            h.info.setText(String.join(" · ", info) + (reason.isEmpty() ? "" : "\n" + reason));
            h.info.setTextColor(activity.getColor(TaskManagerStates.failed(i.state) ? R.color.danger : R.color.ink_muted));
            if (TaskManager.DONE.equals(i.state) && !i.uri.isEmpty())
              h.itemView.setOnClickListener(v -> MediaOpener.open(activity, i.uri, "video/mp4"));
            else h.itemView.setOnClickListener(null);
            LinearProgressIndicator bar = h.itemView.findViewById(R.id.entry_progress);
            boolean moving = TaskManager.DOWNLOADING.equals(i.state) || TaskManager.I_PAUSED.equals(i.state);
            bar.setVisibility(moving ? View.VISIBLE : View.GONE);
            bar.setProgressCompat(i.percent, false);
          }
        });
    LinearLayout root = (LinearLayout) content;
    if (batch) {
      LinearLayout row = new LinearLayout(activity);
      int pad = UiSheets.dp(activity, 16);
      row.setPadding(pad, 0, pad, pad);
      MaterialButton retry = new MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
      retry.setText("선택한 실패 항목 재시도");
      retry.setOnClickListener(v -> {
        if (selected.isEmpty()) {
          Toast.makeText(activity, "재시도할 실패 항목을 선택해 주세요.", Toast.LENGTH_SHORT).show();
          return;
        }
        tasks().retry(t.id, new HashSet<>(selected));
        Toast.makeText(activity, selected.size() + "개 항목을 다시 시도합니다.", Toast.LENGTH_SHORT).show();
      });
      row.addView(retry, new LinearLayout.LayoutParams(0, UiSheets.dp(activity, 52), 1));
      root.addView(row);
    }
    BottomSheetDialog d = UiSheets.show(activity, content, true);
    content.findViewById(R.id.sheet_close).setOnClickListener(v -> d.dismiss());
    content.findViewById(R.id.sheet_empty).setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
  }

  static final class Holder extends RecyclerView.ViewHolder {
    final ImageView icon;
    final TextView kind, title, subtitle, detail;
    final LinearProgressIndicator progress;
    final MaterialButton primary, secondary, diagnostic;

    Holder(View v) {
      super(v);
      icon = v.findViewById(R.id.task_icon);
      kind = v.findViewById(R.id.task_kind);
      title = v.findViewById(R.id.task_title);
      subtitle = v.findViewById(R.id.task_subtitle);
      detail = v.findViewById(R.id.task_detail);
      progress = v.findViewById(R.id.task_progress);
      primary = v.findViewById(R.id.task_primary);
      secondary = v.findViewById(R.id.task_secondary);
      diagnostic = v.findViewById(R.id.task_diagnostic);
    }
  }

  /** State groups shared by the card and the detail view. */
  static final class TaskManagerStates {
    static boolean failed(String state) {
      return TaskManager.I_FAILED.equals(state)
          || TaskManager.BLOCKED.equals(state)
          || TaskManager.NO_MEDIA.equals(state)
          || TaskManager.I_CANCELED.equals(state);
    }
  }
}
