package com.adownloader.app.batch;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.os.*;
import com.adownloader.app.MainActivity;
import com.adownloader.app.jobs.JobNotifications;

/**
 * Keeps the app alive while the play-while-saving queue works, with the app in the background or
 * the screen off: a foreground service with an ongoing progress notification and a partial wake
 * lock. The work itself stays in {@link PageResolver} (it needs the browser engine of this process);
 * this service only keeps that process running and shows where the queue is.
 */
public final class CaptureService extends Service {
  static final int NOTIFICATION = 6110;
  private static final String CHANNEL = "adownloader_jobs";
  private static volatile String title = "재생 저장 준비 중", text = "";
  private static volatile String sub = "";
  private static volatile int percent = -1, icon = android.R.drawable.stat_sys_download;
  private static volatile boolean running;
  private PowerManager.WakeLock wake;

  /** Shows (and starts, when needed) the queue's progress. Main thread. */
  static void update(Context context, String nowTitle, String nowText, int nowPercent) {
    update(context, nowTitle, nowText, nowPercent, android.R.drawable.stat_sys_download, "");
  }

  /** As above, with the status-bar icon and a short line under the title (what waits next). */
  static void update(Context context, String nowTitle, String nowText, int nowPercent, int nowIcon, String nowSub) {
    icon = nowIcon;
    sub = nowSub == null ? "" : nowSub;
    title = nowTitle;
    text = nowText == null ? "" : nowText;
    percent = nowPercent;
    Context app = context.getApplicationContext();
    if (!running) {
      try {
        app.startForegroundService(new Intent(app, CaptureService.class));
        running = true;
      } catch (RuntimeException notAllowed) {
        // Started again on the next update while the app is in front.
      }
      return;
    }
    try {
      app.getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(app));
    } catch (RuntimeException ignored) {
    }
  }

  /** The queue has nothing left: the notification goes away and the process may sleep again. */
  static void stop(Context context) {
    if (!running) return;
    running = false;
    Context app = context.getApplicationContext();
    app.stopService(new Intent(app, CaptureService.class));
  }

  static Notification notification(Context context) {
    JobNotifications.channel(context);
    Intent open = new Intent(context, MainActivity.class).setAction("OPEN_DOWNLOADS");
    open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    return new Notification.Builder(context, CHANNEL)
        .setSmallIcon(icon)
        .setSubText(sub.isEmpty() ? null : sub)
        .setContentTitle(title)
        .setContentText(text)
        .setOnlyAlertOnce(true)
        .setOngoing(true)
        .setProgress(100, Math.max(0, percent), percent < 0)
        .setContentIntent(
            PendingIntent.getActivity(context, 8, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
        .build();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public void onCreate() {
    super.onCreate();
    startForeground(NOTIFICATION, notification(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Adownloader:capture");
    wake.setReferenceCounted(false);
    wake.acquire(6 * 60 * 60 * 1000L);
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (!running) {
      // Stopped meanwhile.
      stopSelf();
      return START_NOT_STICKY;
    }
    getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(this));
    return START_NOT_STICKY;
  }

  /** Android 15+ limits data sync time; the queue goes on while the app is open. */
  @Override
  public void onTimeout(int startId, int type) {
    running = false;
    stopSelf();
  }

  @Override
  public void onDestroy() {
    running = false;
    if (wake != null && wake.isHeld()) wake.release();
    stopForeground(STOP_FOREGROUND_REMOVE);
    super.onDestroy();
  }
}
