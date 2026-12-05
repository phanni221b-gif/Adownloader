package com.adownloader.app.ui;

import android.content.*;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.util.*;
import org.json.*;

/**
 * Local videos the user imported into My Videos (for merging alongside downloads). Only a content
 * address with a persisted read permission is kept; the file itself stays where it is.
 */
public final class LibraryImports {
  private static final String PREFS = "library", KEY = "imports";

  private LibraryImports() {}

  static synchronized List<JSONObject> read(Context context) {
    List<JSONObject> out = new ArrayList<>();
    try {
      JSONArray saved = new JSONArray(context.getSharedPreferences(PREFS, 0).getString(KEY, "[]"));
      for (int i = 0; i < saved.length(); i++) {
        JSONObject row = saved.optJSONObject(i);
        if (row == null) continue;
        row.put("available", readable(context, Uri.parse(row.optString("uri"))));
        if (row.optBoolean("available")) out.add(row);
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

  /** Adds picked documents; returns how many were new. */
  static synchronized int add(Context context, List<Uri> uris) {
    int added = 0;
    try {
      JSONArray saved = new JSONArray(context.getSharedPreferences(PREFS, 0).getString(KEY, "[]"));
      Set<String> known = new HashSet<>();
      for (int i = 0; i < saved.length(); i++) known.add(saved.optJSONObject(i).optString("uri"));
      for (Uri uri : uris) {
        if (!known.add(uri.toString())) continue;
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
      context.getSharedPreferences(PREFS, 0).edit().putString(KEY, saved.toString()).apply();
    } catch (JSONException invalid) {
      return added;
    }
    return added;
  }

  static synchronized void remove(Context context, Uri uri) {
    try {
      JSONArray saved = new JSONArray(context.getSharedPreferences(PREFS, 0).getString(KEY, "[]"));
      JSONArray kept = new JSONArray();
      for (int i = 0; i < saved.length(); i++)
        if (!uri.toString().equals(saved.optJSONObject(i).optString("uri"))) kept.put(saved.optJSONObject(i));
      context.getSharedPreferences(PREFS, 0).edit().putString(KEY, kept.toString()).apply();
      try {
        context.getContentResolver().releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
      } catch (SecurityException notHeld) {
      }
    } catch (JSONException ignored) {
    }
  }

  /** Public entry for the activity's picker result. */
  public static int importPicked(Context context, List<Uri> uris) {
    return add(context, uris);
  }
}
