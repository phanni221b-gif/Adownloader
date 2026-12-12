package com.adownloader.app.ui;

import android.app.Activity;
import android.os.*;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import androidx.recyclerview.widget.*;
import com.adownloader.app.*;
import com.adownloader.app.batch.BatchPlan;
import com.adownloader.app.merge.MergePlanner;
import com.adownloader.app.tasks.TaskManager;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.chip.ChipGroup;
import java.util.*;
import org.json.JSONObject;

/**
 * Batch download setup: every video of the current page (or every page of an address list) with
 * select all / none, a start–end number range, natural number order (ascending / descending) or a
 * custom order by dragging, the save mode (each / merged / both) and an estimate of the space needed.
 * The order shown is the download order and, when merging, the merge order.
 */
public final class BatchSheet {
  public static final class Source {
    final String label;
    final MediaCandidate candidate;
    final String page;
    final String info;

    public Source(String label, MediaCandidate candidate, String page, String info) {
      this.label = label;
      this.candidate = candidate;
      this.page = page;
      this.info = info == null ? "" : info;
    }
  }

  private final Activity activity;
  private final String title;
  private final List<BatchPlan.Entry> entries = new ArrayList<>();
  private final List<BatchPlan.Entry> shown = new ArrayList<>();
  private final java.util.function.Consumer<String> notice;
  /** Told which sources went into the batch once it exists (may be null). */
  private java.util.function.BiConsumer<Long, List<Source>> created;
  private BatchPlan.Sort sort = BatchPlan.Sort.NUMBER_ASC;
  private BatchPlan.Save save = BatchPlan.Save.EACH;
  private MergePlanner.Mode mode = MergePlanner.Mode.AUTO;
  /** Save each page with play-while-saving (the save queue) instead of downloading it. */
  private boolean capture;
  private int duplicates;
  private View content;
  private BottomSheetDialog dialog;
  private final Adapter adapter = new Adapter();

  private BatchSheet(Activity activity, String title, java.util.function.Consumer<String> notice) {
    this.activity = activity;
    this.title = title;
    this.notice = notice;
  }

  public static void show(
      Activity activity, String title, List<Source> sources, java.util.function.Consumer<String> notice) {
    show(activity, title, sources, notice, null);
  }

  public static void show(
      Activity activity,
      String title,
      List<Source> sources,
      java.util.function.Consumer<String> notice,
      java.util.function.BiConsumer<Long, List<Source>> created) {
    BatchSheet sheet = new BatchSheet(activity, title, notice);
    sheet.created = created;
    for (Source s : sources) {
      String key = s.candidate != null ? s.candidate.getIdentityKey() : BatchPlan.pageKey(s.page);
      sheet.entries.add(new BatchPlan.Entry(key, s.label, 0, s));
    }
    sheet.duplicates = BatchPlan.dedupe(sheet.entries);
    BatchPlan.number(sheet.entries);
    sheet.open();
  }

