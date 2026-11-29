package com.adownloader.app.ui;

import android.app.Activity;
import android.content.*;
import android.widget.Toast;
import androidx.core.content.FileProvider;
import com.adownloader.app.R;
import com.adownloader.app.diagnostics.FailureJournal;

/** Files leave private cache only after this explicit user action. */
public final class FailureJournalUi {
  private FailureJournalUi() {}

  public static Intent intent(android.content.Context context, java.io.File file) {
    var uri = FileProvider.getUriForFile(context, context.getPackageName() + ".diagnostics", file);
    Intent intent =
        new Intent(Intent.ACTION_SEND)
            .setType("application/json")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    intent.setClipData(ClipData.newRawUri("실패 진단 보고서", uri));
    return intent;
  }

  /**
   * Saves the failure report (the job's, or the latest with job 0) straight into
   * Download/ADownloader/Diagnostics/ and shows its name and folder with an open action.
   */
  public static void download(Activity activity, long job) {
    var journal = FailureJournal.get(activity);
    journal.execute(
        () -> {
          java.io.File file;
          try {
            file = journal.export(job);
          } catch (Exception failed) {
            activity.runOnUiThread(
                () ->
                    Toast.makeText(
                            activity, "진단 보고서를 만들지 못했습니다. 앱 저장 공간을 확인해 주세요.", Toast.LENGTH_LONG)
                        .show());
            return;
          }
          if (file == null) {
            activity.runOnUiThread(
                () -> {
                  if (activity.isFinishing() || activity.isDestroyed()) return;
                  Toast.makeText(activity, "저장된 실패 보고서가 없습니다. 새 실패부터 자동 기록됩니다.", Toast.LENGTH_LONG)
                      .show();
                });
            return;
          }
          try {
            var saved = DiagnosticDownloads.save(activity, file);
            activity.runOnUiThread(() -> DiagnosticDownloads.showSaved(activity, saved));
          } catch (Exception failed) {
            activity.runOnUiThread(() -> DiagnosticDownloads.showFailed(activity, failed));
          }
        });
  }

  public static void clear(Activity activity) {
    UiSheets.action(
        activity,
        R.drawable.ic_settings,
        "진단 기록 모두 삭제",
        "실패 보고서와 내보낸 진단 파일만 삭제합니다. 다운로드 파일과 기록은 유지됩니다.",
        "취소",
        "삭제",
        () -> {
          var journal = FailureJournal.get(activity);
          var finished = journal.clear();
          journal.execute(
              () -> {
                try {
                  finished.get();
                } catch (Exception failed) {
                  activity.runOnUiThread(
                      () ->
                          Toast.makeText(activity, "진단 기록을 삭제하지 못했습니다.", Toast.LENGTH_LONG).show());
                  return;
                }
                activity.runOnUiThread(
                    () -> Toast.makeText(activity, "진단 기록을 삭제했습니다.", Toast.LENGTH_SHORT).show());
              });
        },
        null,
        null);
  }
}
