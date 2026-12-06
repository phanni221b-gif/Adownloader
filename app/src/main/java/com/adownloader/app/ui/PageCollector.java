package com.adownloader.app.ui;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import com.adownloader.app.R;
import com.adownloader.app.batch.PageCollection;
import com.google.android.material.button.MaterialButton;
import java.util.*;

/**
 * A panel beside the browser for building a multi-page batch while browsing: while it is open, each
 * entry of a page's media list has "모음에 추가" next to its download button, so the user picks the
 * exact video; addresses can also be pasted; "일괄 다운로드 시작" opens the usual batch setup.
 * On wide screens (folds, tablets, landscape) it docks on the right and the page narrows; on narrow
 * screens it docks at the bottom and the page gets shorter. The page stays usable either way.
 */
public final class PageCollector {
  /** What the panel needs from the browser. */
  public interface Host {
    String url();

    String title();

    /** Opens the open tab's media list (where "모음에 추가" is). */
    void openMediaList();

    /** The open page's main video as its media list would download it, or null. */
    com.adownloader.app.MediaCandidate mainVideo();

    /** Every video detected on the open page now. */
    List<com.adownloader.app.MediaCandidate> detected();

    void notice(String text);
  }

  private static boolean open;
  private static boolean kept;
  private static java.lang.ref.WeakReference<PageCollector> current = new java.lang.ref.WeakReference<>(null);
  private static final java.util.concurrent.atomic.AtomicBoolean reconciling = new java.util.concurrent.atomic.AtomicBoolean();

  /**
   * Once per process: the collection is read from (and kept in) app storage, and follows the batches
   * started from it: a completed batch (merge included) takes its entries out, a canceled or deleted
   * one gives them back to the list.
   */
  public static void keep(android.content.Context context) {
    android.content.Context app = context.getApplicationContext();
    PageCollection.shared().attach(new com.adownloader.app.batch.PageCollectionFile(app));
    if (kept) return;
    kept = true;
    com.adownloader.app.tasks.TaskStore.observe(() -> reconcile(app));
    reconcile(app);
  }

  private static void reconcile(android.content.Context app) {
    if (!reconciling.compareAndSet(false, true)) return;
    com.adownloader.app.tasks.TaskManager tasks = com.adownloader.app.tasks.TaskManager.get(app);
    tasks.execute(
        () -> {
          reconciling.set(false);
          boolean changed =
              PageCollection.shared()
                  .reconcile(
                      id -> {
                        com.adownloader.app.tasks.TaskStore.Task t = tasks.store.task(id);
                        if (t == null || com.adownloader.app.tasks.TaskManager.CANCELED.equals(t.state))
                          return PageCollection.BatchOutcome.GONE;
                        return com.adownloader.app.tasks.TaskManager.COMPLETED.equals(t.state)
                            ? PageCollection.BatchOutcome.COMPLETED
                            : PageCollection.BatchOutcome.RUNNING;
                      });
          PageCollector shown = current.get();
          if (changed && shown != null && !shown.activity.isDestroyed()) shown.activity.runOnUiThread(shown::render);
        });
  }

  private final Activity activity;
  private final Host host;
  private final PageCollection pages = PageCollection.shared();
  private View panel;
  private LinearLayout list;
  private TextView count;
  private MaterialButton start;

  public PageCollector(Activity activity, Host host) {
    this.activity = activity;
    this.host = host;
    current = new java.lang.ref.WeakReference<>(this);
    keep(activity);
    // A rebuilt screen (rotation, folding) shows the panel again if it was open.
    if (open) activity.findViewById(R.id.gecko_host).post(this::show);
  }

  public static boolean isOpen() {
    return open;
  }

  public void open() {
    open = true;
    // Videos already on the page when collecting starts are not "new": no popup for them.
    for (com.adownloader.app.MediaCandidate c : host.detected()) offered.add(c.getIdentityKey());
    show();
  }

  // ---- New videos while collecting: a popup offers to add the page's main video. ----

