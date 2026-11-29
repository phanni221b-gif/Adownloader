package com.adownloader.app.ui;

import android.app.Activity;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.widget.Toast;
import com.adownloader.app.R;
import java.io.*;

/**
 * Saves an exported diagnostic JSON file straight into the device's Download folder
 * (Download/ADownloader/Diagnostics/) through MediaStore Downloads: no share sheet, no storage
 * permission. The file keeps its exported name; MediaStore gives a new name such as
 * "name (1).json" instead of replacing a file that already exists, and the saved name is read back
 * and shown.
 */
public final class DiagnosticDownloads {
  public static final String FOLDER =
      Environment.DIRECTORY_DOWNLOADS + "/ADownloader/Diagnostics/";

  private DiagnosticDownloads() {}

  public record Saved(Uri uri, String name, String folder) {}

  /** A save failure with a message that says what went wrong. */
  public static final class SaveException extends IOException {
    SaveException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  public static Saved save(Context context, File source) throws SaveException {
    if (source == null || !source.isFile())
      throw new SaveException("저장할 진단 파일을 찾지 못했습니다.", null);
    ContentResolver resolver = context.getContentResolver();
    ContentValues values = new ContentValues();
    values.put(MediaStore.MediaColumns.DISPLAY_NAME, source.getName());
    values.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
    values.put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER);
    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
    Uri uri;
    try {
      uri = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
    } catch (RuntimeException e) {
      throw new SaveException("다운로드 폴더에 파일을 만들지 못했습니다 (" + e.getClass().getSimpleName() + ").", e);
    }
    if (uri == null) throw new SaveException("다운로드 폴더에 파일을 만들지 못했습니다. 저장소가 연결되어 있는지 확인해 주세요.", null);
    try {
      try (InputStream in = new FileInputStream(source);
          OutputStream out = resolver.openOutputStream(uri, "w")) {
        if (out == null) throw new IOException("no output stream");
        byte[] buffer = new byte[8192];
        for (int n; (n = in.read(buffer)) != -1; ) out.write(buffer, 0, n);
      }
      ContentValues done = new ContentValues();
      done.put(MediaStore.MediaColumns.IS_PENDING, 0);
      resolver.update(uri, done, null, null);
    } catch (Exception e) {
      try {
        resolver.delete(uri, null, null);
      } catch (RuntimeException ignored) {
      }
      String detail = String.valueOf(e.getMessage());
      throw new SaveException(
          detail.contains("ENOSPC") || detail.toLowerCase(java.util.Locale.ROOT).contains("no space")
              ? "저장 공간이 부족해 진단 파일을 저장하지 못했습니다."
              : "진단 파일을 쓰는 중 오류가 발생했습니다 (" + e.getClass().getSimpleName() + ").",
          e);
    }
    String name = source.getName(), folder = FOLDER;
    try (Cursor c =
        resolver.query(
            uri,
            new String[] {MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH},
            null,
            null,
            null)) {
      if (c != null && c.moveToFirst()) {
        if (c.getString(0) != null) name = c.getString(0);
        if (c.getString(1) != null) folder = c.getString(1);
      }
    } catch (RuntimeException ignored) {
    }
    return new Saved(uri, name, folder);
  }

  /** Shows where the file was saved, with an action that opens it. Runs on the UI thread. */
  public static void showSaved(Activity activity, Saved saved) {
    if (activity.isFinishing() || activity.isDestroyed()) return;
    UiSheets.action(
        activity,
        R.drawable.ic_settings,
        "진단 파일을 저장했습니다",
        "파일명: " + saved.name() + "\n저장 위치: 내부 저장소/" + saved.folder()
            + "\n\nChatGPT·Claude 등에서 파일 첨부 → 다운로드 폴더에서 바로 고를 수 있습니다.",
        "닫기",
        "파일 열기",
        () -> open(activity, saved.uri()),
        null,
        null);
  }

  static void open(Activity activity, Uri uri) {
    Intent view =
        new Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/json")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    try {
      activity.startActivity(view);
    } catch (ActivityNotFoundException none) {
      try {
        activity.startActivity(
            new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "text/plain")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
      } catch (ActivityNotFoundException alsoNone) {
        Toast.makeText(activity, "JSON 파일을 열 수 있는 앱이 없습니다. 파일은 다운로드 폴더에 저장되어 있습니다.", Toast.LENGTH_LONG)
            .show();
      }
    }
  }

  public static void showFailed(Activity activity, Exception e) {
    if (activity.isFinishing() || activity.isDestroyed()) return;
    String message =
        e instanceof SaveException ? e.getMessage() : "진단 파일을 저장하지 못했습니다 (" + e.getClass().getSimpleName() + ").";
    Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
  }
}
