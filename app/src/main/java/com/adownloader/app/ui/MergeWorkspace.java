package com.adownloader.app.ui;

import android.content.*;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.util.*;
import org.json.*;

/**
 * The merge workspace (the "병합" tab): only the videos the user put there, in the order they set.
 * Saved downloads are added by their MediaStore address; videos picked from elsewhere on the device
 * keep a persisted read permission. Removing a video here never deletes its file.
 */
public final class MergeWorkspace {
  private static final String PREFS = "library", KEY = "workspace", LEGACY_KEY = "imports";

  private MergeWorkspace() {}

  /**
   * One key per file: MediaStore lists the same row as content://media/external/... and
   * content://media/external_primary/..., so media addresses compare by their row number.
   */
  public static String key(String uri) {
    Uri parsed = Uri.parse(uri == null ? "" : uri);
    if ("media".equals(parsed.getAuthority())) {
      String id = parsed.getLastPathSegment();
      if (id != null && id.matches("\\d+")) return "media:" + id;
    }
    return uri == null ? "" : uri;
  }

  private static JSONArray saved(Context context) throws JSONException {
    SharedPreferences prefs = context.getSharedPreferences(PREFS, 0);
    // Videos imported into the old My Videos tab were the user's own picks: they start the workspace.
    return new JSONArray(prefs.getString(KEY, prefs.getString(LEGACY_KEY, "[]")));
  }

  private static void save(Context context, JSONArray rows) {
    context.getSharedPreferences(PREFS, 0).edit().putString(KEY, rows.toString()).remove(LEGACY_KEY).apply();
  }

  /** The workspace in its order; files that are gone or no longer readable are left out. */
  public static synchronized List<JSONObject> read(Context context) {
    List<JSONObject> out = new ArrayList<>();
    try {
      JSONArray saved = saved(context);
      for (int i = 0; i < saved.length(); i++) {
        JSONObject row = saved.optJSONObject(i);
        if (row == null) continue;
        if (readable(context, Uri.parse(row.optString("uri")))) out.add(row);
      }
    } catch (JSONException invalid) {
      // An unreadable list is treated as empty; nothing is deleted.
    }
    return out;
  }

  private static boolean readable(Context context, Uri uri) {
    try (Cursor c = context.getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
      return c != null && c.moveToFirst();
    } catch (RuntimeException gone) {
      return false;
    }
  }

  private static Set<String> keys(JSONArray saved) {
    Set<String> known = new HashSet<>();
    for (int i = 0; i < saved.length(); i++) {
      JSONObject row = saved.optJSONObject(i);
      if (row != null) known.add(key(row.optString("uri")));
    }
    return known;
  }

  /** Adds saved videos (rows as listed in the downloads); returns how many were new. */
  public static synchronized int addSaved(Context context, List<JSONObject> rows) {
    int added = 0;
    try {
      JSONArray saved = saved(context);
      Set<String> known = keys(saved);
      for (JSONObject source : rows) {
        String uri = source.optString("uri");
        if (uri.isEmpty() || !known.add(key(uri))) continue;
        JSONObject row = new JSONObject().put("uri", uri);
        for (String field : new String[] {"name", "bytes", "duration", "width", "height", "mime", "time", "origin"})
          if (source.has(field)) row.put(field, source.get(field));
        saved.put(row);
        added++;
      }
      save(context, saved);
    } catch (JSONException invalid) {
      return added;
    }
    return added;
  }

  /** Adds documents picked on the device; returns how many were new. */
  public static synchronized int addPicked(Context context, List<Uri> uris) {
    int added = 0;
    try {
      JSONArray saved = saved(context);
      Set<String> known = keys(saved);
      for (Uri uri : uris) {
        if (!known.add(key(uri.toString()))) continue;
        try {
          context.getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException notPersistable) {
          // Still usable while the app runs; it disappears from the list when access ends.
        }
        JSONObject row = new JSONObject().put("uri", uri.toString()).put("imported", true).put("mime", "video/*");
        try (Cursor c =
            context.getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
          if (c != null && c.moveToFirst()) {
            row.put("name", c.getString(0));
            if (!c.isNull(1)) row.put("bytes", c.getLong(1));
          }
        } catch (RuntimeException ignored) {
        }
        try (MediaMetadataRetriever r = new MediaMetadataRetriever()) {
          r.setDataSource(context, uri);
          String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
          String w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
          String h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
          String m = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE);
          if (d != null) row.put("duration", Long.parseLong(d));
          if (w != null) row.put("width", Long.parseLong(w));
          if (h != null) row.put("height", Long.parseLong(h));
          if (m != null) row.put("mime", m);
        } catch (Exception ignored) {
        }
        row.put("time", System.currentTimeMillis());
        saved.put(row);
        added++;
      }
      save(context, saved);
    } catch (JSONException invalid) {
      return added;
    }
    return added;
  }

  /** Takes videos out of the workspace (the files stay). */
  public static synchronized void remove(Context context, Collection<String> uris) {
    Set<String> gone = new HashSet<>();
    for (String uri : uris) gone.add(key(uri));
    try {
      JSONArray saved = saved(context), kept = new JSONArray();
      for (int i = 0; i < saved.length(); i++) {
        JSONObject row = saved.optJSONObject(i);
        if (row == null) continue;
        if (!gone.contains(key(row.optString("uri")))) {
          kept.put(row);
          continue;
        }
        if (row.optBoolean("imported"))
          try {
            context.getContentResolver().releasePersistableUriPermission(Uri.parse(row.optString("uri")), Intent.FLAG_GRANT_READ_URI_PERMISSION);
          } catch (SecurityException notHeld) {
          }
      }
      save(context, kept);
    } catch (JSONException ignored) {
    }
  }

  /** Empties the workspace (the files stay). */
  public static synchronized void clear(Context context) {
    List<String> all = new ArrayList<>();
    for (JSONObject row : readAll(context)) all.add(row.optString("uri"));
    remove(context, all);
  }

  private static List<JSONObject> readAll(Context context) {
    List<JSONObject> out = new ArrayList<>();
    try {
      JSONArray saved = saved(context);
      for (int i = 0; i < saved.length(); i++) if (saved.optJSONObject(i) != null) out.add(saved.optJSONObject(i));
    } catch (JSONException ignored) {
    }
    return out;
  }

  /** Stores the order the user dragged to; videos not named keep their place after those named. */
  public static synchronized void order(Context context, List<String> uris) {
    List<JSONObject> rows = readAll(context);
    Map<String, Integer> rank = new HashMap<>();
    for (int i = 0; i < uris.size(); i++) rank.put(key(uris.get(i)), i);
    List<JSONObject> sorted = new ArrayList<>(rows);
    sorted.sort(Comparator.comparingInt(r -> rank.getOrDefault(key(r.optString("uri")), Integer.MAX_VALUE)));
    save(context, new JSONArray(sorted));
  }
}
