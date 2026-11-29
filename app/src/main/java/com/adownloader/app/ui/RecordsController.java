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

/** Downloads and owned-file library. Only exact app-owned MediaStore URIs are queried. */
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
  private List<JSONObject> all = new ArrayList<>();
  private List<JSONObject> ownedVideos = new ArrayList<>();
  private volatile boolean disposed;
  private boolean loading, pendingRefresh;
  private final ConcurrentMap<String, CancellationSignal> thumbnailRequests =
      new ConcurrentHashMap<>();
  private int filter = R.id.filter_all;

  public RecordsController(Activity activity) {
    this.activity = activity;
    downloads = activity.findViewById(R.id.download_list);
    library = activity.findViewById(R.id.library_list);
    downloadEmpty = activity.findViewById(R.id.download_empty);
    libraryEmpty = activity.findViewById(R.id.library_empty);
    ((TextView) libraryEmpty.findViewById(R.id.empty_title)).setText("다운로드한 영상이 여기에 표시됩니다.");
    ((TextView) libraryEmpty.findViewById(R.id.empty_message)).setText("영상을 선택하면 기본 플레이어로 열립니다.");
    ((ImageView) libraryEmpty.findViewById(R.id.empty_icon)).setImageResource(R.drawable.ic_play);
    downloadRefresh = activity.findViewById(R.id.download_refresh);
    libraryRefresh = activity.findViewById(R.id.library_refresh);
    activity
        .findViewById(R.id.download_menu)
        .setOnClickListener(
            view -> {
              androidx.appcompat.widget.PopupMenu menu =
                  new androidx.appcompat.widget.PopupMenu(activity, view);
              menu.getMenu().add(0, 1, 0, "완료 기록 지우기");
              menu.getMenu().add(0, 2, 1, "실패·취소 기록 정리");
              menu.getMenu().add(0, 3, 2, "최근 실패 보고서 다운로드");
              menu.setOnMenuItemClickListener(
                  item -> {
                    if (item.getItemId() == 3) {
                      FailureJournalUi.download(activity, 0);
                      return true;
                    }
                    boolean failures = item.getItemId() != 1;
                    long count =
                        all.stream()
                            .filter(
                                row ->
                                    row.optString("jobState").equals("FAILED")
                                        || row.optString("jobState").equals("CANCELED"))
                            .count();
                    if (failures && count == 0) {
                      Toast.makeText(activity, "정리할 실패·취소 기록이 없습니다.", Toast.LENGTH_SHORT).show();
                      return true;
                    }
                    UiSheets.action(
                        activity,
                        R.drawable.ic_download,
                        failures ? "실패·취소 기록 정리" : "다운로드 기록 지우기",
                        failures
                            ? "실패 및 취소된 다운로드 기록 " + count + "개를 정리할까요?\n완료된 파일과 복구 가능한 작업은 유지됩니다."
                            : "목록 기록만 지웁니다. 저장한 영상은 유지됩니다.",
                        "취소",
                        failures ? "기록 정리" : "기록 지우기",
                        () ->
                            com.adownloader.app.jobs.DownloadJobs.get(activity)
                                .clearHistory(
                                    item.getItemId() == 1
                                        ? com.adownloader.app.jobs.DownloadJobStore.State.COMPLETED
                                        : com.adownloader.app.jobs.DownloadJobStore.State.FAILED),
                        null,
                        null);
                    return true;
                  });
              menu.show();
            });
    downloadRefresh.setOnRefreshListener(() -> refresh(true));
    libraryRefresh.setOnRefreshListener(() -> refresh(true));
    downloads.setLayoutManager(new GridLayoutManager(activity, 1));
    library.setLayoutManager(new GridLayoutManager(activity, 2));
    downloads.addItemDecoration(FoldLayoutController.gridDecoration(activity));
    library.addItemDecoration(FoldLayoutController.gridDecoration(activity));
    downloads.setAdapter(downloadAdapter);
    library.setAdapter(libraryAdapter);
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
    resize();
    refresh(false);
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
    ((GridLayoutManager) library.getLayoutManager())
        .setSpanCount(libraryWidth >= 1000 ? 4 : librarySplit ? 2 : libraryWidth >= 700 ? 3 : 2);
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
          for (JSONObject row : rows) if (DownloadHistory.done(row)) enrich(row, force);
          List<JSONObject> videos = loadOwnedVideos(rows);
          main.post(
              () -> {
                if (disposed) return;
                all = rows;
                ownedVideos = videos;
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
    Map<String, JSONObject> videos = new LinkedHashMap<>();
    for (JSONObject row : history)
      if (DownloadHistory.done(row)
          && row.optBoolean("available")
          && !row.optString("mime").startsWith("audio/")) videos.put(row.optString("uri"), row);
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
    String selection =
        MediaStore.MediaColumns.OWNER_PACKAGE_NAME
            + "=? AND "
            + MediaStore.MediaColumns.RELATIVE_PATH
            + " LIKE ?";
    try (Cursor cursor =
        activity
            .getContentResolver()
            .query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                columns,
                selection,
                new String[] {
                  activity.getPackageName(),
                  android.os.Environment.DIRECTORY_MOVIES + "/Adownloader/%"
                },
                MediaStore.Video.Media.DATE_ADDED + " DESC")) {
      while (cursor != null && cursor.moveToNext()) {
        String uri =
            ContentUris.withAppendedId(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cursor.getLong(0))
                .toString();
        if (videos.containsKey(uri)) continue;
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
        videos.put(uri, row);
      }
    } catch (Exception ignored) {
    } // Own-URI history remains available on providers with a restricted owner query.
    List<JSONObject> result = new ArrayList<>(videos.values());
    result.sort((a, b) -> Long.compare(b.optLong("time"), a.optLong("time")));
    return result;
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
    List<JSONObject> visible = new ArrayList<>(), videos = ownedVideos;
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
    downloadEmpty.setVisibility(visible.isEmpty() ? View.VISIBLE : View.GONE);
    libraryEmpty.setVisibility(videos.isEmpty() ? View.VISIBLE : View.GONE);
    ((TextView) activity.findViewById(R.id.download_summary))
        .setText(
            all.isEmpty()
                ? "원본 그대로, 내 기기에"
                : "진행 중 " + active + " · 완료 " + complete + " · 실패 " + failed);
    ((TextView) activity.findViewById(R.id.library_summary))
        .setText(videos.isEmpty() ? "좋아하는 플레이어로 이어서 감상하세요" : videos.size() + "개의 영상 · 기본 플레이어로 열기");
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
      String state =
          row.optString("state") + (row.has("queue") ? " · " + row.optInt("queue") + "번째" : "");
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
            if (openSource)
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
        state.equals("FAILED") || state.equals("NEEDS_REFRESH") || state.equals("PAUSED")
            ? com.adownloader.app.jobs.JobNotifications.message(
                row.optString("error"),
                com.adownloader.app.jobs.DownloadJobStore.State.valueOf(state))
            : row.optString("phase");
    List<String> numbers = new ArrayList<>();
    if (running && row.has("percent") && (total > 0 || row.optInt("segments") > 0))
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
    String figures = android.text.TextUtils.join(" · ", numbers);
    if (stage.isEmpty()) stage = row.optString("state");
    return figures.isEmpty() ? stage : stage + "\n" + figures;
  }

  private static final class DownloadHolder extends RecyclerView.ViewHolder {
    final TextView title, subtitle, detail;
    final View diagnostic;
    final com.google.android.material.button.MaterialButton open, primary, secondary;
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
      image = view.findViewById(R.id.item_thumbnail);
      progress = view.findViewById(R.id.item_progress);
    }
  }

  private final class LibraryAdapter extends RecyclerView.Adapter<LibraryHolder> {
    List<JSONObject> rows = new ArrayList<>();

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
    public void onBindViewHolder(LibraryHolder holder, int position) {
      JSONObject row = rows.get(position);
      holder.title.setText(row.optString("name"));
      holder.detail.setText(
          DownloadHistory.size(activity, row.optLong("bytes")) + " · " + date(row));
      holder.duration.setText(
          row.optLong("duration") > 0 ? DownloadHistory.duration(row.optLong("duration")) : "");
      holder.duration.setVisibility(row.optLong("duration") > 0 ? View.VISIBLE : View.GONE);
      thumbnail(holder.image, row);
      holder.itemView.setContentDescription(row.optString("name") + " 재생");
      holder.itemView.setOnClickListener(
          v -> MediaOpener.open(activity, row.optString("uri"), row.optString("mime")));
    }
  }

  private static final class LibraryHolder extends RecyclerView.ViewHolder {
    final ImageView image;
    final TextView title, detail, duration;

    LibraryHolder(View view) {
      super(view);
      image = view.findViewById(R.id.library_thumbnail);
      title = view.findViewById(R.id.library_title);
      detail = view.findViewById(R.id.library_detail);
      duration = view.findViewById(R.id.library_duration);
    }
  }

  public void close() {
    disposed = true;
    com.adownloader.app.jobs.DownloadJobStore.unobserve(jobChanged);
    main.removeCallbacksAndMessages(null);
    io.shutdownNow();
    thumbnailRequests.values().forEach(CancellationSignal::cancel);
    thumbnailRequests.clear();
    images.shutdownNow();
    thumbnails.evictAll();
  }
}
