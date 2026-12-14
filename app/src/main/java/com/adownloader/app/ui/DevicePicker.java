package com.adownloader.app.ui;

import android.app.Activity;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import android.view.*;
import android.widget.*;
import androidx.recyclerview.widget.*;
import com.adownloader.app.R;
import com.adownloader.app.tasks.NaturalOrder;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.function.*;
import org.json.JSONObject;

/**
 * The merge tab's "기기에서 불러오기": the device's videos listed by the app itself, by folder, in the
 * sort order the user chose last time (kept between visits). Checked videos are added to the
 * workspace in the order shown.
 */
final class DevicePicker {
  static final String PREFS = "library", SORT = "deviceSort", FOLDER = "deviceFolder";
  static final String[] SORT_KEYS = {"date_desc", "date_asc", "name_asc", "name_desc", "size_desc", "length_desc"};
  static final String[] SORT_LABELS = {"최신순", "오래된순", "이름순", "이름 역순", "큰 파일순", "긴 영상순"};

  private final Activity activity;
  private final ExecutorService io;
  private final BiConsumer<ImageView, JSONObject> thumbnail;
  private final Consumer<List<JSONObject>> picked;
  private final Runnable files;
  private final SharedPreferences prefs;
  private final List<JSONObject> all = new ArrayList<>();
  private List<JSONObject> shown = new ArrayList<>();
  private final LinkedHashSet<String> chosen = new LinkedHashSet<>();
  private Set<String> already = new HashSet<>();
  private View content;
  private String title = "기기에서 불러오기", action = "추가";
  // Repair: every video-like file, also those the media scanner did not file as video (a file it
  // could not read is often listed as an unknown file, which is exactly the file to repair).
  private boolean anyVideoFile;
  private final Adapter adapter = new Adapter();

  private DevicePicker(
      Activity activity,
      ExecutorService io,
      BiConsumer<ImageView, JSONObject> thumbnail,
      Set<String> already,
      Consumer<List<JSONObject>> picked,
      Runnable files) {
    this.activity = activity;
    this.io = io;
    this.thumbnail = thumbnail;
    this.already = already;
    this.picked = picked;
    this.files = files;
    this.prefs = activity.getSharedPreferences(PREFS, 0);
  }

  /** {@code already}: workspace keys (shown as added); {@code files}: opens the system file picker. */
  static void show(
      Activity activity,
      ExecutorService io,
      BiConsumer<ImageView, JSONObject> thumbnail,
      Set<String> already,
      Consumer<List<JSONObject>> picked,
      Runnable files) {
    new DevicePicker(activity, io, thumbnail, already, picked, files).open();
  }

  /** As above with another title and button word (for example "복구"). */
  static void show(
      Activity activity,
      ExecutorService io,
      BiConsumer<ImageView, JSONObject> thumbnail,
      String title,
      String action,
      Consumer<List<JSONObject>> picked,
      Runnable files) {
    DevicePicker picker = new DevicePicker(activity, io, thumbnail, new HashSet<>(), picked, files);
    picker.title = title;
    picker.action = action;
    picker.anyVideoFile = true;
    picker.open();
  }

  static int sortIndex(String key) {
    for (int i = 0; i < SORT_KEYS.length; i++) if (SORT_KEYS[i].equals(key)) return i;
    return 0;
  }

  static Comparator<JSONObject> order(String key) {
    Comparator<JSONObject> byName = Comparator.comparing((JSONObject r) -> r.optString("name"), NaturalOrder.INSTANCE);
    Comparator<JSONObject> byDate = Comparator.comparingLong((JSONObject r) -> r.optLong("time"));
    switch (key) {
      case "date_asc":
        return byDate.thenComparing(byName);
      case "name_asc":
        return byName.thenComparing(byDate);
      case "name_desc":
        return byName.reversed().thenComparing(byDate);
      case "size_desc":
        return Comparator.comparingLong((JSONObject r) -> -r.optLong("bytes")).thenComparing(byName);
      case "length_desc":
        return Comparator.comparingLong((JSONObject r) -> -r.optLong("duration")).thenComparing(byName);
      default:
        return byDate.reversed().thenComparing(byName);
    }
  }