  private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
  // Kept across screen rebuilds (folding, rotation) so a video is not offered twice.
  private static final Set<String> offered = java.util.Collections.synchronizedSet(new HashSet<>());
  private androidx.appcompat.app.AlertDialog prompt;
  private final Runnable offer = this::offerNewVideo;

  /**
   * The open page reported a video. Detection arrives in bursts (several qualities, rescans), so the
   * popup waits until it settles, then asks once about the page's main video.
   */
  public void videoDetected() {
    if (!open) return;
    handler.removeCallbacks(offer);
    handler.postDelayed(offer, 1500);
  }

  private void offerNewVideo() {
    if (!open || activity.isDestroyed() || activity.isFinishing()) return;
    if (prompt != null && prompt.isShowing()) return; // asked again when this one closes
    com.adownloader.app.MediaCandidate video = host.mainVideo();
    if (video == null || video.getType() == com.adownloader.app.MediaCandidate.MediaType.PROTECTED) return;
    String key = video.getIdentityKey();
    if (offered.contains(key) || pages.contains(video)) return;
    offered.add(key);
    String title = MediaSheetController.name(video, 0);
    String where = android.net.Uri.parse(video.getUrl()).getHost();
    prompt =
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
            .setTitle("새 영상이 감지되었습니다")
            .setMessage(title + "\n" + MediaSheetController.type(video) + (where == null ? "" : " · " + where) + "\n\n여러 페이지 모음에 추가할까요?")
            .setPositiveButton("추가", (d, w) -> addVideo(video, title))
            .setNegativeButton("취소", null)
            .create();
    prompt.setOnDismissListener(d -> videoDetected());
    prompt.show();
  }

  public void close() {
    open = false;
    handler.removeCallbacks(offer);
    if (prompt != null && prompt.isShowing()) prompt.dismiss();
    hide();
  }

  private ViewGroup area() {
    return (ViewGroup) activity.findViewById(R.id.gecko_host).getParent();
  }

  private int dp(int value) {
    return UiSheets.dp(activity, value);
  }

