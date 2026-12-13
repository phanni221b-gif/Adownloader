package com.adownloader.app.ui;

import android.app.Activity;
import android.net.Uri;
import android.view.*;
import android.widget.*;
import androidx.recyclerview.widget.*;
import com.adownloader.app.R;
import com.adownloader.app.merge.*;
import com.adownloader.app.tasks.*;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.materialswitch.MaterialSwitch;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

/**
 * Merge setup for the videos in the merge workspace: the order (drag, or sort by natural file name, date or
 * length), each clip's length and the total, the method the inputs allow (analysed on the device,
 * offline) with the estimated size, the mode, the result name, where to save it and whether the
 * originals are removed after the result is verified.
 */
public final class MergeSheet {
  public static final class Clip {
    final Uri uri;
    final String name;
    final long time, bytes;
    long durationMs;
    ClipInfo info;

    public Clip(Uri uri, String name, long time, long durationMs, long bytes) {
      this.uri = uri;
      this.name = name == null ? "" : name;
      this.time = time;
      this.durationMs = durationMs;
      this.bytes = bytes;
    }
  }

  public interface FolderPicker {
    void pick(java.util.function.Consumer<Uri> picked);
  }

  static final String[] FOLDERS = {"Movies/Adownloader/", "Movies/", "DCIM/Adownloader/"};

  private final Activity activity;
  private final List<Clip> clips;
  private final FolderPicker picker;
  private final java.util.function.Consumer<String> notice;
  private final java.util.function.Consumer<List<String>> started;
  private final ExecutorService io = Executors.newSingleThreadExecutor();
  private MergePlanner.Mode mode = MergePlanner.Mode.AUTO;
  private String relativePath = FOLDERS[0];
  private Uri tree;
  private View content;
  private BottomSheetDialog dialog;
  private MergePlanner.Plan plan;
  private boolean analyzed;
  private final Adapter adapter = new Adapter();

  private MergeSheet(
      Activity activity,
      List<Clip> clips,
      FolderPicker picker,
      java.util.function.Consumer<String> notice,
      java.util.function.Consumer<List<String>> started) {
    this.activity = activity;
    this.clips = new ArrayList<>(clips);
    this.picker = picker;
    this.notice = notice;
    this.started = started;
  }

  public static void show(Activity activity, List<Clip> clips, FolderPicker picker, java.util.function.Consumer<String> notice) {
    show(activity, clips, picker, notice, null);
  }

  /** As above; {@code started} gets the merged videos' addresses once the merge has started. */
  public static void show(
      Activity activity,
      List<Clip> clips,
      FolderPicker picker,
      java.util.function.Consumer<String> notice,
      java.util.function.Consumer<List<String>> started) {
    new MergeSheet(activity, clips, picker, notice, started).open();
  }