  private void open() {
    content = activity.getLayoutInflater().inflate(R.layout.sheet_device_videos, null);
    ((TextView) content.findViewById(R.id.device_title)).setText(title);
    RecyclerView list = content.findViewById(R.id.device_list);
    list.setLayoutManager(new LinearLayoutManager(activity));
    list.setAdapter(adapter);
    var dialog = UiSheets.show(activity, content, true);
    content.findViewById(R.id.device_close).setOnClickListener(v -> dialog.dismiss());
    if (files == null) content.findViewById(R.id.device_files).setVisibility(View.GONE);
    content.findViewById(R.id.device_files).setOnClickListener(v -> {
      dialog.dismiss();
      files.run();
    });
    content.findViewById(R.id.device_sort).setOnClickListener(this::sortMenu);
    content.findViewById(R.id.device_folder).setOnClickListener(this::folderMenu);
    content.findViewById(R.id.device_select_all).setOnClickListener(v -> {
      boolean every = true;
      for (JSONObject r : shown) if (!added(r) && !chosen.contains(r.optString("uri"))) every = false;
      for (JSONObject r : shown) {
        if (added(r)) continue;
        if (every) chosen.remove(r.optString("uri"));
        else chosen.add(r.optString("uri"));
      }
      adapter.notifyDataSetChanged();
      renderButtons();
    });
    content.findViewById(R.id.device_add).setOnClickListener(v -> {
      // Added in the order shown, so the workspace follows the chosen sort.
      List<JSONObject> out = new ArrayList<>();
      for (JSONObject r : shown) if (chosen.contains(r.optString("uri"))) out.add(r);
      for (JSONObject r : all)
        if (chosen.contains(r.optString("uri")) && !out.contains(r)) out.add(r);
      dialog.dismiss();
      picked.accept(out);
    });
    ((TextView) content.findViewById(R.id.device_summary)).setText("영상 목록을 읽는 중…");
    renderSortLabel();
    io.execute(() -> {
      List<JSONObject> rows = anyVideoFile ? queryFiles(activity) : query(activity);
      activity.runOnUiThread(() -> {
        if (!dialog.isShowing()) return;
        all.clear();
        all.addAll(rows);
        render();
      });
    });
  }

  private boolean added(JSONObject r) {
    return already.contains(MergeWorkspace.key(r.optString("uri")));
  }

  private String sortKey() {
    return SORT_KEYS[sortIndex(prefs.getString(SORT, SORT_KEYS[0]))];
  }

  private void renderSortLabel() {
    ((TextView) content.findViewById(R.id.device_sort)).setText(SORT_LABELS[sortIndex(sortKey())]);
    String folder = prefs.getString(FOLDER, "");
    ((TextView) content.findViewById(R.id.device_folder)).setText(folder.isEmpty() ? "모든 폴더" : folder);
  }

  private void sortMenu(View anchor) {
    androidx.appcompat.widget.PopupMenu menu = new androidx.appcompat.widget.PopupMenu(activity, anchor);
    for (int i = 0; i < SORT_LABELS.length; i++) menu.getMenu().add(0, i, i, SORT_LABELS[i]);
    menu.setOnMenuItemClickListener(item -> {
      prefs.edit().putString(SORT, SORT_KEYS[item.getItemId()]).apply();
      render();
      return true;
    });
    menu.show();
  }

  private void folderMenu(View anchor) {
    TreeMap<String, Integer> folders = new TreeMap<>(NaturalOrder.INSTANCE);
    for (JSONObject r : all) folders.merge(r.optString("folder"), 1, Integer::sum);
    androidx.appcompat.widget.PopupMenu menu = new androidx.appcompat.widget.PopupMenu(activity, anchor);
    List<String> names = new ArrayList<>();
    names.add("");
    menu.getMenu().add(0, 0, 0, "모든 폴더 (" + all.size() + ")");
    for (Map.Entry<String, Integer> f : folders.entrySet()) {
      names.add(f.getKey());
      menu.getMenu().add(0, names.size() - 1, names.size() - 1, (f.getKey().isEmpty() ? "(폴더 없음)" : f.getKey()) + " (" + f.getValue() + ")");
    }
    menu.setOnMenuItemClickListener(item -> {
      prefs.edit().putString(FOLDER, names.get(item.getItemId())).apply();
      render();
      return true;
    });
    menu.show();
  }

