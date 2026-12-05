package com.adownloader.app.tasks;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.os.*;
import com.adownloader.app.download.TransferControl;

/**
 * Runs queued merges one at a time in a foreground service with a partial wake lock, so a merge
 * keeps going with the screen off or the app in the background. Merges need no network.
 */
public final class MergeService extends Service {
  public static final String ACTION_CANCEL = "com.adownloader.app.MERGE_CANCEL";
  private PowerManager.WakeLock wake;
  private Thread worker;
  private volatile TransferControl current;
  private volatile long currentId = -1;
  private long lastNotified;

  /** Starts the service; false when Android does not allow it now (app in the background). */
  public static boolean start(Context context) {
    try {
      context.startForegroundService(new Intent(context, MergeService.class));
      return true;
    } catch (RuntimeException notAllowed) {
      // ForegroundServiceStartNotAllowedException and similar: a notification lets the user start it.
      return false;
    }
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public void onCreate() {
    super.onCreate();
    Notification notification = TaskNotifications.running(this, -1, "병합 준비 중", 0);
    if (Build.VERSION.SDK_INT >= 35)
      startForeground(TaskNotifications.MERGE_RUNNING, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING);
    else startForeground(TaskNotifications.MERGE_RUNNING, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Adownloader:merge");
    wake.setReferenceCounted(false);
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent != null && ACTION_CANCEL.equals(intent.getAction())) {
      long id = intent.getLongExtra("task", -1);
      TransferControl control = current;
      if (control != null && id == currentId) control.userStop(TransferControl.Stop.CANCEL);
      else if (id > 0) TaskManager.get(this).cancelMerge(id);
    }
    synchronized (this) {
      lastStartId = startId;
      if (worker == null || !worker.isAlive()) {
        worker = new Thread(this::drain, "merge-worker");
        worker.start();
      }
    }
    return START_NOT_STICKY;
  }

  private void drain() {
    TaskManager tasks = TaskManager.get(this);
    tasks.waitReady(30_000);
    try {
      Long id;
      while ((id = tasks.claimMerge()) != null) {
        long task = id;
        TransferControl control = new TransferControl();
        current = control;
        currentId = task;
        // Hours of re-encoding stay bounded by the wake lock's own timeout, renewed per merge.
        wake.acquire(6 * 60 * 60 * 1000L);
        try {
          tasks.runMerge(
              task,
              control,
              (phase, percent) -> {
                long now = SystemClock.elapsedRealtime();
                if (now - lastNotified < 1000 && percent < 100) return;
                lastNotified = now;
                getSystemService(NotificationManager.class)
                    .notify(TaskNotifications.MERGE_RUNNING, TaskNotifications.running(this, task, phase, percent));
              });
        } finally {
          current = null;
          currentId = -1;
          if (wake.isHeld()) wake.release();
        }
      }
    } finally {
      int last;
      synchronized (this) {
        if (worker == Thread.currentThread()) worker = null;
        last = lastStartId;
      }
      // A start that arrived meanwhile has a newer id: the service then stays and drains again.
      new Handler(Looper.getMainLooper())
          .post(
              () -> {
                if (stopSelfResult(last)) stopForeground(STOP_FOREGROUND_REMOVE);
              });
    }
  }

  private int lastStartId;

  /** Android 15+ limits media processing time; the merge stops cleanly and can be restarted. */
  @Override
  public void onTimeout(int startId, int type) {
    TransferControl control = current;
    if (control != null) control.stop(TransferControl.Stop.PAUSE);
  }

  @Override
  public void onDestroy() {
    TransferControl control = current;
    if (control != null) control.stop(TransferControl.Stop.PAUSE);
    if (wake != null && wake.isHeld()) wake.release();
    super.onDestroy();
  }
}