  private void show() {
    if (!open || activity.isDestroyed()) return;
    ViewGroup area = area();
    if (panel != null && panel.getParent() == area) {
      render();
      return;
    }
    hide();
    boolean side = activity.getResources().getConfiguration().screenWidthDp >= 600;
    panel = build(side);
    int width = area.getWidth() > 0 ? area.getWidth() : activity.getResources().getDisplayMetrics().widthPixels;
    int height = area.getHeight() > 0 ? area.getHeight() : activity.getResources().getDisplayMetrics().heightPixels / 2;
    FrameLayout.LayoutParams lp;
    View gecko = activity.findViewById(R.id.gecko_host);
    View media = activity.findViewById(R.id.media_action);
    ViewGroup.MarginLayoutParams g = (ViewGroup.MarginLayoutParams) gecko.getLayoutParams();
    ViewGroup.MarginLayoutParams m = (ViewGroup.MarginLayoutParams) media.getLayoutParams();
    if (side) {
      int w = Math.min(dp(360), Math.max(dp(280), (int) (width * 0.36f)));
      lp = new FrameLayout.LayoutParams(w, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END);
      g.setMarginEnd(w);
      m.setMarginEnd(dp(16) + w);
    } else {
      int h = Math.min((int) (height * 0.6f), Math.max(dp(240), (int) (height * 0.45f)));
      lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h, Gravity.BOTTOM);
      g.bottomMargin = h;
      m.bottomMargin = dp(16) + h;
    }
    gecko.setLayoutParams(g);
    media.setLayoutParams(m);
    area.addView(panel, lp);
    render();
  }

  private void hide() {
    View gecko = activity.findViewById(R.id.gecko_host);
    View media = activity.findViewById(R.id.media_action);
    if (panel != null && panel.getParent() instanceof ViewGroup) ((ViewGroup) panel.getParent()).removeView(panel);
    panel = null;
    if (gecko == null || media == null) return;
    ViewGroup.MarginLayoutParams g = (ViewGroup.MarginLayoutParams) gecko.getLayoutParams();
    ViewGroup.MarginLayoutParams m = (ViewGroup.MarginLayoutParams) media.getLayoutParams();
    g.setMarginEnd(0);
    g.bottomMargin = 0;
    m.setMarginEnd(dp(16));
    m.bottomMargin = dp(16);
    gecko.setLayoutParams(g);
    media.setLayoutParams(m);
  }

  private View build(boolean side) {
    LinearLayout root = new LinearLayout(activity);
    root.setId(R.id.batch_collect_panel);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(activity.getColor(R.color.surface));
    root.setElevation(dp(8));
    root.setClickable(true); // touches on the panel never reach the page underneath
    root.setPadding(dp(16), dp(12), dp(16), dp(12));

    LinearLayout header = new LinearLayout(activity);
    header.setGravity(Gravity.CENTER_VERTICAL);
    TextView title = new TextView(activity);
    title.setText("여러 페이지 모음");
    title.setTextAppearance(R.style.UiSection);
    header.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
    count = new TextView(activity);
    count.setId(R.id.batch_collect_count);
    count.setTextAppearance(R.style.UiBody);
    header.addView(count);
    ImageButton close = new ImageButton(activity);
    close.setId(R.id.batch_collect_close);
    close.setImageResource(R.drawable.ic_close);
    close.setBackground(null);
    close.setContentDescription("여러 페이지 모음 닫기");
    close.setOnClickListener(v -> close());
    header.addView(close, new LinearLayout.LayoutParams(dp(48), dp(48)));
    root.addView(header);

    LinearLayout actions = new LinearLayout(activity);
    MaterialButton add = button("미디어 목록 열기", R.id.batch_collect_add, true);
    add.setOnClickListener(v -> host.openMediaList());
    MaterialButton paste = button("주소 입력", R.id.batch_collect_paste, false);
    paste.setOnClickListener(
        v ->
            BatchSheet.askPages(
                activity,
                "모음에 추가",
                urls -> {
                  int added = 0;
                  for (String url : urls) if (pages.add(url, "") == PageCollection.Added.ADDED) added++;
                  host.notice(added + "개 페이지를 추가했습니다" + (urls.size() > added ? " (중복 " + (urls.size() - added) + "개 제외)" : "") + ".");
                  render();
                }));
    LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, dp(48), 1f);
    half.setMarginEnd(dp(8));
    actions.addView(add, half);
    actions.addView(paste, new LinearLayout.LayoutParams(0, dp(48), 1f));
    root.addView(actions);

    ScrollView scroll = new ScrollView(activity);
    list = new LinearLayout(activity);
    list.setId(R.id.batch_collect_list);
    list.setOrientation(LinearLayout.VERTICAL);
    scroll.addView(list, new ViewGroup.LayoutParams(-1, -2));
    LinearLayout.LayoutParams listParams = new LinearLayout.LayoutParams(-1, 0, 1f);
    listParams.topMargin = dp(8);
    root.addView(scroll, listParams);

    LinearLayout bottom = new LinearLayout(activity);
    bottom.setGravity(Gravity.CENTER_VERTICAL);
    MaterialButton clear = button("모두 지우기", R.id.batch_collect_clear, false);
    clear.setOnClickListener(
        v -> {
          pages.clear();
          render();
        });
    start = button("일괄 다운로드 시작", R.id.batch_collect_start, true);
    start.setOnClickListener(v -> startBatch());
    LinearLayout.LayoutParams clearParams = new LinearLayout.LayoutParams(-2, dp(48));
    clearParams.setMarginEnd(dp(8));
    bottom.addView(clear, clearParams);
    bottom.addView(start, new LinearLayout.LayoutParams(0, dp(48), 1f));
    root.addView(bottom);
    if (!side) root.setPadding(dp(16), dp(4), dp(16), dp(8));
    return root;
  }

  private MaterialButton button(String text, int id, boolean filled) {
    MaterialButton b =
        filled
            ? new MaterialButton(activity)
            : new MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
    b.setId(id);
    b.setText(text);
    b.setMaxLines(1);
    b.setEllipsize(TextUtils.TruncateAt.END);
    b.setInsetTop(0);
    b.setInsetBottom(0);
    b.setPadding(dp(8), 0, dp(8), 0);
    return b;
  }

  /** A video picked with "모음에 추가" in the media list of the open page. */
  public void addVideo(com.adownloader.app.MediaCandidate video, String title) {
    switch (pages.add(host.url(), title, video)) {
      case ADDED:
        host.notice(pages.size() + "번으로 모음에 추가했습니다.");
        break;
      case SAME_VIDEO:
        host.notice("이미 " + (pages.sameAs() + 1) + "번으로 추가된 영상입니다.");
        break;
      default:
        host.notice("http:// 또는 https:// 페이지의 영상만 추가할 수 있습니다.");
    }
    if (open) show();
  }

  private void render() {
    if (panel == null) return;
    List<PageCollection.Page> all = pages.pages();
    int waiting = pages.waiting().size();
    count.setText(all.size() + "개");
    start.setEnabled(waiting > 0);
    start.setText(waiting == 0 ? "일괄 다운로드 시작" : "일괄 다운로드 시작 (" + waiting + ")");
    list.removeAllViews();
    if (all.isEmpty()) {
      TextView empty = new TextView(activity);
      empty.setText("영상 페이지에서 미디어 목록을 열고, 받을 영상의 \"모음에 추가\"를 누르세요. 추가한 순서가 기본 번호가 됩니다.");
      empty.setTextAppearance(R.style.UiBody);
      empty.setPadding(0, dp(8), 0, dp(8));
      list.addView(empty);
      return;
    }
    for (int i = 0; i < all.size(); i++) {
      PageCollection.Page p = all.get(i);
      int index = i;
      LinearLayout row = new LinearLayout(activity);
      row.setGravity(Gravity.CENTER_VERTICAL);
      row.setPadding(0, dp(4), 0, dp(4));
      TextView text = new TextView(activity);
      String host = android.net.Uri.parse(p.url).getHost();
      text.setText(
          "#" + (i + 1) + "  " + p.label() + "\n"
              + (p.batch > 0 ? "일괄 작업 진행 중 · 완료되면 목록에서 빠집니다" : p.video != null ? "영상 선택됨" : "주소만 · 시작 후 페이지에서 찾기")
              + (host == null ? "" : " · " + host));
      if (p.batch > 0) text.setAlpha(0.6f);
      text.setTextAppearance(R.style.UiBody);
      text.setTextColor(activity.getColor(R.color.ink));
      text.setMaxLines(2);
      text.setEllipsize(TextUtils.TruncateAt.END);
      row.addView(text, new LinearLayout.LayoutParams(0, -2, 1f));
      ImageButton remove = new ImageButton(activity);
      remove.setImageResource(R.drawable.ic_close);
      remove.setImageTintList(ColorStateList.valueOf(activity.getColor(R.color.ink_muted)));
      remove.setBackground(null);
      remove.setContentDescription((i + 1) + "번 페이지 빼기");
      remove.setOnClickListener(
          v -> {
            pages.remove(index);
            render();
          });
      row.addView(remove, new LinearLayout.LayoutParams(dp(40), dp(40)));
      list.addView(row);
    }
  }

  private void startBatch() {
    List<PageCollection.Page> waiting = pages.waiting();
    if (waiting.isEmpty()) return;
    List<BatchSheet.Source> sources = new ArrayList<>();
    Map<BatchSheet.Source, String> ids = new IdentityHashMap<>();
    for (PageCollection.Page p : waiting) {
      BatchSheet.Source s = new BatchSheet.Source(p.label(), p.video, p.url, android.net.Uri.parse(p.url).getHost());
      sources.add(s);
      ids.put(s, p.id);
    }
    // The setup sheet takes over (order, selection, save mode). The entries stay in the list until
    // the batch they went into completes; if it is canceled they can be started again.
    close();
    BatchSheet.show(
        activity,
        "여러 페이지 " + sources.size() + "개",
        sources,
        host::notice,
        (task, used) -> {
          List<String> started = new ArrayList<>();
          for (BatchSheet.Source s : used) if (ids.containsKey(s)) started.add(ids.get(s));
          pages.started(started, task);
          render();
        });
  }}