  private void render() {
    renderSortLabel();
    String folder = prefs.getString(FOLDER, "");
    boolean folderExists = false;
    for (JSONObject r : all) if (r.optString("folder").equals(folder)) folderExists = true;
    if (!folder.isEmpty() && !folderExists) {
      // The remembered folder is gone (or not shared with the app): show everything.
      folder = "";
      ((TextView) content.findViewById(R.id.device_folder)).setText("모든 폴더");
    }
    List<JSONObject> rows = new ArrayList<>();
    for (JSONObject r : all) if (folder.isEmpty() || r.optString("folder").equals(folder)) rows.add(r);
    rows.sort(order(sortKey()));
    shown = rows;
    adapter.notifyDataSetChanged();
    View empty = content.findViewById(R.id.device_empty);
    empty.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
    if (rows.isEmpty()) {
      ((TextView) empty.findViewById(R.id.empty_title)).setText("보이는 영상이 없습니다.");
      ((TextView) empty.findViewById(R.id.empty_message))
          .setText("영상 접근을 일부만 허용했다면 설정에서 바꾸거나, 아래 '파일 앱에서'로 고르세요.");
      ((ImageView) empty.findViewById(R.id.empty_icon)).setImageResource(R.drawable.ic_media);
    }
    ((TextView) content.findViewById(R.id.device_summary)).setText(rows.size() + "개 · 정렬과 폴더는 다음에도 그대로 유지됩니다");
    renderButtons();
  }

  private void renderButtons() {
    TextView add = content.findViewById(R.id.device_add);
    add.setEnabled(!chosen.isEmpty());
    add.setText(chosen.isEmpty() ? action : chosen.size() + "개 " + action);
    boolean every = !shown.isEmpty();
    for (JSONObject r : shown) if (!added(r) && !chosen.contains(r.optString("uri"))) every = false;
    ((TextView) content.findViewById(R.id.device_select_all)).setText(every ? "선택 해제" : "전체 선택");
  }

