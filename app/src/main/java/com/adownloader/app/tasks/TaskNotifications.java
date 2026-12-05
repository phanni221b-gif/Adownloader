package com.adownloader.app.tasks;

import android.app.*;
import android.content.*;
import com.adownloader.app.MainActivity;
import com.adownloader.app.jobs.JobNotifications;

/** Notifications for batches and merges, on the existing jobs channel. Never shows addresses. */
public final class TaskNotifications {
  public static final int MERGE_RUNNING = 6100;
  private static final String CHANNEL = "adownloader_jobs";

  private TaskNotifications() {}

  private static PendingIntent downloads(Context context) {
    Intent intent = new Intent(context, MainActivity.class).setAction("OPEN_DOWNLOADS");
    intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    return PendingIntent.getActivity(context, 7, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  static Notification running(Context context, long task, String phase, int percent) {
    JobNotifications.channel(context);
    Notification.Builder b =
        new Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("영상 병합 중")
            .setContentText(phase + (percent > 0 ? " · " + percent + "%" : ""))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, Math.max(0, percent), percent <= 0)
            .setContentIntent(downloads(context));
    if (task > 0) {
      Intent cancel = new Intent(context, MergeService.class).setAction(MergeService.ACTION_CANCEL).putExtra("task", task);
      b.addAction(
          new Notification.Action.Builder(
                  null,
                  "병합 취소",
                  PendingIntent.getService(context, (int) task, cancel, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
              .build());
    }
    return b.build();
  }

  private static void post(Context context, long task, Notification notification) {
    try {
      context.getSystemService(NotificationManager.class).notify("task:" + task, 0, notification);
    } catch (SecurityException noPermission) {
      // Notifications are off; the downloads tab still shows the state.
    }
  }

  public static void clear(Context context, long task) {
    context.getSystemService(NotificationManager.class).cancel("task:" + task, 0);
  }

  static void decision(Context context, TaskStore.Task task) {
    if (task == null) return;
    JobNotifications.channel(context);
    post(
        context,
        task.id,
        new Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("일괄 다운로드 일부 실패 · 병합 보류")
            .setContentText("실패 항목을 재시도하거나 제외하고 병합할지 선택해 주세요.")
            .setAutoCancel(true)
            .setContentIntent(downloads(context))
            .build());
  }

  /** The merge is queued but Android did not allow starting it from the background. */
  static void mergeWaiting(Context context, long task) {
    JobNotifications.channel(context);
    Intent start = new Intent(context, MergeService.class);
    post(
        context,
        task,
        new Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("영상 병합 준비 완료")
            .setContentText("눌러서 병합을 시작합니다.")
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getForegroundService(context, (int) task, start, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
            .build());
  }

  static void mergeDone(Context context, TaskStore.Task task, boolean ok) {
    if (task == null) return;
    JobNotifications.channel(context);
    post(
        context,
        task.id,
        new Notification.Builder(context, CHANNEL)
            .setSmallIcon(ok ? android.R.drawable.stat_sys_download_done : android.R.drawable.stat_sys_warning)
            .setContentTitle(ok ? "영상 병합 완료" : "영상 병합 실패")
            .setContentText(ok ? task.settings.optString("outputName", task.title) : "원본은 그대로입니다. 다운로드 탭에서 확인해 주세요.")
            .setAutoCancel(true)
            .setContentIntent(downloads(context))
            .build());
  }
}