  private void open() {
    content = activity.getLayoutInflater().inflate(R.layout.sheet_batch, null);
    ((TextView) content.findViewById(R.id.batch_title)).setText(title);
    RecyclerView list = content.findViewById(R.id.batch_list);
    list.setLayoutManager(new LinearLayoutManager(activity));
    list.setAdapter(adapter);
    ItemTouchHelper drag =
        new ItemTouchHelper(
            new ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP | ItemTouchHelper.DOWN, 0) {
              @Override
              public boolean onMove(RecyclerView rv, RecyclerView.ViewHolder from, RecyclerView.ViewHolder to) {
                int a = from.getBindingAdapterPosition(), b = to.getBindingAdapterPosition();
                if (a < 0 || b < 0) return false;
                Collections.swap(shown, a, b);
                adapter.notifyItemMoved(a, b);
                if (sort != BatchPlan.Sort.CUSTOM) {
                  sort = BatchPlan.Sort.CUSTOM;
                  ((ChipGroup) content.findViewById(R.id.batch_sort)).check(R.id.batch_sort_custom);
                }
                return true;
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
    content.findViewById(R.id.batch_select_all).setOnClickListener(v -> {
      BatchPlan.selectAll(entries, true);
      refresh();
    });
    content.findViewById(R.id.batch_select_none).setOnClickListener(v -> {
      BatchPlan.selectAll(entries, false);
      refresh();
    });
    EditText start = content.findViewById(R.id.batch_start), end = content.findViewById(R.id.batch_end);
    start.setText(String.valueOf(BatchPlan.minNumber(entries)));
    end.setText(String.valueOf(BatchPlan.maxNumber(entries)));
    content.findViewById(R.id.batch_range).setOnClickListener(v -> {
      try {
        BatchPlan.selectRange(entries, Integer.parseInt(start.getText().toString().trim()), Integer.parseInt(end.getText().toString().trim()));
        refresh();
      } catch (NumberFormatException invalid) {
        Toast.makeText(activity, "시작 번호와 종료 번호를 숫자로 입력해 주세요.", Toast.LENGTH_SHORT).show();
      }
    });
    ((ChipGroup) content.findViewById(R.id.batch_sort)).setOnCheckedStateChangeListener((g, ids) -> {
      if (ids.isEmpty()) return;
      int id = ids.get(0);
      BatchPlan.Sort next = id == R.id.batch_sort_desc ? BatchPlan.Sort.NUMBER_DESC : id == R.id.batch_sort_custom ? BatchPlan.Sort.CUSTOM : BatchPlan.Sort.NUMBER_ASC;
      if (next == sort) return;
      sort = next;
      if (sort != BatchPlan.Sort.CUSTOM) {
        shown.clear();
        shown.addAll(BatchPlan.sorted(entries, sort));
      }
      refresh();
    });
    ((ChipGroup) content.findViewById(R.id.batch_save)).setOnCheckedStateChangeListener((g, ids) -> {
      if (ids.isEmpty()) return;
      int id = ids.get(0);
      save = id == R.id.batch_save_merged ? BatchPlan.Save.MERGED : id == R.id.batch_save_both ? BatchPlan.Save.BOTH : BatchPlan.Save.EACH;
      content.findViewById(R.id.batch_merge_mode).setVisibility(save.merges() ? View.VISIBLE : View.GONE);
      refresh();
    });
    ((ChipGroup) content.findViewById(R.id.batch_merge_mode)).setOnCheckedStateChangeListener((g, ids) -> {
      if (ids.isEmpty()) return;
      int id = ids.get(0);
      mode = id == R.id.batch_mode_lossless ? MergePlanner.Mode.LOSSLESS : id == R.id.batch_mode_compatible ? MergePlanner.Mode.COMPATIBLE : id == R.id.batch_mode_join ? MergePlanner.Mode.JOIN : MergePlanner.Mode.AUTO;
    });
    ((ChipGroup) content.findViewById(R.id.batch_method)).setOnCheckedStateChangeListener((g, ids) -> {
      if (ids.isEmpty()) return;
      capture = ids.get(0) == R.id.batch_method_capture;
      refresh();
    });
    content.findViewById(R.id.batch_start_button).setOnClickListener(v -> start());
    shown.addAll(BatchPlan.sorted(entries, sort));
    dialog = UiSheets.show(activity, content, true);
    content.findViewById(R.id.batch_close).setOnClickListener(v -> dialog.dismiss());
    refresh();
  }

  private void refresh() {
    adapter.notifyDataSetChanged();
    List<BatchPlan.Entry> chosen = BatchPlan.chosen(shown);
    String summary = "전체 " + entries.size() + "개 · 선택 " + chosen.size() + "개";
    if (duplicates > 0) summary += " · 중복 " + duplicates + "개 제외";
    ((TextView) content.findViewById(R.id.batch_summary)).setText(summary);
    long[] estimate = BatchPlan.estimate(entries);
    long free = -1;
    try {
      free = new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes();
    } catch (RuntimeException ignored) {
    }
    String need =
        estimate[0] > 0
            ? DownloadHistory.size(activity, save == BatchPlan.Save.BOTH ? estimate[0] * 2 : estimate[0])
                + (estimate[1] > 0 ? " + 크기 미확인 " + estimate[1] + "개" : "")
            : "크기는 다운로드를 시작하면 확인됩니다";
    String text = "예상 저장공간: " + need + (save == BatchPlan.Save.BOTH ? " (개별 + 병합)" : "");
    if (free >= 0) text += "\n사용 가능: " + DownloadHistory.size(activity, free);
    if (save.merges()) text += "\n모든 영상이 받아지고 검증된 뒤, 위 순서대로 병합합니다.";
    if (capture)
      text +=
          "\n재생 저장: 페이지를 하나씩 숨은 페이지로 열어 플레이어가 받는 데이터를 고속 저장합니다. "
              + "다운로드가 막힌 사이트용이며, 끝날 때까지 앱을 열어 두어야 합니다.";
    ((TextView) content.findViewById(R.id.batch_estimate)).setText(text);
    ((TextView) content.findViewById(R.id.batch_start_button))
        .setText((capture ? "재생 저장 시작 (" : "다운로드 시작 (") + chosen.size() + "개)");
    content.findViewById(R.id.batch_start_button).setEnabled(!chosen.isEmpty() && (!save.merges() || chosen.size() >= 2));
  }

  private void start() {
    List<BatchPlan.Entry> chosen = BatchPlan.chosen(shown);
    if (chosen.isEmpty()) return;
    List<TaskManager.BatchSource> sources = new ArrayList<>();
    List<Source> used = new ArrayList<>();
    for (BatchPlan.Entry e : chosen) {
      Source s = (Source) e.ref;
      used.add(s);
      sources.add(new TaskManager.BatchSource(e.number, e.label, s.candidate, s.page));
    }
    JSONObject settings = new JSONObject();
    try {
      settings
          .put("save", save.name())
          .put("sort", sort.name())
          .put("mergeMode", mode.name())
          .put("capture", capture);
    } catch (Exception ignored) {
    }
    dialog.dismiss();
    TaskManager.get(activity)
        .createBatch(
            title,
            settings,
            sources,
            (task, queued, dupes) -> {
              // Recorded even if the screen went away meanwhile.
              if (task > 0 && created != null) created.accept(task, used);
              if (activity.isDestroyed()) return;
              if (task <= 0) notice.accept("일괄 다운로드를 시작하지 못했습니다.");
              else
                notice.accept(
                    (capture ? "재생 저장 대기열에 " : "일괄 다운로드 ") + queued + "개를 등록했습니다" + (dupes > 0 ? " (중복 " + dupes + "개 제외)" : "") + ".");
            });
  }

  private final class Adapter extends RecyclerView.Adapter<Holder> {
    ItemTouchHelper drag;

    @Override
    public int getItemCount() {
      return shown.size();
    }

    @Override
    public Holder onCreateViewHolder(ViewGroup parent, int type) {
      return new Holder(activity.getLayoutInflater().inflate(R.layout.item_batch_entry, parent, false));
    }

    @Override
    @SuppressWarnings("ClickableViewAccessibility")
    public void onBindViewHolder(Holder h, int position) {
      BatchPlan.Entry e = shown.get(position);
      Source s = (Source) e.ref;
      h.number.setText("#" + e.number);
      h.title.setText(e.label);
      List<String> info = new ArrayList<>();
      if (s.candidate != null) info.add(MediaSheetController.type(s.candidate));
      else info.add("페이지 주소 · 영상은 페이지를 연 뒤 확인");
      if (!s.info.isEmpty()) info.add(s.info);
      h.info.setText(TextUtils.join(" · ", info));
      h.check.setOnCheckedChangeListener(null);
      h.check.setChecked(e.selected);
      h.check.setContentDescription(e.label + " 선택");
      h.check.setOnCheckedChangeListener((b, checked) -> {
        e.selected = checked;
        refresh();
      });
      h.itemView.setOnClickListener(v -> h.check.toggle());
      h.handle.setOnTouchListener((v, event) -> {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN && drag != null) drag.startDrag(h);
        return false;
      });
    }
  }

  static final class Holder extends RecyclerView.ViewHolder {
    final CheckBox check;
    final TextView number, title, info;
    final View handle;

    Holder(View v) {
      super(v);
      check = v.findViewById(R.id.entry_check);
      number = v.findViewById(R.id.entry_number);
      title = v.findViewById(R.id.entry_title);
      info = v.findViewById(R.id.entry_info);
      handle = v.findViewById(R.id.entry_handle);
    }
  }

  /** Address input for a batch over several pages (one address per line). */
  public static BottomSheetDialog askPages(Activity activity, java.util.function.Consumer<String> notice) {
    return askPages(
        activity,
        "다음",
        urls -> {
          List<Source> sources = new ArrayList<>();
          for (String url : urls) sources.add(new Source(BatchPlan.pageLabel(url), null, url, android.net.Uri.parse(url).getHost()));
          show(activity, "여러 페이지 " + urls.size() + "개", sources, notice);
        });
  }

  /** The same address input, handing the valid addresses to {@code done} (e.g. a page collection). */
  public static BottomSheetDialog askPages(
      Activity activity, String action, java.util.function.Consumer<List<String>> done) {
    LinearLayout root = new LinearLayout(activity);
    root.setOrientation(LinearLayout.VERTICAL);
    int pad = UiSheets.dp(activity, 24);
    root.setPadding(pad, pad, pad, pad);
    // Title, help and the address field scroll and give up height first when the keyboard leaves
    // too little room (small or landscape screens); the "다음" button below stays on screen.
    androidx.core.widget.NestedScrollView scroll = new androidx.core.widget.NestedScrollView(activity);
    scroll.setFillViewport(false);
    LinearLayout body = new LinearLayout(activity);
    body.setOrientation(LinearLayout.VERTICAL);
    scroll.addView(body, new ViewGroup.LayoutParams(-1, -2));
    root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));
    TextView heading = new TextView(activity);
    heading.setText("여러 페이지 일괄 다운로드");
    heading.setTextAppearance(R.style.UiTitle);
    body.addView(heading);
    TextView help = new TextView(activity);
    help.setText("영상이 있는 페이지 주소를 한 줄에 하나씩 입력하세요. 입력한 순서가 기본 번호가 됩니다. 각 페이지를 열어 영상을 찾은 뒤 다운로드하며, 서버가 거부한 페이지는 실패로 분류합니다.");
    help.setTextAppearance(R.style.UiBody);
    help.setPadding(0, UiSheets.dp(activity, 8), 0, UiSheets.dp(activity, 8));
    body.addView(help);
    EditText input = new EditText(activity);
    input.setId(R.id.batch_pages_input);
    // A fixed height that scrolls inside: each typed line keeps the sheet and the "다음" button where
    // they are, above the keyboard, instead of growing the sheet one line at a time.
    input.setLines(5);
    input.setVerticalScrollBarEnabled(true);
    input.setScrollBarStyle(View.SCROLLBARS_INSIDE_INSET);
    input.setGravity(Gravity.TOP);
    input.setHint("https://example.com/video/1\nhttps://example.com/video/2");
    input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE | android.text.InputType.TYPE_TEXT_VARIATION_URI);
    input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
    body.addView(input, new LinearLayout.LayoutParams(-1, -2));
    var next = new com.google.android.material.button.MaterialButton(activity);
    next.setId(R.id.batch_pages_next);
    next.setText(action);
    root.addView(next, new LinearLayout.LayoutParams(-1, UiSheets.dp(activity, 56)));
    BottomSheetDialog d = UiSheets.show(activity, root, false);
    next.setOnClickListener(
        v -> {
          List<String> urls = BatchPlan.pageUrls(input.getText().toString());
          if (urls.isEmpty()) {
            Toast.makeText(activity, "http:// 또는 https:// 로 시작하는 페이지 주소를 입력해 주세요.", Toast.LENGTH_SHORT).show();
            return;
          }
          d.dismiss();
          done.accept(urls);
        });
    return d;
  }
}