  /** Every video the app may read, newest first; pending (still being written) files are left out. */
  static List<JSONObject> query(Context context) {
    List<JSONObject> rows = new ArrayList<>();
    String[] columns = {
      MediaStore.Video.Media._ID,
      MediaStore.Video.Media.DISPLAY_NAME,
      MediaStore.Video.Media.SIZE,
      MediaStore.Video.Media.MIME_TYPE,
      MediaStore.Video.Media.DATE_MODIFIED,
      MediaStore.Video.Media.DURATION,
      MediaStore.Video.Media.WIDTH,
      MediaStore.Video.Media.HEIGHT,
      MediaStore.Video.Media.BUCKET_DISPLAY_NAME
    };
    try (Cursor c =
        context
            .getContentResolver()
            .query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                columns,
                MediaStore.MediaColumns.IS_PENDING + "=0",
                null,
                MediaStore.Video.Media.DATE_MODIFIED + " DESC")) {
      while (c != null && c.moveToNext()) {
        JSONObject r = new JSONObject();
        r.put("uri", ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, c.getLong(0)).toString());
        r.put("name", c.isNull(1) ? "" : c.getString(1));
        r.put("bytes", c.getLong(2));
        r.put("mime", c.isNull(3) ? "video/*" : c.getString(3));
        r.put("time", c.getLong(4) * 1000);
        r.put("duration", c.getLong(5));
        r.put("width", c.getLong(6));
        r.put("height", c.getLong(7));
        r.put("folder", c.isNull(8) ? "" : c.getString(8));
        r.put("origin", "device");
        rows.add(r);
      }
    } catch (Exception unreadable) {
      // No access or no provider: the list stays empty and the file picker remains.
    }
    return rows;
  }

  static final String[] VIDEO_EXTENSIONS = {"mp4", "m4v", "mov", "mkv", "webm", "3gp", "ts", "avi"};

  /** Video-like files whatever the media scanner filed them as (by type, MIME type or name). */
  static List<JSONObject> queryFiles(Context context) {
    List<JSONObject> rows = new ArrayList<>();
    Uri files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL);
    StringBuilder where =
        new StringBuilder(MediaStore.MediaColumns.IS_PENDING + "=0 AND (")
            .append(MediaStore.Files.FileColumns.MEDIA_TYPE).append("=").append(MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO)
            .append(" OR ").append(MediaStore.MediaColumns.MIME_TYPE).append(" LIKE 'video/%'");
    List<String> args = new ArrayList<>();
    for (String ext : VIDEO_EXTENSIONS) {
      where.append(" OR ").append(MediaStore.MediaColumns.DISPLAY_NAME).append(" LIKE ?");
      args.add("%." + ext);
    }
    where.append(")");
    String[] columns = {
      MediaStore.MediaColumns._ID,
      MediaStore.MediaColumns.DISPLAY_NAME,
      MediaStore.MediaColumns.SIZE,
      MediaStore.MediaColumns.MIME_TYPE,
      MediaStore.MediaColumns.DATE_MODIFIED,
      MediaStore.MediaColumns.DURATION,
      MediaStore.MediaColumns.WIDTH,
      MediaStore.MediaColumns.HEIGHT,
      MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
      MediaStore.Files.FileColumns.MEDIA_TYPE
    };
    try (Cursor c =
        context
            .getContentResolver()
            .query(files, columns, where.toString(), args.toArray(new String[0]), MediaStore.MediaColumns.DATE_MODIFIED + " DESC")) {
      while (c != null && c.moveToNext()) {
        boolean video = c.getInt(9) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
        JSONObject r = new JSONObject();
        // A video keeps its video address; anything else is opened through the files collection.
        Uri base = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : files;
        r.put("uri", ContentUris.withAppendedId(base, c.getLong(0)).toString());
        r.put("name", c.isNull(1) ? "" : c.getString(1));
        r.put("bytes", c.getLong(2));
        r.put("mime", c.isNull(3) ? "video/*" : c.getString(3));
        r.put("time", c.getLong(4) * 1000);
        r.put("duration", c.getLong(5));
        r.put("width", c.getLong(6));
        r.put("height", c.getLong(7));
        r.put("folder", c.isNull(8) ? "" : c.getString(8));
        if (!video) r.put("unrecognized", true);
        r.put("origin", "device");
        rows.add(r);
      }
    } catch (Exception unreadable) {
      return query(context);
    }
    return rows;
  }

  private final class Adapter extends RecyclerView.Adapter<Holder> {
    @Override
    public int getItemCount() {
      return shown.size();
    }

    @Override
    public Holder onCreateViewHolder(ViewGroup parent, int type) {
      return new Holder(activity.getLayoutInflater().inflate(R.layout.item_device_video, parent, false));
    }

    @Override
    public void onBindViewHolder(Holder h, int position) {
      JSONObject r = shown.get(position);
      String uri = r.optString("uri");
      boolean isAdded = added(r);
      h.title.setText(r.optString("name"));
      List<String> info = new ArrayList<>();
      if (r.optLong("height") > 0) info.add(r.optLong("height") + "p");
      if (r.optLong("bytes") > 0) info.add(DownloadHistory.size(activity, r.optLong("bytes")));
      info.add(android.text.format.DateFormat.format("yy.MM.dd HH:mm", r.optLong("time")).toString());
      if (!r.optString("folder").isEmpty()) info.add(r.optString("folder"));
      if (r.optBoolean("unrecognized")) info.add("영상으로 인식 안 됨");
      if (isAdded) info.add("이미 추가됨");
      h.info.setText(android.text.TextUtils.join(" · ", info));
      h.duration.setText(r.optLong("duration") > 0 ? DownloadHistory.duration(r.optLong("duration")) : "");
      h.duration.setVisibility(r.optLong("duration") > 0 ? View.VISIBLE : View.GONE);
      h.check.setChecked(isAdded || chosen.contains(uri));
      h.check.setEnabled(!isAdded);
      h.itemView.setAlpha(isAdded ? 0.5f : 1f);
      h.itemView.setOnClickListener(v -> {
        if (isAdded) return;
        if (!chosen.remove(uri)) chosen.add(uri);
        h.check.setChecked(chosen.contains(uri));
        renderButtons();
      });
      thumbnail.accept(h.image, r);
    }
  }

  private static final class Holder extends RecyclerView.ViewHolder {
    final CheckBox check;
    final ImageView image;
    final TextView title, info, duration;

    Holder(View v) {
      super(v);
      check = v.findViewById(R.id.device_check);
      image = v.findViewById(R.id.device_thumbnail);
      title = v.findViewById(R.id.device_title);
      info = v.findViewById(R.id.device_info);
      duration = v.findViewById(R.id.device_duration);
    }
  }
}
