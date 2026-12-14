package com.adownloader.app.ui;

import android.app.Activity;
import android.content.*;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.util.*;
import android.view.*;
import android.widget.*;
import androidx.recyclerview.widget.*;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;
import com.adownloader.app.R;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

/**
 * Downloads and the merge workspace. Only exact app-owned MediaStore URIs are queried (for the
 * "받은 영상에서 고르기" list).
 */
public final class RecordsController {
  private final Activity activity;
  private final RecyclerView downloads, library;
  private final View downloadEmpty, libraryEmpty;
  private final SwipeRefreshLayout downloadRefresh, libraryRefresh;
  private final ExecutorService io = Executors.newSingleThreadExecutor(),
      images = Executors.newFixedThreadPool(2);
  private final Handler main = new Handler(Looper.getMainLooper());
  private final Map<String, JSONObject> metadata = new HashMap<>();
  private final LruCache<String, Bitmap> thumbnails =
      new LruCache<String, Bitmap>(8 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
          return value.getByteCount();
        }
      };
  private final DownloadAdapter downloadAdapter = new DownloadAdapter();
  private final LibraryAdapter libraryAdapter = new LibraryAdapter();
  private final TaskCards taskCards;
  private List<JSONObject> all = new ArrayList<>();
  private List<JSONObject> ownedVideos = new ArrayList<>();
  private List<com.adownloader.app.tasks.TaskStore.Task> allTasks = new ArrayList<>();
  // The merge workspace, in the user's order.
  private List<JSONObject> workspace = new ArrayList<>();
  // Checked workspace videos (by MergeWorkspace.key): the next merge group.
  private final LinkedHashSet<String> picked = new LinkedHashSet<>();
  private volatile boolean disposed;
  private boolean loading, pendingRefresh;
  private final ConcurrentMap<String, CancellationSignal> thumbnailRequests =
      new ConcurrentHashMap<>();
  private int filter = R.id.filter_all;

  public RecordsController(Activity activity) {
    this.activity = activity;
    taskCards = new TaskCards(activity);
    downloads = activity.findViewById(R.id.download_list);
    library = activity.findViewById(R.id.library_list);
    downloadEmpty = activity.findViewById(R.id.download_empty);
    libraryEmpty = activity.findViewById(R.id.library_empty);
    ((TextView) libraryEmpty.findViewById(R.id.empty_title)).setText("합칠 영상을 추가하세요.");
    ((TextView) libraryEmpty.findViewById(R.id.empty_message)).setText("영상 추가에서 받은 영상이나 기기의 영상을 고르고, 끌어서 순서를 정한 뒤 병합하기를 누르세요.");
    ((ImageView) libraryEmpty.findViewById(R.id.empty_icon)).setImageResource(R.drawable.ic_media);
    downloadRefresh = activity.findViewById(R.id.download_refresh);
    libraryRefresh = activity.findViewById(R.id.library_refresh);
    activity
        .findViewById(R.id.download_menu)
        .setOnClickListener(
            view -> {
              androidx.appcompat.widget.PopupMenu menu =
                  new androidx.appcompat.widget.PopupMenu(activity, view);
              menu.getMenu().add(0, 4, 0, "여러 페이지 일괄 다운로드");
              menu.getMenu().add(0, 1, 1, "완료 기록 지우기");
              menu.getMenu().add(0, 2, 2, "실패·취소 기록 정리");
              menu.getMenu().add(0, 3, 3, "최근 실패 보고서 다운로드");
              menu.getMenu().add(0, 5, 4, "재생 저장 파일 이름 정리");
              menu.setOnMenuItemClickListener(
                  item -> {
                    if (item.getItemId() == 3) {
                      FailureJournalUi.download(activity, 0);
                      return true;
                    }
                    if (item.getItemId() == 4) {
                      BatchSheet.askPages(activity, this::toast);
                      return true;
                    }
                    if (item.getItemId() == 5) {
                      retitleCaptures();
                      return true;
                    }
                    boolean failures = item.getItemId() != 1;
                    long count =
                        all.stream()
                            .filter(
                                row ->
                                    row.optString("jobState").equals("FAILED")
                                        || row.optString("jobState").equals("CANCELED")
                                        || row.optString("jobState").equals("NEEDS_REFRESH"))
                            .count();
                    com.adownloader.app.tasks.TaskManager tasks = com.adownloader.app.tasks.TaskManager.get(activity);
                    // One-page play-while-saving entries are rows above (already counted there).
                    int taskCount =
                        (int)
                            tasks.clearable(failures).stream()
                                .filter(
                                    t ->
                                        all.stream()
                                            .noneMatch(row -> row.optLong("captureTask") == t.id))
                                .count();
                    if (failures && count == 0 && taskCount == 0) {
                      Toast.makeText(activity, "정리할 실패·취소 기록이 없습니다.", Toast.LENGTH_SHORT).show();
                      return true;
                    }
                    String tasksLine = taskCount > 0 ? "\n병합·일괄 작업 " + taskCount + "개도 함께 정리합니다." : "";
                    UiSheets.action(
                        activity,
                        R.drawable.ic_download,
                        failures ? "실패·취소 기록 정리" : "다운로드 기록 지우기",
                        failures
                            ? "실패·취소·차단된 다운로드 기록 "
                                + count
                                + "개를 정리할까요?"
                                + tasksLine
                                + "\n받다 만 임시 데이터도 지워집니다. 완료된 파일과 진행 중인 작업은 유지됩니다."
                            : "목록 기록만 지웁니다." + tasksLine + "\n저장한 영상과 병합 결과는 유지됩니다.",
                        "취소",
                        failures ? "기록 정리" : "기록 지우기",
                        () -> {
                          com.adownloader.app.jobs.DownloadJobs.get(activity)
                              .clearHistory(
                                  failures
                                      ? com.adownloader.app.jobs.DownloadJobStore.State.FAILED
                                      : com.adownloader.app.jobs.DownloadJobStore.State.COMPLETED);
                          tasks.clearFinished(failures, removed -> refresh(false));
                        },
                        null,
                        null);
                    return true;
                  });
              menu.show();
            });
    downloadRefresh.setOnRefreshListener(() -> refresh(true));
    libraryRefresh.setOnRefreshListener(() -> refresh(true));
    downloads.setLayoutManager(new GridLayoutManager(activity, 1));
    library.setLayoutManager(new GridLayoutManager(activity, 1));
    downloads.addItemDecoration(FoldLayoutController.gridDecoration(activity));
    library.addItemDecoration(FoldLayoutController.gridDecoration(activity));
    // Batch and merge tasks first, then single downloads (batch members are listed in their task).
    downloads.setAdapter(new ConcatAdapter(taskCards, downloadAdapter));
    library.setAdapter(libraryAdapter);
    bindLibraryActions();
    // A file-name run started earlier (before the tab was rebuilt) keeps showing its progress.
    main.postDelayed(this::watchRetitle, 500);
    downloads.setItemAnimator(null);
    library.setItemAnimator(null);
    ((ChipGroup) activity.findViewById(R.id.download_filters))
        .setOnCheckedStateChangeListener(
            (group, ids) -> {
              if (!ids.isEmpty()) {
                filter = ids.get(0);
                render();
              }
            });
    activity
        .findViewById(R.id.app_root)
        .addOnLayoutChangeListener(
            (v, l, t, r, b, ol, ot, or, ob) -> {
              if (r - l != or - ol) resize();
            });
    com.adownloader.app.jobs.DownloadJobStore.observe(jobChanged);
    com.adownloader.app.tasks.TaskStore.observe(jobChanged);
    resize();
    refresh(false);
  }

  private void toast(String text) {
    if (!disposed) Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
  }

  public void resize() {
    float density = activity.getResources().getDisplayMetrics().density;
    float width =
        downloads.getWidth() > 0
            ? downloads.getWidth() / density
            : activity.getResources().getConfiguration().screenWidthDp;
    boolean split = FoldLayoutController.spansVerticalHinge(activity, downloads);
    ((GridLayoutManager) downloads.getLayoutManager()).setSpanCount(split || width >= 840 ? 2 : 1);
    float libraryWidth = library.getWidth() > 0 ? library.getWidth() / density : width;
    boolean librarySplit = FoldLayoutController.spansVerticalHinge(activity, library);
    ((GridLayoutManager) library.getLayoutManager()).setSpanCount(librarySplit || libraryWidth >= 840 ? 2 : 1);
  }

  private boolean reloadPosted;

  private void scheduleReload() {
    if (disposed || reloadPosted) return;
    reloadPosted = true;
    main.postDelayed(reload, 250);
  }

  private final Runnable reload =
      () -> {
        reloadPosted = false;
        refresh(false);
      };
  private final Runnable jobChanged = () -> main.post(this::scheduleReload);

  public void refresh(boolean force) {
    if (disposed) return;
    if (loading) {
      pendingRefresh = true;
      return;
    }
    loading = true;
    if (force) metadata.clear();
    io.execute(
        () -> {
          List<JSONObject> rows = DownloadHistory.read(activity);
          var tasks = com.adownloader.app.tasks.TaskManager.get(activity);
          Set<Long> members = tasks.store.memberJobs();
          rows.removeIf(row -> members.contains(row.optLong("job")));
          List<com.adownloader.app.tasks.TaskStore.Task> taskRows = tasks.store.tasks();
          // One-page play-while-saving entries are listed exactly like downloads.
          rows.addAll(CaptureRows.take(tasks.store, taskRows));
          CaptureRows.sort(rows);
          for (JSONObject row : rows) {
            if (DownloadHistory.done(row)) enrich(row, force);
            else planFacts(row);
          }
          List<JSONObject> videos = loadOwnedVideos(rows);
          List<JSONObject> chosen = MergeWorkspace.read(activity);
          main.post(
              () -> {
                if (disposed) return;
                all = rows;
                allTasks = taskRows;
                ownedVideos = videos;
                workspace = chosen;
                Set<String> present = new HashSet<>();
                for (JSONObject r : chosen) present.add(MergeWorkspace.key(r.optString("uri")));
                picked.retainAll(present);
                loading = false;
                render();
                downloadRefresh.setRefreshing(false);
                libraryRefresh.setRefreshing(false);
                if (pendingRefresh) {
                  pendingRefresh = false;
                  refresh(false);
                }
              });
        });
  }

  private List<JSONObject> loadOwnedVideos(List<JSONObject> history) {
    // Keyed by MediaStore row: downloads record content://media/external_primary/... while the
    // query below lists content://media/external/..., which once showed every download twice.
    Map<String, JSONObject> videos = new LinkedHashMap<>();
    for (JSONObject row : history)
      if (DownloadHistory.done(row)
          && row.optBoolean("available")
          && !row.optString("mime").startsWith("audio/")) videos.putIfAbsent(MergeWorkspace.key(row.optString("uri")), row);
    String[] columns = {
      MediaStore.Video.Media._ID,
      MediaStore.Video.Media.DISPLAY_NAME,
      MediaStore.Video.Media.SIZE,
      MediaStore.Video.Media.MIME_TYPE,
      MediaStore.Video.Media.DATE_ADDED,
      MediaStore.Video.Media.DURATION,
      MediaStore.Video.Media.WIDTH,
      MediaStore.Video.Media.HEIGHT
    };
    // Every video this app created (downloads in Movies/Adownloader and merge results wherever the
    // user saved them); MediaStore only lists rows this app owns here.
    String selection = MediaStore.MediaColumns.OWNER_PACKAGE_NAME + "=? AND " + MediaStore.MediaColumns.IS_PENDING + "=0";
    try (Cursor cursor =
        activity
            .getContentResolver()
            .query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                columns,
                selection,
                new String[] {activity.getPackageName()},
                MediaStore.Video.Media.DATE_ADDED + " DESC")) {
      while (cursor != null && cursor.moveToNext()) {
        String uri =
            ContentUris.withAppendedId(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cursor.getLong(0))
                .toString();
        if (videos.containsKey(MergeWorkspace.key(uri))) continue;
        JSONObject row = new JSONObject();
        row.put("uri", uri);
        row.put("name", cursor.getString(1));
        row.put("bytes", cursor.getLong(2));
        row.put("mime", cursor.getString(3));
        row.put("time", cursor.getLong(4) * 1000);
        row.put("duration", cursor.getLong(5));
        row.put("width", cursor.getInt(6));
        row.put("height", cursor.getInt(7));
        row.put("available", true);
        videos.put(MergeWorkspace.key(uri), row);
      }
    } catch (Exception ignored) {
    } // Own-URI history remains available on providers with a restricted owner query.
    List<JSONObject> result = new ArrayList<>(videos.values());
    result.sort((a, b) -> Long.compare(b.optLong("time"), a.optLong("time")));
    return result;
  }

  /**
   * Names the saved play-while-saving files after their posts: each listed page is opened hidden
   * only to read its title (nothing is downloaded again), then the file is renamed.
   */
  private void retitleCaptures() {
    var tasks = com.adownloader.app.tasks.TaskManager.get(activity);
    tasks.execute(
        () -> {
          List<com.adownloader.app.tasks.TaskManager.Retitle> targets = tasks.retitleTargets();
          main.post(
              () -> {
                if (disposed) return;
                if (targets.isEmpty()) {
                  toast("이름을 정리할 재생 저장 파일 기록이 없습니다.");
                  return;
                }
                UiSheets.action(
                    activity,
                    R.drawable.ic_download,
                    "재생 저장 파일 이름 정리",
                    "기록에 남은 재생 저장 파일 "
                        + targets.size()
                        + "개의 이름을 게시물 제목으로 바꿉니다.\n각 페이지를 보이지 않게 하나씩 열어 제목만 읽고, 영상은 다시 받지 않습니다. "
                        + "같은 게시물에서 받은 파일은 이름 뒤에 (2), (3)이 붙습니다.\n"
                        + "영상 길이가 페이지보다 짧거나 중간이 빈 파일은 대기열에서 다시 받고, 원래 파일은 새 파일이 빈틈없이 저장된 뒤에 지웁니다.",
                    "취소",
                    "이름 정리 시작",
                    () -> {
                      com.adownloader.app.batch.PageResolver resolver =
                          com.adownloader.app.batch.PageResolver.current();
                      if (resolver == null || !resolver.retitle(targets, this::retitleFinished))
                        toast("지금은 시작할 수 없습니다. 진행 중인 이름 정리가 끝난 뒤 다시 시도해 주세요.");
                      else {
                        toast("이름 정리를 시작했습니다. 진행 상황은 다운로드 탭 위쪽에 표시됩니다.");
                        watchRetitle();
                      }
                    },
                    null,
                    null);
              });
        });
  }

  private String shownRetitle;

  /** Shows the file-name run's progress in the downloads summary line until it ends. */
  private void watchRetitle() {
    if (disposed) return;
    com.adownloader.app.batch.PageResolver resolver = com.adownloader.app.batch.PageResolver.current();
    String status = resolver == null ? null : resolver.retitleStatus();
    TextView summary = activity.findViewById(R.id.download_summary);
    if (status != null) {
      if (!status.equals(shownRetitle)) summary.setText(status);
      shownRetitle = status;
      main.postDelayed(this::watchRetitle, 1_000);
    } else if (shownRetitle != null) {
      shownRetitle = null;
      refresh(false);
    }
  }

  /** The run's summary stays on screen until it is read. */
  private void retitleFinished(String text) {
    if (disposed) {
      return;
    }
    shownRetitle = null;
    refresh(false);
    UiSheets.action(activity, R.drawable.ic_download, "이름 정리 끝", text.replaceFirst("^이름 정리 끝: ", ""), "닫기", null, null, null, null);
  }

  /** Per job: picture height and length (ms) from its download plan, once known. */
  private final Map<Long, long[]> planFacts = new ConcurrentHashMap<>();

  /** Quality and length of a download still running, from the plan it chose (HLS / DASH). */
  private void planFacts(JSONObject row) {
    long job = row.optLong("job");
    if (job <= 0 || row.optBoolean("capture")) return;
    long[] facts = planFacts.get(job);
    if (facts == null) {
      try {
        List<com.adownloader.app.download.ManifestParser.Track> plan =
            new com.adownloader.app.jobs.JobJournal(com.adownloader.app.jobs.DownloadJobs.get(activity).store, job)
                .loadPlan();
        if (plan == null) return; // not chosen yet: asked again on the next refresh
        long height = 0;
        double seconds = 0;
        for (var track : plan) {
          if (!track.audio) height = Math.max(height, track.height);
          seconds = Math.max(seconds, track.duration);
        }
        facts = new long[] {height, Math.round(seconds * 1000)};
        planFacts.put(job, facts);
      } catch (Exception unreadable) {
        return;
      }
    }
    try {
      if (facts[0] > 0) row.put("height", facts[0]);
      if (facts[1] > 0) row.put("duration", facts[1]);
    } catch (Exception ignored) {
    }
  }

  private void enrich(JSONObject row, boolean force) {
    String uri = row.optString("uri");
    if (uri.isEmpty()) return;
    try {
      JSONObject facts = metadata.get(uri);
      if (facts == null) {
        facts = new JSONObject();
        facts.put("available", false);
        try (Cursor cursor =
            activity
                .getContentResolver()
                .query(
                    Uri.parse(uri),
                    new String[] {
                      MediaStore.MediaColumns.DISPLAY_NAME,
                      MediaStore.MediaColumns.SIZE,
                      MediaStore.MediaColumns.MIME_TYPE
                    },
                    null,
                    null,
                    null)) {
          if (cursor != null && cursor.moveToFirst()) {
            facts.put("available", true);
            facts.put("name", cursor.getString(0));
            facts.put("bytes", cursor.getLong(1));
            facts.put("mime", cursor.getString(2));
          }
        }
        if (facts.optBoolean("available") && row.optLong("duration") == 0)
          try (MediaMetadataRetriever retriever = new MediaMetadataRetriever()) {
            retriever.setDataSource(activity, Uri.parse(uri));
            String
                duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION),
                width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH),
                height =
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            if (duration != null) facts.put("duration", Long.parseLong(duration));
            if (width != null) facts.put("width", Long.parseLong(width));
            if (height != null) facts.put("height", Long.parseLong(height));
          } catch (Exception ignored) {
          }
        metadata.put(uri, facts);
      }
      Iterator<String> keys = facts.keys();
      while (keys.hasNext()) {
        String key = keys.next();
        row.put(key, facts.get(key));
      }
    } catch (Exception ignored) {
      try {
        row.put("available", false);
      } catch (Exception impossible) {
      }
    }
  }

  private void render() {
    if (disposed) return;
    List<JSONObject> visible = new ArrayList<>(), videos = workspace;
    int active = 0, complete = 0, failed = 0;
    for (JSONObject row : all) {
      boolean running = DownloadHistory.active(row), done = DownloadHistory.done(row);
      boolean failure =
          row.optString("jobState").equals("FAILED")
              || row.optString("jobState").equals("NEEDS_REFRESH");
      if (running) active++;
      else if (done) complete++;
      else if (failure) failed++;
      if (filter == R.id.filter_all
          || (filter == R.id.filter_active && running)
          || (filter == R.id.filter_done && done)
          || (filter == R.id.filter_failed && failure)) visible.add(row);
    }
    List<com.adownloader.app.tasks.TaskStore.Task> tasks = new ArrayList<>();
    for (var task : allTasks) {
      boolean running = TaskText.activeTask(task.state), failure = TaskText.failedTask(task.state);
      boolean done = com.adownloader.app.tasks.TaskManager.COMPLETED.equals(task.state);
      if (running) active++;
      else if (done) complete++;
      else if (failure) failed++;
      if (filter == R.id.filter_all
          || (filter == R.id.filter_active && (running || com.adownloader.app.tasks.TaskManager.PAUSED.equals(task.state)))
          || (filter == R.id.filter_done && done)
          || (filter == R.id.filter_failed && failure)) tasks.add(task);
    }
    taskCards.rows = tasks;
    taskCards.notifyDataSetChanged();
    // Visible from every tab: how many downloads are still running or waiting.
    View navigation = activity.findViewById(R.id.main_navigation);
    if (navigation instanceof com.google.android.material.bottomnavigation.BottomNavigationView) {
      var badge =
          ((com.google.android.material.bottomnavigation.BottomNavigationView) navigation)
              .getOrCreateBadge(R.id.nav_downloads);
      badge.setNumber(active);
      badge.setVisible(active > 0);
      badge.setContentDescriptionQuantityStringsResource(R.plurals.active_downloads);
    }
    downloadAdapter.rows = visible;
    libraryAdapter.rows = videos;
    downloadAdapter.notifyDataSetChanged();
    libraryAdapter.notifyDataSetChanged();
    downloadEmpty.setVisibility(visible.isEmpty() && tasks.isEmpty() ? View.VISIBLE : View.GONE);
    libraryEmpty.setVisibility(videos.isEmpty() ? View.VISIBLE : View.GONE);
    ((TextView) activity.findViewById(R.id.download_summary))
        .setText(
            all.isEmpty() && allTasks.isEmpty()
                ? "원본 그대로, 내 기기에"
                : shownRetitle != null
                    ? shownRetitle
                    : "진행 중 " + active + " · 완료 " + complete + " · 실패 " + failed);
    renderWorkspace();
    ((TextView) downloadEmpty.findViewById(R.id.empty_title))
        .setText(filter == R.id.filter_all ? "아직 다운로드한 영상이 없습니다." : "해당하는 다운로드가 없습니다.");
  }

  private void thumbnail(ImageView view, JSONObject row) {
    if (disposed) return;
    String uri = row.optString("uri");
    view.setTag(uri);
    view.setImageResource(R.drawable.ic_media);
    view.setImageTintList(
        android.content.res.ColorStateList.valueOf(activity.getColor(R.color.ink_muted)));
    int padding = UiSheets.dp(activity, 12);
    view.setPadding(padding, padding, padding, padding);
    view.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
    if (uri.isEmpty()) return;
    Bitmap cached = thumbnails.get(uri);
    if (cached != null) {
      view.setImageTintList(null);
      view.setPadding(0, 0, 0, 0);
      view.setScaleType(ImageView.ScaleType.CENTER_CROP);
      view.setImageBitmap(cached);
      return;
    }
    CancellationSignal signal = new CancellationSignal();
    if (thumbnailRequests.putIfAbsent(uri, signal) != null) return;
    java.lang.ref.WeakReference<ImageView> target = new java.lang.ref.WeakReference<>(view);
    Context application = activity.getApplicationContext();
    images.execute(
        () -> {
          try {
            if (disposed) return;
            Bitmap bitmap =
                application
                    .getContentResolver()
                    .loadThumbnail(Uri.parse(uri), new Size(480, 270), signal);
            if (disposed) return;
            thumbnails.put(uri, bitmap);
            main.post(
                () -> {
                  ImageView image = target.get();
                  if (!disposed && image != null && uri.equals(image.getTag())) {
                    image.setImageTintList(null);
                    image.setPadding(0, 0, 0, 0);
                    image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    image.setImageBitmap(bitmap);
                  }
                });
          } catch (Exception ignored) {
          } finally {
            thumbnailRequests.remove(uri, signal);
          }
        });
  }

  private String date(JSONObject row) {
    return android.text.format.DateFormat.format("MM.dd HH:mm", row.optLong("time")).toString();
  }

  private String facts(JSONObject row) {
    List<String> values = new ArrayList<>();
    if (row.optLong("height") > 0) values.add(row.optLong("height") + "p");
    if (row.optLong("duration") > 0) values.add(DownloadHistory.duration(row.optLong("duration")));
    if (row.optLong("bytes") > 0) values.add(DownloadHistory.size(activity, row.optLong("bytes")));
    values.add(date(row));
    return android.text.TextUtils.join(" · ", values);
  }

  private final class DownloadAdapter extends RecyclerView.Adapter<DownloadHolder> {
    List<JSONObject> rows = new ArrayList<>();

    @Override
    public DownloadHolder onCreateViewHolder(ViewGroup parent, int type) {
      return new DownloadHolder(
          activity.getLayoutInflater().inflate(R.layout.item_download, parent, false));
    }

    @Override
    public int getItemCount() {
      return rows.size();
    }

    @Override
    public void onBindViewHolder(DownloadHolder holder, int position) {
      JSONObject row = rows.get(position);
      boolean active = DownloadHistory.active(row), done = DownloadHistory.done(row);
      holder.title.setText(row.optString("name", "동영상 다운로드"));
      String host = row.optString("host"), type = row.optString("type");
      if (type.equals("VIDEO"))
        type =
            row.optString("mime").contains("mp4")
                ? "MP4"
                : row.optString("mime").contains("webm") ? "WEBM" : "동영상";
      else if (type.equals("AUDIO")) type = "오디오";
      else if (type.equals("RELAY_HLS")) type = "세션 HLS";
      boolean capture = row.optBoolean("capture");
      String state =
          (capture ? "재생 저장 · " : "일반 · ")
              + row.optString("state")
              + (row.has("queue") ? " · " + row.optInt("queue") + "번째" : "");
      holder.subtitle.setText(
          state + (type.isEmpty() ? "" : " · " + type) + (host.isEmpty() ? "" : " · " + host));
      holder.subtitle.setTextColor(
          activity.getColor(
              row.optString("jobState").equals("FAILED")
                      || row.optString("jobState").equals("NEEDS_REFRESH")
                  ? R.color.danger
                  : R.color.ink_muted));
      holder.progress.setVisibility(active ? View.VISIBLE : View.GONE);
      holder.progress.setIndeterminate(active && !row.has("percent"));
      if (row.has("percent")) holder.progress.setProgressCompat(row.optInt("percent"), true);
      String phase = row.optString("phase", "준비 중");
      holder.detail.setText(
          active
              ? phase + (row.has("percent") ? " · " + row.optInt("percent") + "%" : "")
              : done
                  ? facts(row)
                  : DownloadHistory.userError(
                      row.optString("state").startsWith("실패") ? row.optString("state") : "중단"));
      boolean openSource =
          row.optString("jobState").equals("FAILED") && row.optBoolean("canOpenPage");
      holder.open.setText(openSource ? "페이지 열기" : "열기");
      holder.open.setVisibility(
          openSource || (done && row.optBoolean("available")) ? View.VISIBLE : View.GONE);
      holder.open.setOnClickListener(
          v -> {
            if (openSource && capture)
              ((com.adownloader.app.MainActivity) activity).openCapturePage(row.optLong("captureItem"));
            else if (openSource)
              ((com.adownloader.app.MainActivity) activity).openJobPage(row.optLong("job"));
            else MediaOpener.open(activity, row.optString("uri"), row.optString("mime"));
          });
      bindActions(holder, row);
      if (done && !row.optBoolean("available"))
        holder.detail.setText("파일을 찾을 수 없습니다. 기기에서 삭제되었을 수 있습니다.");
      thumbnail(holder.image, row);
    }
  }

  private void bindActions(DownloadHolder holder, JSONObject row) {
    bindDelete(holder, row);
    if (row.optBoolean("capture")) {
      bindCaptureActions(holder, row);
      return;
    }
    String state = row.optString("jobState"), action = null, label = null;
    holder.diagnostic.setVisibility(
        state.equals("FAILED") || state.equals("NEEDS_REFRESH") ? View.VISIBLE : View.GONE);
    holder.diagnostic.setOnClickListener(v -> FailureJournalUi.download(activity, row.optLong("job")));
    long id = row.optLong("job");
    switch (state) {
      case "QUEUED":
        label = "먼저 받기";
        action = "PRIORITIZE";
        break;
      case "PREPARING":
      case "DOWNLOADING":
      case "FINALIZING":
        label = "일시정지";
        action = "PAUSE";
        break;
      case "PAUSED":
        label = "재개";
        action = "RESUME";
        break;
      case "FAILED":
        if (!row.optString("error").equals("LEGACY_INTERRUPTED")) {
          label = "재시도";
          action = "RETRY";
        }
        break;
      case "NEEDS_REFRESH":
        if (row.optBoolean("canOpenPage")) {
          label = com.adownloader.app.download.AccessPresentation.action(row.optString("error"));
          action = "OPEN";
        }
        break;
    }
    if (row.optBoolean("recovering")) action = null;
    holder.primary.setVisibility(action == null ? View.GONE : View.VISIBLE);
    String selected = action;
    if (action != null) {
      holder.primary.setText(label);
      holder.primary.setOnClickListener(
          v -> {
            if (selected.equals("OPEN"))
              ((com.adownloader.app.MainActivity) activity).openJobPage(id);
            else com.adownloader.app.jobs.DownloadJobs.get(activity).action(id, selected, null);
          });
    }
    holder.secondary.setVisibility(
        state.equals("COMPLETED") || state.equals("CANCELED") ? View.GONE : View.VISIBLE);
    holder.secondary.setOnClickListener(
        v ->
            UiSheets.action(
                activity,
                R.drawable.ic_block,
                "다운로드 취소",
                "받은 조각과 임시 파일을 정리합니다.",
                "계속 받기",
                "취소",
                () ->
                    com.adownloader.app.jobs.DownloadJobs.get(activity).action(id, "CANCEL", null),
                null,
                null));
    if (!state.equals("COMPLETED")) holder.detail.setText(detail(row, state, id));
  }

  /** "삭제" on a finished row: removes the saved video and the record together, after one confirm. */
  private void bindDelete(DownloadHolder holder, JSONObject row) {
    String state = row.optString("jobState");
    boolean capture = row.optBoolean("capture");
    long job = row.optLong("job"), task = row.optLong("captureTask");
    boolean finished =
        state.equals("COMPLETED")
            || state.equals("FAILED")
            || state.equals("CANCELED")
            || state.equals("NEEDS_REFRESH");
    boolean deletable = finished && !row.optBoolean("recovering") && (capture ? task > 0 : job > 0);
    holder.delete.setVisibility(deletable ? View.VISIBLE : View.GONE);
    if (!deletable) return;
    String uri = row.optString("uri");
    boolean file = state.equals("COMPLETED") && !uri.isEmpty();
    String name = row.optString("name");
    holder.delete.setOnClickListener(
        v ->
            UiSheets.action(
                activity,
                R.drawable.ic_block,
                "완전 삭제",
                (name.isEmpty() ? "" : name + "\n")
                    + (file
                        ? "영상 파일과 다운로드 기록을 함께 지웁니다. 삭제한 파일은 복구할 수 없습니다."
                        : "다운로드 기록과 받다 만 데이터를 지웁니다."),
                "취소",
                "삭제",
                () ->
                    io.execute(
                        () -> {
                          boolean fileGone = true;
                          if (file) {
                            try {
                              fileGone =
                                  activity.getContentResolver().delete(Uri.parse(uri), null, null) > 0
                                      || !row.optBoolean("available", true);
                            } catch (RuntimeException notAllowed) {
                              fileGone = false;
                            }
                          }
                          if (capture) com.adownloader.app.tasks.TaskManager.get(activity).delete(task);
                          else com.adownloader.app.jobs.DownloadJobs.get(activity).clearRecords(java.util.Set.of(job));
                          boolean ok = fileGone;
                          main.post(
                              () -> {
                                toast(ok ? "삭제했습니다." : "기록은 지웠지만 영상 파일은 지우지 못했습니다. 파일 관리 앱에서 지워 주세요.");
                                main.postDelayed(() -> refresh(false), 300);
                              });
                        }),
                null,
                null));
  }

  /** The same buttons as a download row, acting on the play-while-saving entry. */
  private void bindCaptureActions(DownloadHolder holder, JSONObject row) {
    String state = row.optString("jobState");
    long task = row.optLong("captureTask");
    var tasks = com.adownloader.app.tasks.TaskManager.get(activity);
    boolean failed = state.equals("FAILED"), canceled = state.equals("CANCELED");
    holder.diagnostic.setVisibility(failed ? View.VISIBLE : View.GONE);
    holder.diagnostic.setOnClickListener(v -> com.adownloader.app.tasks.TaskDiagnostics.download(activity, task));
    // A page refused as protected (DRM) is not retried, as with downloads.
    boolean retry = failed && !row.optString("error").equals("DRM");
    holder.primary.setVisibility(retry ? View.VISIBLE : View.GONE);
    if (retry) {
      holder.primary.setText("재시도");
      holder.primary.setOnClickListener(v -> tasks.retry(task, null));
    }
    holder.secondary.setVisibility(state.equals("COMPLETED") || canceled || failed ? View.GONE : View.VISIBLE);
    holder.secondary.setOnClickListener(
        v ->
            UiSheets.action(
                activity,
                R.drawable.ic_block,
                "다운로드 취소",
                "받던 데이터를 정리합니다.",
                "계속 받기",
                "취소",
                () -> tasks.cancel(task),
                null,
                null));
    if (!state.equals("COMPLETED")) holder.detail.setText(detail(row, state, row.optLong("job")));
  }

  private final TransferRate rates = new TransferRate();

  /**
   * Stage on the first line; for a running transfer the numbers a person checks on the second:
   * percent, size, speed and time remaining (each only when it is actually known).
   */
  private String detail(JSONObject row, String state, long id) {
    boolean running =
        state.equals("PREPARING") || state.equals("DOWNLOADING") || state.equals("FINALIZING");
    long bytes = row.optLong("bytes"), total = row.optLong("total", -1);
    String stage =
        row.optBoolean("capture") && state.equals("FAILED")
            ? TaskText.error(row.optString("error"))
            : state.equals("FAILED") || state.equals("NEEDS_REFRESH") || state.equals("PAUSED")
            ? com.adownloader.app.jobs.JobNotifications.message(
                row.optString("error"),
                com.adownloader.app.jobs.DownloadJobStore.State.valueOf(state))
            : row.optString("phase");
    List<String> numbers = new ArrayList<>();
    if (running && row.has("percent") && (total > 0 || row.optInt("segments") > 0 || row.optBoolean("capture")))
      numbers.add(row.optInt("percent") + "%");
    if (bytes > 0)
      numbers.add(
          DownloadHistory.size(activity, bytes)
              + (total > 0 ? " / " + DownloadHistory.size(activity, total) : ""));
    if (running && state.equals("DOWNLOADING")) {
      double rate = rates.update(id, bytes, android.os.SystemClock.elapsedRealtime());
      if (rate > 0) {
        numbers.add(DownloadHistory.size(activity, Math.round(rate)) + "/s");
        String eta =
            TransferRate.eta(
                TransferRate.remaining(bytes, total, row.optInt("segment"), row.optInt("segments")),
                rate);
        if (!eta.isEmpty()) numbers.add(eta);
      }
    } else rates.forget(id);
    // What is being saved: quality and length, when already known.
    List<String> media = new ArrayList<>();
    if (row.optLong("height") > 0) media.add(row.optLong("height") + "p");
    if (row.optLong("duration") > 0) media.add(DownloadHistory.duration(row.optLong("duration")));
    if (!media.isEmpty() && !state.equals("COMPLETED")) numbers.addAll(0, media);
    String figures = android.text.TextUtils.join(" · ", numbers);
    if (stage.isEmpty()) stage = row.optString("state");
    return figures.isEmpty() ? stage : stage + "\n" + figures;
  }

  private static final class DownloadHolder extends RecyclerView.ViewHolder {
    final TextView title, subtitle, detail;
    final View diagnostic;
    final com.google.android.material.button.MaterialButton open, primary, secondary, delete;
    final ImageView image;
    final LinearProgressIndicator progress;

    DownloadHolder(View view) {
      super(view);
      title = view.findViewById(R.id.item_title);
      subtitle = view.findViewById(R.id.item_subtitle);
      detail = view.findViewById(R.id.item_detail);
      open = view.findViewById(R.id.item_open);
      diagnostic = view.findViewById(R.id.item_diagnostic);
      primary = view.findViewById(R.id.item_primary);
      secondary = view.findViewById(R.id.item_secondary);
      delete = view.findViewById(R.id.item_delete);
      image = view.findViewById(R.id.item_thumbnail);
      progress = view.findViewById(R.id.item_progress);
    }
  }

  private final class LibraryAdapter extends RecyclerView.Adapter<LibraryHolder> {
    List<JSONObject> rows = new ArrayList<>();
    ItemTouchHelper drag;

    @Override
    public LibraryHolder onCreateViewHolder(ViewGroup parent, int type) {
      return new LibraryHolder(
          activity.getLayoutInflater().inflate(R.layout.item_library, parent, false));
    }

    @Override
    public int getItemCount() {
      return rows.size();
    }

    @Override
    @SuppressWarnings("ClickableViewAccessibility")
    public void onBindViewHolder(LibraryHolder holder, int position) {
      JSONObject row = rows.get(position);
      holder.number.setText(String.valueOf(position + 1));
      holder.title.setText(row.optString("name"));
      List<String> detail = new ArrayList<>();
      if (row.optLong("height") > 0) detail.add(row.optLong("height") + "p");
      if (row.optLong("bytes") > 0) detail.add(DownloadHistory.size(activity, row.optLong("bytes")));
      detail.add(row.optBoolean("imported") || "device".equals(row.optString("origin")) ? "기기 영상" : "받은 영상");
      holder.detail.setText(android.text.TextUtils.join(" · ", detail));
      holder.duration.setText(
          row.optLong("duration") > 0 ? DownloadHistory.duration(row.optLong("duration")) : "");
      holder.duration.setVisibility(row.optLong("duration") > 0 ? View.VISIBLE : View.GONE);
      thumbnail(holder.image, row);
      String uri = row.optString("uri"), key = MergeWorkspace.key(uri);
      boolean on = picked.contains(key);
      holder.check.setOnCheckedChangeListener(null);
      holder.check.setChecked(on);
      holder.check.setContentDescription((position + 1) + "번 " + (on ? "선택됨" : "선택 안 됨"));
      holder.check.setOnCheckedChangeListener(
          (button, checked) -> {
            if (checked) picked.add(key);
            else picked.remove(key);
            renderWorkspace();
          });
      holder.itemView.setContentDescription((position + 1) + "번 " + row.optString("name") + " 재생");
      holder.itemView.setOnClickListener(v -> MediaOpener.open(activity, uri, row.optString("mime")));
      holder.remove.setOnClickListener(
          v ->
              io.execute(
                  () -> {
                    MergeWorkspace.remove(activity, Collections.singletonList(uri));
                    main.post(() -> refresh(false));
                  }));
      holder.handle.setOnTouchListener(
          (v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN && drag != null) drag.startDrag(holder);
            return false;
          });
    }
  }

  // ---------------------------------------------------------------- Merge workspace

  private void bindLibraryActions() {
    activity.findViewById(R.id.library_import).setOnClickListener(this::addMenu);
    activity.findViewById(R.id.library_merge).setOnClickListener(v -> mergeWorkspace());
    activity
        .findViewById(R.id.library_select_all)
        .setOnClickListener(
            v -> {
              if (picked.size() == workspace.size()) picked.clear();
              else for (JSONObject r : workspace) picked.add(MergeWorkspace.key(r.optString("uri")));
              libraryAdapter.notifyDataSetChanged();
              renderWorkspace();
            });
    activity
        .findViewById(R.id.library_clear)
        .setOnClickListener(
            v ->
                UiSheets.action(
                    activity,
                    R.drawable.ic_media,
                    "작업 공간 비우기",
                    "목록에서만 빼고, 영상 파일은 그대로 둡니다.",
                    "취소",
                    "비우기",
                    () ->
                        io.execute(
                            () -> {
                              MergeWorkspace.clear(activity);
                              main.post(() -> refresh(false));
                            }),
                    null,
                    null));
    ItemTouchHelper drag =
        new ItemTouchHelper(
            new ItemTouchHelper.SimpleCallback(
                ItemTouchHelper.UP | ItemTouchHelper.DOWN | ItemTouchHelper.LEFT | ItemTouchHelper.RIGHT, 0) {
              @Override
              public boolean onMove(RecyclerView view, RecyclerView.ViewHolder from, RecyclerView.ViewHolder to) {
                int a = from.getBindingAdapterPosition(), b = to.getBindingAdapterPosition();
                if (a < 0 || b < 0) return false;
                List<JSONObject> rows = new ArrayList<>(libraryAdapter.rows);
                rows.add(b, rows.remove(a));
                libraryAdapter.rows = rows;
                workspace = rows;
                libraryAdapter.notifyItemMoved(a, b);
                return true;
              }

              @Override
              public void onSwiped(RecyclerView.ViewHolder holder, int direction) {}

              @Override
              public void clearView(RecyclerView view, RecyclerView.ViewHolder holder) {
                super.clearView(view, holder);
                List<String> order = new ArrayList<>();
                for (JSONObject row : libraryAdapter.rows) order.add(row.optString("uri"));
                // Numbers follow the new order; the order is kept for the next visit.
                main.post(() -> libraryAdapter.notifyItemRangeChanged(0, libraryAdapter.rows.size()));
                io.execute(() -> MergeWorkspace.order(activity, order));
              }
            });
    drag.attachToRecyclerView(library);
    libraryAdapter.drag = drag;
  }

  private void addMenu(View anchor) {
    androidx.appcompat.widget.PopupMenu menu = new androidx.appcompat.widget.PopupMenu(activity, anchor);
    menu.getMenu().add(0, 1, 0, "받은 영상에서 고르기");
    menu.getMenu().add(0, 2, 1, "기기에서 불러오기");
    menu.getMenu().add(0, 3, 2, "재생 안 되는 영상 고치기");
    menu.setOnMenuItemClickListener(
        item -> {
          if (item.getItemId() == 1) pickSaved();
          else if (item.getItemId() == 3) repairVideos();
          else pickDevice();
          return true;
        });
    menu.show();
  }

  /** The app's own list of the device's videos (asks for video access first). */
  private void pickDevice() {
    com.adownloader.app.MainActivity main = (com.adownloader.app.MainActivity) activity;
    main.requestVideoAccess(
        () -> {
          Set<String> added = new HashSet<>();
          for (JSONObject r : workspace) added.add(MergeWorkspace.key(r.optString("uri")));
          DevicePicker.show(
              activity,
              io,
              this::thumbnail,
              added,
              rows ->
                  io.execute(
                      () -> {
                        int count = MergeWorkspace.addSaved(activity, rows);
                        this.main.post(
                            () -> {
                              toast("영상 " + count + "개를 작업 공간에 추가했습니다.");
                              refresh(false);
                            });
                      }),
              main::importVideos);
        },
        () -> {
          toast("영상 접근을 허용하지 않아 파일 앱으로 엽니다.");
          main.importVideos();
        });
  }

  /**
   * Re-encodes chosen videos into ordinary MP4 files (a new file next to the old one, which stays):
   * for files a player refuses, such as plain joins made before v0.10.11.
   */
  private void repairVideos() {
    com.adownloader.app.MainActivity main = (com.adownloader.app.MainActivity) activity;
    Runnable choose =
        () ->
            DevicePicker.show(
                activity,
                io,
                this::thumbnail,
                "재생 안 되는 영상 고치기",
                "고치기",
                this::confirmRepair,
                () -> main.pickAnyFiles(uris -> io.execute(() -> {
                  List<JSONObject> rows = new ArrayList<>();
                  for (Uri uri : uris) {
                    JSONObject r = new JSONObject();
                    try {
                      r.put("uri", uri.toString()).put("name", displayName(uri));
                    } catch (Exception ignored) {
                    }
                    rows.add(r);
                  }
                  this.main.post(() -> confirmRepair(rows));
                })));
    // Without video access the list holds only this app's own files; the file picker still works.
    main.requestVideoAccess(choose, choose);
  }

  private String displayName(Uri uri) {
    try (Cursor c = activity.getContentResolver().query(uri, new String[] {android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
      if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
    } catch (RuntimeException ignored) {
    }
    String last = uri.getLastPathSegment();
    return last == null ? "영상" : last;
  }

  private void confirmRepair(List<JSONObject> rows) {
    if (disposed || rows.isEmpty()) return;
    UiSheets.action(
        activity,
        R.drawable.ic_media,
        "영상 " + rows.size() + "개 고치기",
        "영상을 다시 인코딩해서 어느 플레이어에서나 열리는 새 파일로 저장합니다. 이름 끝에 '(복구)'가 붙고, 원래 파일은 그대로 둡니다.\n진행은 다운로드 탭에서 볼 수 있습니다. 새 파일이 잘 재생되면 원래 파일은 직접 지우세요.",
        "취소",
        "고치기",
        () -> {
          var tasks = com.adownloader.app.tasks.TaskManager.get(activity);
          for (JSONObject r : rows) {
            String name = r.optString("name").replaceFirst("\\.[A-Za-z0-9]{2,4}$", "");
            JSONObject settings = new JSONObject();
            try {
              settings
                  .put("mode", com.adownloader.app.merge.MergePlanner.Mode.REPAIR.name())
                  .put("name", name + " (복구)")
                  .put("relativePath", "Movies/Adownloader/")
                  .put("deleteSources", false);
            } catch (Exception ignored) {
            }
            tasks.createMerge(
                name + " 복구",
                Collections.singletonList(
                    new com.adownloader.app.tasks.TaskManager.MergeSource(
                        Uri.parse(r.optString("uri")), r.optString("name"), r.optLong("duration"))),
                settings,
                id -> {
                  if (id <= 0) toast("'" + name + "' 고치기를 시작하지 못했습니다.");
                });
          }
          toast("영상 " + rows.size() + "개 고치기를 시작했습니다. 다운로드 탭에서 진행 상황을 볼 수 있습니다.");
        },
        null,
        null);
  }

  private void renderWorkspace() {
    long total = 0;
    for (JSONObject row : workspace) total += Math.max(0, row.optLong("duration"));
    ((TextView) activity.findViewById(R.id.library_summary))
        .setText(
            workspace.isEmpty()
                ? "합칠 영상을 추가하고, 체크해서 묶음을 고르세요"
                : workspace.size()
                    + "개"
                    + (total > 0 ? " · 총 " + DownloadHistory.duration(total) : "")
                    + (picked.isEmpty() ? " · 체크해서 묶음 선택" : " · " + picked.size() + "개 선택"));
    TextView merge = activity.findViewById(R.id.library_merge);
    if (picked.isEmpty()) {
      merge.setText(workspace.size() >= 2 ? "전체 " + workspace.size() + "개 병합" : "병합하기");
      merge.setEnabled(workspace.size() >= 2);
    } else {
      merge.setText(picked.size() >= 2 ? "선택한 " + picked.size() + "개 병합" : "2개 이상 선택하세요");
      merge.setEnabled(picked.size() >= 2);
    }
    activity.findViewById(R.id.library_clear).setVisibility(workspace.isEmpty() ? View.GONE : View.VISIBLE);
    TextView all = activity.findViewById(R.id.library_select_all);
    all.setVisibility(workspace.size() >= 2 ? View.VISIBLE : View.GONE);
    all.setText(!workspace.isEmpty() && picked.size() == workspace.size() ? "선택 해제" : "전체 선택");
  }

  /** The same file saved again gets " (1)" and the like; those are listed together. */
  static String sameName(String name) {
    String base = name == null ? "" : name.replaceFirst("\\.[A-Za-z0-9]{2,4}$", "");
    return base.replaceFirst("\\s*[(\\[]\\d{1,3}[)\\]]$", "").trim().toLowerCase(Locale.ROOT);
  }

  /** Saved videos with a check box each; already-added ones are shown as added. */
  private void pickSaved() {
    List<JSONObject> rows = new ArrayList<>(ownedVideos);
    if (rows.isEmpty()) {
      toast("아직 받은 영상이 없습니다.");
      return;
    }
    Map<String, Integer> names = new HashMap<>();
    Map<String, Long> newest = new HashMap<>();
    for (JSONObject r : rows) {
      String key = sameName(r.optString("name"));
      names.merge(key, 1, Integer::sum);
      newest.merge(key, r.optLong("time"), Math::max);
    }
    // Copies of one name sit together, at the place of the newest.
    rows.sort(
        Comparator.comparingLong((JSONObject r) -> -newest.get(sameName(r.optString("name"))))
            .thenComparing(r -> sameName(r.optString("name")))
            .thenComparingLong(r -> -r.optLong("time")));
    Set<String> added = new HashSet<>();
    for (JSONObject r : workspace) added.add(MergeWorkspace.key(r.optString("uri")));
    LinkedHashSet<Integer> chosen = new LinkedHashSet<>();
    View content = activity.getLayoutInflater().inflate(R.layout.sheet_list, null);
    ((TextView) content.findViewById(R.id.sheet_title)).setText("받은 영상에서 고르기");
    long copies = names.values().stream().filter(n -> n > 1).count();
    ((TextView) content.findViewById(R.id.sheet_subtitle))
        .setText(
            rows.size()
                + "개"
                + (copies > 0 ? " · 같은 이름으로 여러 번 받은 영상 " + copies + "종은 '중복'으로 묶어 보여줍니다" : ""));
    com.google.android.material.button.MaterialButton confirm =
        new com.google.android.material.button.MaterialButton(activity);
    confirm.setText("추가");
    confirm.setEnabled(false);
    LinearLayout.LayoutParams params =
        new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    int margin = UiSheets.dp(activity, 24);
    params.setMargins(margin, UiSheets.dp(activity, 8), margin, UiSheets.dp(activity, 12));
    ((LinearLayout) content).addView(confirm, params);
    RecyclerView list = content.findViewById(R.id.sheet_list);
    list.setLayoutManager(new LinearLayoutManager(activity));
    list.setAdapter(
        new RecyclerView.Adapter<BatchSheet.Holder>() {
          @Override
          public int getItemCount() {
            return rows.size();
          }

          @Override
          public BatchSheet.Holder onCreateViewHolder(ViewGroup parent, int type) {
            return new BatchSheet.Holder(activity.getLayoutInflater().inflate(R.layout.item_batch_entry, parent, false));
          }

          @Override
          public void onBindViewHolder(BatchSheet.Holder h, int position) {
            JSONObject r = rows.get(position);
            boolean already = added.contains(MergeWorkspace.key(r.optString("uri")));
            int same = names.get(sameName(r.optString("name")));
            h.handle.setVisibility(View.GONE);
            h.number.setVisibility(same > 1 ? View.VISIBLE : View.GONE);
            h.number.setText("중복");
            h.title.setText(r.optString("name"));
            h.info.setText(facts(r) + (already ? " · 이미 추가됨" : ""));
            h.check.setOnCheckedChangeListener(null);
            h.check.setChecked(already || chosen.contains(position));
            h.check.setEnabled(!already);
            h.itemView.setAlpha(already ? 0.5f : 1f);
            h.check.setOnCheckedChangeListener(
                (button, checked) -> {
                  if (checked) chosen.add(position);
                  else chosen.remove(position);
                  confirm.setEnabled(!chosen.isEmpty());
                  confirm.setText(chosen.isEmpty() ? "추가" : chosen.size() + "개 추가");
                });
            h.itemView.setOnClickListener(v -> { if (!already) h.check.toggle(); });
          }
        });
    com.google.android.material.bottomsheet.BottomSheetDialog dialog = UiSheets.show(activity, content, true);
    content.findViewById(R.id.sheet_close).setOnClickListener(v -> dialog.dismiss());
    confirm.setOnClickListener(
        v -> {
          List<JSONObject> picked = new ArrayList<>();
          // Added oldest first: usually the order the parts were saved in.
          for (int i : chosen) picked.add(rows.get(i));
          picked.sort(Comparator.comparingLong(r -> r.optLong("time")));
          dialog.dismiss();
          io.execute(
              () -> {
                int count = MergeWorkspace.addSaved(activity, picked);
                main.post(
                    () -> {
                      toast("영상 " + count + "개를 작업 공간에 추가했습니다.");
                      refresh(false);
                    });
              });
        });
  }

  private void mergeWorkspace() {
    List<JSONObject> rows = new ArrayList<>();
    for (JSONObject r : workspace)
      if (picked.isEmpty() || picked.contains(MergeWorkspace.key(r.optString("uri")))) rows.add(r);
    if (rows.size() < 2) return;
    List<MergeSheet.Clip> clips = new ArrayList<>();
    // The workspace order is the merge order (the sheet can still re-sort).
    for (JSONObject r : rows)
      clips.add(new MergeSheet.Clip(Uri.parse(r.optString("uri")), r.optString("name"), r.optLong("time"), r.optLong("duration"), r.optLong("bytes")));
    MergeSheet.show(
        activity,
        clips,
        ((com.adownloader.app.MainActivity) activity)::pickFolder,
        this::toast,
        merged ->
            // This group goes on in the downloads tab; it leaves the workspace so the next group
            // can be picked right away (the files stay).
            io.execute(
                () -> {
                  MergeWorkspace.remove(activity, merged);
                  main.post(
                      () -> {
                        for (String uri : merged) picked.remove(MergeWorkspace.key(uri));
                        toast("영상 " + merged.size() + "개 병합을 시작했습니다. 진행은 다운로드 탭에서 볼 수 있고, 이 영상들은 작업 공간에서 뺐습니다.");
                        refresh(false);
                      });
                }));
  }

  private static final class LibraryHolder extends RecyclerView.ViewHolder {
    final ImageView image;
    final TextView number, title, detail, duration;
    final View remove, handle;
    final CheckBox check;

    LibraryHolder(View view) {
      super(view);
      number = view.findViewById(R.id.library_number);
      check = view.findViewById(R.id.library_check);
      remove = view.findViewById(R.id.library_remove);
      handle = view.findViewById(R.id.library_handle);
      image = view.findViewById(R.id.library_thumbnail);
      title = view.findViewById(R.id.library_title);
      detail = view.findViewById(R.id.library_detail);
      duration = view.findViewById(R.id.library_duration);
    }
  }

  public void close() {
    disposed = true;
    com.adownloader.app.jobs.DownloadJobStore.unobserve(jobChanged);
    com.adownloader.app.tasks.TaskStore.unobserve(jobChanged);
    main.removeCallbacksAndMessages(null);
    io.shutdownNow();
    thumbnailRequests.values().forEach(CancellationSignal::cancel);
    thumbnailRequests.clear();
    images.shutdownNow();
    thumbnails.evictAll();
  }
}