  private void open() {
    content = activity.getLayoutInflater().inflate(R.layout.sheet_merge, null);
    RecyclerView list = content.findViewById(R.id.merge_list);
    list.setLayoutManager(new LinearLayoutManager(activity));
    list.setAdapter(adapter);
    ItemTouchHelper drag =
        new ItemTouchHelper(
            new ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP | ItemTouchHelper.DOWN, 0) {
              @Override
              public boolean onMove(RecyclerView rv, RecyclerView.ViewHolder from, RecyclerView.ViewHolder to) {
                int a = from.getBindingAdapterPosition(), b = to.getBindingAdapterPosition();
                if (a < 0 || b < 0) return false;
                Collections.swap(clips, a, b);
                adapter.notifyItemMoved(a, b);
                return true;
              }

              @Override
              public void clearView(RecyclerView rv, RecyclerView.ViewHolder holder) {
                super.clearView(rv, holder);
                refresh();
              }

              @Override
              public void onSwiped(RecyclerView.ViewHolder holder, int direction) {}

              @Override
              public boolean isLongPressDragEnabled() {
                return false;
              }
            });
    drag.attachToRecyclerView(list);
    adapter.drag = drag;
    content.findViewById(R.id.merge_sort_name).setOnClickListener(v -> sort(Comparator.comparing((Clip c) -> c.name, NaturalOrder.INSTANCE)));
    content.findViewById(R.id.merge_sort_date).setOnClickListener(v -> sort(Comparator.comparingLong(c -> c.time)));
    content.findViewById(R.id.merge_sort_length).setOnClickListener(v -> sort(Comparator.comparingLong(c -> c.durationMs)));
    content.findViewById(R.id.merge_reverse).setOnClickListener(v -> {
      Collections.reverse(clips);
      refresh();
    });
    ((ChipGroup) content.findViewById(R.id.merge_mode)).setOnCheckedStateChangeListener((g, ids) -> {
      if (ids.isEmpty()) return;
      int id = ids.get(0);
      mode = id == R.id.merge_mode_lossless ? MergePlanner.Mode.LOSSLESS : id == R.id.merge_mode_compatible ? MergePlanner.Mode.COMPATIBLE : id == R.id.merge_mode_join ? MergePlanner.Mode.JOIN : MergePlanner.Mode.AUTO;
      replan();
    });
    autoName = firstClipName();
    ((EditText) content.findViewById(R.id.merge_name)).setText(autoName);
    content.findViewById(R.id.merge_destination_change).setOnClickListener(this::chooseFolder);
    MaterialSwitch delete = content.findViewById(R.id.merge_delete_sources);
    delete.setOnCheckedChangeListener((b, on) -> {
      if (on)
        Toast.makeText(activity, "병합 결과의 길이·트랙·재생 검증이 끝난 뒤에만 원본을 삭제합니다. 삭제한 원본은 복구할 수 없습니다.", Toast.LENGTH_LONG).show();
    });
    content.findViewById(R.id.merge_start).setOnClickListener(v -> start());
    dialog = UiSheets.show(activity, content, true);
    dialog.setOnDismissListener(d -> io.shutdownNow());
    content.findViewById(R.id.merge_close).setOnClickListener(v -> dialog.dismiss());
    refresh();
    analyze();
  }

  private void sort(Comparator<Clip> order) {
    clips.sort(order);
    refresh();
  }

  private void chooseFolder(View anchor) {
    androidx.appcompat.widget.PopupMenu menu = new androidx.appcompat.widget.PopupMenu(activity, anchor);
    for (int i = 0; i < FOLDERS.length; i++) menu.getMenu().add(0, i, i, FOLDERS[i]);
    if (picker != null) menu.getMenu().add(0, 99, 99, "다른 폴더 선택…");
    menu.setOnMenuItemClickListener(item -> {
      if (item.getItemId() == 99)
        picker.pick(uri -> {
          if (uri == null) return;
          tree = uri;
          refresh();
        });
      else {
        tree = null;
        relativePath = FOLDERS[item.getItemId()];
        refresh();
      }
      return true;
    });
    menu.show();
  }

  /** Reads every clip's format on the device (no network); then shows what the merge will do. */
  private void analyze() {
    List<Clip> snapshot = new ArrayList<>(clips);
    io.execute(() -> {
      for (int i = 0; i < snapshot.size(); i++) {
        Clip c = snapshot.get(i);
        try {
          c.info = MediaAnalyzer.analyze(activity, c.uri, i);
          if (c.info.durationUs > 0) c.durationMs = c.info.durationUs / 1000;
        } catch (Exception unreadable) {
          c.info = null;
        }
      }
      activity.runOnUiThread(() -> {
        if (dialog == null || !dialog.isShowing()) return;
        analyzed = true;
        refresh();
        replan();
      });
    });
  }

  private void replan() {
    if (!analyzed || content == null) return;
    List<ClipInfo> infos = new ArrayList<>();
    for (Clip c : clips) {
      if (c.info == null) {
        plan = null;
        ((TextView) content.findViewById(R.id.merge_analysis)).setText("읽을 수 없는 영상이 있습니다: " + c.name);
        content.findViewById(R.id.merge_start).setEnabled(false);
        return;
      }
      infos.add(c.info);
    }
    plan = MergePlanner.plan(infos, mode);
    StringBuilder text = new StringBuilder();
    if (plan.refused) text.append("병합할 수 없음: ").append(TaskText.mergeCode(plan.refusal) == null ? plan.refusal : TaskText.mergeCode(plan.refusal));
    else if (plan.method == MergePlanner.Method.STREAM_COPY) text.append("무손실 병합 (재인코딩 없음 · 원본 화질과 음질 그대로)");
    else if (plan.method == MergePlanner.Method.JOIN)
      text.append("단순 이어붙이기 (재인코딩 없음 · 영상마다 원래 크기와 화질 그대로)\n플레이어에 따라 화면 크기가 바뀌는 지점에서 잠깐 어색하거나 크기가 첫 영상에 맞춰질 수 있습니다\n삼성 동영상 플레이어 등 일부 플레이어는 이 파일을 열지 못할 수 있어, 원본 삭제를 켜도 원본은 지우지 않습니다");
    else {
      text.append("호환성 병합 (재인코딩) · ")
          .append(plan.width).append("×").append(plan.height)
          .append(" · H.264").append(plan.audio ? "/AAC" : "")
          .append(" · 최대 ").append(Math.round(plan.frameRate)).append("fps");
      if (plan.joinFallback) text.append("\n재인코딩이 이 기기에서 실패하면 단순 이어붙이기로 저장합니다");
    }
    List<String> reasons = new ArrayList<>();
    for (String r : plan.incompatibilities) reasons.add(TaskText.incompatibility(r));
    for (String n : plan.notes) reasons.add(TaskText.incompatibility(n));
    if (!reasons.isEmpty()) text.append("\n").append(String.join(", ", reasons));
    ((TextView) content.findViewById(R.id.merge_analysis)).setText(text);
    content.findViewById(R.id.merge_start).setEnabled(!plan.refused && clips.size() >= 2);
    refresh();
  }

  // The default name: the first clip's title. It follows the order until the user types a name.
  private String autoName = "";

  private String firstClipName() {
    String name = clips.isEmpty() ? "" : clips.get(0).name;
    int dot = name.lastIndexOf('.');
    if (dot > 0) name = name.substring(0, dot);
    return name.isBlank() ? MergeEngine.fileName("").replace(".mp4", "") : name;
  }

  private void refresh() {
    if (content == null) return;
    adapter.notifyDataSetChanged();
    EditText nameField = content.findViewById(R.id.merge_name);
    if (nameField.getText().toString().equals(autoName)) {
      autoName = firstClipName();
      if (!nameField.getText().toString().equals(autoName)) nameField.setText(autoName);
    }
    long total = 0;
    for (Clip c : clips) total += Math.max(0, c.durationMs);
    String size =
        plan == null || plan.refused
            ? "확인 중"
            : "약 " + DownloadHistory.size(activity, plan.estimatedBytes);
    ((TextView) content.findViewById(R.id.merge_summary))
        .setText(clips.size() + "개 · 전체 재생시간 " + DownloadHistory.duration(total) + " · 예상 크기 " + size);
    StringBuilder order = new StringBuilder("병합 순서: ");
    for (int i = 0; i < clips.size(); i++) {
      if (i == 4 && clips.size() > 5) {
        order.append(" → … → ").append(clips.size()).append(". ").append(clips.get(clips.size() - 1).name);
        break;
      }
      if (i > 0) order.append(" → ");
      order.append(i + 1).append(". ").append(clips.get(i).name);
    }
    ((TextView) content.findViewById(R.id.merge_order)).setText(order);
    ((TextView) content.findViewById(R.id.merge_destination)).setText("저장 위치: " + (tree != null ? "선택한 폴더" : relativePath));
  }

  private void start() {
    if (clips.size() < 2 || plan == null || plan.refused) return;
    String name = ((EditText) content.findViewById(R.id.merge_name)).getText().toString();
    JSONObject settings = new JSONObject();
    try {
      settings
          .put("mode", mode.name())
          .put("name", MergeEngine.fileName(name).replace(".mp4", ""))
          .put("deleteSources", ((MaterialSwitch) content.findViewById(R.id.merge_delete_sources)).isChecked());
      if (tree != null) settings.put("tree", tree.toString());
      else settings.put("relativePath", relativePath);
    } catch (Exception ignored) {
    }
    List<TaskManager.MergeSource> sources = new ArrayList<>();
    for (Clip c : clips) sources.add(new TaskManager.MergeSource(c.uri, c.name, c.durationMs));
    dialog.dismiss();
    TaskManager.get(activity)
        .createMerge(
            settings.optString("name"),
            sources,
            settings,
            id -> {
              if (id > 0 && started != null) {
                List<String> merged = new ArrayList<>();
                for (Clip c : clips) merged.add(c.uri.toString());
                activity.runOnUiThread(
                    () -> {
                      if (!activity.isFinishing() && !activity.isDestroyed()) started.accept(merged);
                    });
              } else notice.accept(id > 0 ? "영상 " + clips.size() + "개 병합을 시작했습니다. 다운로드 탭에서 진행 상황을 볼 수 있습니다." : "병합을 시작하지 못했습니다.");
            });
  }

  private final class Adapter extends RecyclerView.Adapter<BatchSheet.Holder> {
    ItemTouchHelper drag;

    @Override
    public int getItemCount() {
      return clips.size();
    }

    @Override
    public BatchSheet.Holder onCreateViewHolder(ViewGroup parent, int type) {
      return new BatchSheet.Holder(activity.getLayoutInflater().inflate(R.layout.item_batch_entry, parent, false));
    }

    @Override
    @SuppressWarnings("ClickableViewAccessibility")
    public void onBindViewHolder(BatchSheet.Holder h, int position) {
      Clip c = clips.get(position);
      h.check.setVisibility(View.GONE);
      h.number.setText(String.valueOf(position + 1));
      h.title.setText(c.name);
      List<String> info = new ArrayList<>();
      info.add(c.durationMs > 0 ? DownloadHistory.duration(c.durationMs) : "길이 확인 중");
      if (c.info != null) {
        info.add(c.info.displayWidth() + "×" + c.info.displayHeight());
        info.add(codec(c.info.videoMime) + (c.info.hasAudio ? "/" + codec(c.info.audioMime) : " · 오디오 없음"));
        if (c.info.frameRate > 0) info.add(Math.round(c.info.frameRate) + "fps");
      }
      if (c.bytes > 0) info.add(DownloadHistory.size(activity, c.bytes));
      h.info.setText(String.join(" · ", info));
      h.handle.setOnTouchListener((v, event) -> {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN && drag != null) drag.startDrag(h);
        return false;
      });
    }
  }

  static String codec(String mime) {
    switch (mime == null ? "" : mime) {
      case "video/avc":
        return "H.264";
      case "video/hevc":
        return "H.265";
      case "video/x-vnd.on2.vp9":
        return "VP9";
      case "video/x-vnd.on2.vp8":
        return "VP8";
      case "video/av01":
        return "AV1";
      case "video/mp4v-es":
        return "MPEG-4";
      case "audio/mp4a-latm":
        return "AAC";
      case "audio/opus":
        return "Opus";
      case "audio/vorbis":
        return "Vorbis";
      case "audio/mpeg":
        return "MP3";
      default:
        return mime == null ? "" : mime.replaceFirst("^(video|audio)/", "");
    }
  }
}
