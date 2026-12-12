package com.adownloader.app.tasks;

import android.content.Context;
import android.net.Uri;
import android.os.*;
import com.adownloader.app.MediaCandidate;
import com.adownloader.app.batch.*;
import com.adownloader.app.download.*;
import com.adownloader.app.jobs.*;
import com.adownloader.app.media.MediaIdentity;
import com.adownloader.app.merge.*;
import java.io.File;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/**
 * The common task system that links the two independent modules:
 *
 * <ul>
 *   <li>a <b>batch</b> is a group of ordinary download jobs (one per item, run by the existing
 *       download engine and queue) plus, for multi-page batches, pages still to be resolved;
 *   <li>a <b>merge</b> is a list of local videos joined by {@link MergeEngine} in the stored order.
 * </ul>
 *
 * A batch that should be merged creates a merge task only after every item is downloaded and its
 * file passes an integrity check, in the user's order (never completion order). If anything failed
 * the user decides: retry failed items, merge without them, hold, or cancel.
 */
public final class TaskManager {
  // Batch states.
  public static final String ACTIVE = "ACTIVE",
      PAUSED = "PAUSED",
      NEEDS_DECISION = "NEEDS_DECISION",
      HELD = "HELD",
      MERGING = "MERGING",
      MERGE_FAILED = "MERGE_FAILED",
      COMPLETED = "COMPLETED",
      COMPLETED_WITH_FAILURES = "COMPLETED_WITH_FAILURES",
      CANCELED = "CANCELED";
  // Merge states.
  public static final String QUEUED = "QUEUED",
      RUNNING = "RUNNING",
      FAILED = "FAILED",
      INTERRUPTED = "INTERRUPTED";
  // Batch item states.
  public static final String WAITING = "WAITING",
      CHECKING = "CHECKING",
      I_QUEUED = "QUEUED",
      DOWNLOADING = "DOWNLOADING",
      I_PAUSED = "PAUSED",
      DONE = "COMPLETED",
      I_FAILED = "FAILED",
      BLOCKED = "BLOCKED",
      NO_MEDIA = "NO_MEDIA",
      EXCLUDED = "EXCLUDED",
      I_CANCELED = "CANCELED";

  public enum Decision {
    RETRY_FAILED,
    MERGE_WITHOUT_FAILED,
    HOLD,
    CANCEL
  }

  /** One video for a new batch: a candidate found on the current page, or a page to resolve. */
  public static final class BatchSource {
    public final int number;
    public final String label;
    public final MediaCandidate candidate;
    public final String page;

    public BatchSource(int number, String label, MediaCandidate candidate, String page) {
      this.number = number;
      this.label = label;
      this.candidate = candidate;
      this.page = page;
    }
  }

  public static final class MergeSource {
    public final Uri uri;
    public final String label;
    public final long durationMs;

    public MergeSource(Uri uri, String label, long durationMs) {
      this.uri = uri;
      this.label = label;
      this.durationMs = durationMs;
    }
  }

  /** A page item handed to the page resolver. */
  public static final class PageWork {
    public final long task, item;
    public final String page, label;
    /** Saved by play-while-saving (the page's own player) instead of an ordinary download. */
    public final boolean capture;

    PageWork(long task, long item, String page, String label, boolean capture) {
      this.task = task;
      this.item = item;
      this.page = page;
      this.label = label == null ? "" : label;
      this.capture = capture;
    }
  }

  private static TaskManager instance;

  public static synchronized TaskManager get(Context context) {
    if (instance == null) instance = new TaskManager(context);
    return instance;
  }

  private final Context context;
  public final TaskStore store;
  private final DownloadJobs jobs;
  private final ScheduledExecutorService work =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "tasks");
            t.setDaemon(true);
            return t;
          });
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ConcurrentMap<Long, TransferControl> runningMerges = new ConcurrentHashMap<>();
  private volatile boolean syncPosted;
  private volatile Runnable pageWork;
  private volatile boolean ready;

  private TaskManager(Context context) {
    this.context = context.getApplicationContext();
    store = TaskStore.open(this.context);
    jobs = DownloadJobs.get(this.context);
    DownloadJobStore.observe(this::requestSync);
    // Download recovery (reconcile) runs first; merges then never race its pending-row cleanup.
    jobs.whenReady(
        () ->
            work.execute(
                () -> {
                  reconcile();
                  ready = true;
                  sync();
                  if (hasQueuedMerge()) main.post(() -> MergeService.start(this.context));
                }));
  }

  /** The page resolver (bound to the visible browser) asks to be told when pages are waiting. */
  public void setPageWorkListener(Runnable listener) {
    pageWork = listener;
    if (listener != null) work.execute(() -> notifyPageWork());
  }

  private void notifyPageWork() {
    Runnable listener = pageWork;
    if (listener == null) return;
    for (TaskStore.Task t : store.tasks())
      if (t.kind == TaskStore.Kind.BATCH && ACTIVE.equals(t.state))
        for (TaskStore.Item i : store.items(t.id))
          if (WAITING.equals(i.state)) {
            main.post(listener);
            return;
          }
  }

  public void execute(Runnable task) {
    work.execute(task);
  }

  // ---------------------------------------------------------------- batch

  public interface Created {
    void done(long task, int queued, int duplicates);
  }

  public void createBatch(String title, JSONObject settings, List<BatchSource> sources, Created callback) {
    work.execute(
        () -> {
          long id = -1;
          int queued = 0, duplicates = 0;
          try {
            // One page's videos, or several pages (by address, or collected with their videos).
            Set<String> pagesOfBatch = new HashSet<>();
            boolean capture = settings.optBoolean("capture");
            boolean addressOnly = capture;
            for (BatchSource s : sources) {
              if (s.candidate == null) addressOnly = true;
              pagesOfBatch.add(BatchPlan.pageKey(s.candidate != null ? s.candidate.getPageUrl() : s.page));
            }
            settings.put("kind", !addressOnly && pagesOfBatch.size() <= 1 ? "SINGLE_PAGE" : "MULTI_PAGE");
            id = store.create(TaskStore.Kind.BATCH, title, ACTIVE, settings);
            Set<String> seenMedia = new HashSet<>(), seenPages = new HashSet<>();
            int position = 0;
            for (BatchSource source : sources) {
              // Play-while-saving works per page: a video found on a page is saved from that page.
              BatchSource s =
                  capture && source.candidate != null
                      ? new BatchSource(
                          source.number,
                          source.label,
                          null,
                          source.page != null ? source.page : source.candidate.getPageUrl())
                      : source;
              if (s.candidate != null) {
                String key = MediaIdentity.hash(s.candidate.getIdentityKey());
                if (!seenMedia.add(key)) {
                  duplicates++;
                  continue;
                }
                JSONObject secret =
                    new JSONObject().put("page", s.candidate.getPageUrl()).put("media", s.candidate.getUrl());
                long item =
                    store.addItem(id, position++, s.number, s.label, host(s.candidate.getPageUrl()), "", key, secret, "", I_QUEUED);
                if (link(item, s.candidate)) queued++;
              } else {
                String pageKey = BatchPlan.pageKey(s.page);
                if (pageKey.isEmpty() || !seenPages.add(pageKey)) {
                  duplicates++;
                  continue;
                }
                JSONObject secret = new JSONObject().put("page", s.page).put("origin", "page");
                store.addItem(id, position++, s.number, s.label, host(s.page), MediaIdentity.hash(pageKey), "", secret, "", WAITING);
                queued++;
              }
            }
          } catch (Exception failed) {
            if (id > 0) store.task(id, FAILED, "작업을 만들지 못했습니다", -1, "CREATE_FAILED");
          }
          long created = id;
          int q = queued, d = duplicates;
          sync();
          notifyPageWork();
          main.post(() -> callback.done(created, q, d));
        });
  }

  /** Queues (or reuses) the download job of one item. */
  private boolean link(long item, MediaCandidate candidate) {
    if (candidate.getType() == MediaCandidate.MediaType.PROTECTED) {
      store.item(item, BLOCKED, "DRM", 0, -1, -2);
      return false;
    }
    long job;
    try {
      job = jobs.submitOrReuse(candidate).get(60, TimeUnit.SECONDS);
    } catch (Exception failed) {
      job = -1;
    }
    if (job <= 0) {
      store.item(item, I_FAILED, "ENQUEUE_FAILED", 0, -1, -2);
      return false;
    }
    store.link(item, job);
    store.item(item, I_QUEUED, "", 0, -1, -2);
    return true;
  }

  private static String host(String url) {
    try {
      String h = Uri.parse(url).getHost();
      return h == null ? "" : h;
    } catch (Exception invalid) {
      return "";
    }
  }

  /** The next page to resolve (marked CHECKING), or null. */
  public PageWork nextPage() {
    try {
      return work.submit(
              () -> {
                List<TaskStore.Task> tasks = store.tasks();
                Collections.reverse(tasks); // oldest batch first
                for (TaskStore.Task t : tasks) {
                  if (t.kind != TaskStore.Kind.BATCH || !ACTIVE.equals(t.state)) continue;
                  for (TaskStore.Item i : store.items(t.id))
                    if (WAITING.equals(i.state)) {
                      store.item(i.id, CHECKING, "", 0, -1, -2);
                      return new PageWork(
                          t.id,
                          i.id,
                          store.secret(i.id).optString("page"),
                          i.label.isBlank() ? t.title : i.label,
                          t.settings.optBoolean("capture"));
                    }
                }
                return null;
              })
          .get(30, TimeUnit.SECONDS);
    } catch (Exception unavailable) {
      return null;
    }
  }

  /** The page could not provide a video: classified, and the item stops here. */
  public void pageFailed(long item, String state, String error) {
    work.execute(
        () -> {
          TaskStore.Item current = store.item(item);
          if (current == null || !CHECKING.equals(current.state)) return;
          store.item(item, state, error, 0, -1, -2);
          sync();
        });
  }

  /** The browser closed while this page was being checked: it is checked again later. */
  public void pageInterrupted(long item) {
    work.execute(
        () -> {
          TaskStore.Item current = store.item(item);
          if (current != null
              && (CHECKING.equals(current.state) || (current.job <= 0 && DOWNLOADING.equals(current.state))))
            store.item(item, WAITING, "", 0, 0, -1);
        });
  }

  /** The resolver found the page's video; it becomes an ordinary download job. */
  public void pageResolved(long item, MediaCandidate candidate, int candidatesOnPage) {
    work.execute(
        () -> {
          TaskStore.Item current = store.item(item);
          if (current == null || !CHECKING.equals(current.state)) return;
          String key = MediaIdentity.hash(candidate.getIdentityKey());
          for (TaskStore.Item other : store.items(current.task))
            if (other.id != item && key.equals(other.mediaKey) && !EXCLUDED.equals(other.state)) {
              store.item(item, EXCLUDED, "DUPLICATE_MEDIA", 0, -1, -2);
              sync();
              return;
            }
          try {
            JSONObject secret = store.secret(item);
            secret.put("media", candidate.getUrl()).put("candidatesOnPage", candidatesOnPage);
            store.secret(item, secret);
          } catch (Exception ignored) {
            // The page address is still known; only the media address is not kept.
          }
          store.mediaKey(item, key);
          link(item, candidate);
          sync();
        });
  }

  // ---------------------------------------------------------------- play-while-saving

  /** Items of capture batches the user canceled while their page was being saved. */
  private final Set<Long> canceledCaptures = ConcurrentHashMap.newKeySet();

  /**
   * A play-while-saving entry in the downloads tab: a one-page capture batch. {@code queued} waits
   * for the save queue (hidden page, one at a time); otherwise it is the capture running now on the
   * visible tab. The callback gets the item id (or -1).
   */
  public void createCapture(String title, String page, boolean queued, java.util.function.LongConsumer callback) {
    work.execute(
        () -> {
          long item = -1;
          try {
            JSONObject settings =
                new JSONObject()
                    .put("capture", true)
                    .put("manual", !queued)
                    .put("save", BatchPlan.Save.EACH.name())
                    .put("kind", "SINGLE_PAGE");
            long id = store.create(TaskStore.Kind.BATCH, title == null || title.isBlank() ? host(page) : title, ACTIVE, settings);
            String pageKey = BatchPlan.pageKey(page);
            JSONObject secret = new JSONObject().put("page", page).put("origin", "page");
            item =
                store.addItem(
                    id, 0, 1, title == null ? "" : title, host(page), MediaIdentity.hash(pageKey), "", secret, "",
                    queued ? WAITING : DOWNLOADING);
          } catch (Exception failed) {
            item = -1;
          }
          sync();
          if (queued) notifyPageWork();
          long result = item;
          if (callback != null) main.post(() -> callback.accept(result));
        });
  }

  /** Progress of a running capture (bytes received so far, percent of the video's length). */
  public void captureProgress(long item, int percent, long bytes) {
    captureProgress(item, percent, bytes, -1, 0);
  }

  /** As above, with the video's length and picture height once the player knows them. */
  public void captureProgress(long item, int percent, long bytes, long durationMs, int height) {
    work.execute(
        () -> {
          TaskStore.Item current = store.item(item);
          if (current == null || !(CHECKING.equals(current.state) || DOWNLOADING.equals(current.state))) return;
          if (durationMs > 0 && Math.abs(current.durationMs - durationMs) > 1000) store.duration(item, durationMs);
          if (height > 0)
            try {
              JSONObject secret = store.secret(item);
              if (secret.optInt("height") != height) store.secret(item, secret.put("height", height));
            } catch (Exception ignored) {
            }
          store.item(item, DOWNLOADING, "", Math.max(0, Math.min(99, percent)), bytes, -1);
          requestSync();
        });
  }

  /** The capture became a saved file; {@code report} is kept for the diagnostic file. */
  public void captureDone(long item, String uri, long bytes, String note, JSONObject report) {
    work.execute(
        () -> {
          canceledCaptures.remove(item);
          TaskStore.Item current = store.item(item);
          if (current == null || !(CHECKING.equals(current.state) || DOWNLOADING.equals(current.state))) return;
          keepReport(item, report);
          store.item(item, DONE, note == null ? "" : note, 100, bytes, bytes);
          store.itemUri(item, uri, -1);
          // A complete copy replaces an earlier incomplete file of the same page: only now is it removed.
          try {
            JSONObject secret = store.secret(item);
            String old = secret.optString("replaces");
            if (!old.isEmpty()) {
              if (!old.equals(uri)) context.getContentResolver().delete(Uri.parse(old), null, null);
              secret.remove("replaces");
              store.secret(item, secret);
            }
          } catch (Exception kept) {
            // The old file stays; nothing is lost.
          }
          sync();
        });
  }

  /** The capture could not be saved; the item stops with {@code state} and the reason code. */
  public void captureFailed(long item, String state, String error) {
    captureFailed(item, state, error, null);
  }

  /** As above, keeping the capture's report for the diagnostic file. */
  public void captureFailed(long item, String state, String error, JSONObject report) {
    work.execute(
        () -> {
          canceledCaptures.remove(item);
          TaskStore.Item current = store.item(item);
          if (current == null || !(CHECKING.equals(current.state) || DOWNLOADING.equals(current.state))) return;
          keepReport(item, report);
          store.item(item, state, error, -1, -1, -2);
          sync();
        });
  }

  /**
   * The capture missed part of the video: the page is saved again from the start, at most twice;
   * after that the item fails as incomplete (nothing incomplete is ever marked saved).
   */
  public void captureIncomplete(long item, JSONObject report) {
    work.execute(
        () -> {
          canceledCaptures.remove(item);
          TaskStore.Item current = store.item(item);
          if (current == null || !(CHECKING.equals(current.state) || DOWNLOADING.equals(current.state))) return;
          keepReport(item, report);
          int attempts = 0;
          try {
            JSONObject secret = store.secret(item);
            attempts = secret.optInt("incomplete") + 1;
            store.secret(item, secret.put("incomplete", attempts));
          } catch (Exception ignored) {
          }
          if (attempts <= 2) store.item(item, WAITING, "", 0, 0, -1);
          else store.item(item, I_FAILED, "CAPTURE_INCOMPLETE", -1, -1, -2);
          sync();
          if (attempts <= 2) notifyPageWork();
        });
  }

  /**
   * A saved capture turned out incomplete: its page is saved again from the start. The old file is
   * kept until the new one is saved complete (then removed), so a failed retry loses nothing.
   */
  public void captureRedo(long item) {
    work.execute(
        () -> {
          TaskStore.Item current = store.item(item);
          if (current == null || !DONE.equals(current.state) || current.uri.isEmpty()) return;
          try {
            JSONObject secret = store.secret(item);
            secret.put("replaces", current.uri).remove("incomplete");
            store.secret(item, secret);
          } catch (Exception unreadable) {
            return;
          }
          store.itemUri(item, "", -1);
          store.item(item, WAITING, "", 0, 0, -1);
          store.task(current.task, ACTIVE, null, -1, "");
          sync();
          notifyPageWork();
        });
  }

  /**
   * Deletes duplicate saved captures the person confirmed: the file, then its record (a one-page
   * task goes away, an item of a larger batch is marked canceled). {@code done} gets
   * {deleted, failed} on the work thread.
   */
  public void removeDuplicates(List<Retitle> duplicates, java.util.function.Consumer<int[]> done) {
    work.execute(
        () -> {
          int deleted = 0, failed = 0;
          for (Retitle r : duplicates) {
            TaskStore.Item item = store.item(r.item);
            if (item == null || !r.uri.equals(item.uri)) {
              failed++;
              continue;
            }
            boolean gone;
            try {
              gone =
                  context.getContentResolver().delete(android.net.Uri.parse(r.uri), null, null) > 0;
            } catch (RuntimeException refused) {
              gone = false;
            }
            if (!gone) {
              failed++;
              continue;
            }
            deleted++;
            if (store.items(item.task).size() <= 1) store.delete(item.task);
            else {
              store.itemUri(item.id, "", -1);
              store.item(item.id, I_CANCELED, "DUPLICATE_REMOVED", -1, -1, -1);
            }
          }
          sync();
          done.accept(new int[] {deleted, failed});
        });
  }

  private void keepReport(long item, JSONObject report) {
    if (report == null) return;
    try {
      JSONObject secret = store.secret(item);
      secret.put("captureReport", report);
      store.secret(item, secret);
    } catch (Exception ignored) {
      // Only the diagnostic file loses it.
    }
  }

  /** The page's own title (the post title) became known: the entry and its file are named after it. */
  public void captureTitle(long item, String title) {
    if (title == null || title.isBlank()) return;
    work.execute(
        () -> {
          TaskStore.Item current = store.item(item);
          if (current == null) return;
          TaskStore.Task task = store.task(current.task);
          if (task == null || !task.settings.optBoolean("capture")) return;
          boolean single = store.items(current.task).size() == 1;
          // A one-page entry is named after its page; in a batch only the item is.
          store.rename(single ? current.task : -1, item, title);
        });
  }

  /** A saved play-while-saving file and the page it came from (for naming it after the post). */
  public static final class Retitle {
    public final long item;
    public final String page, uri;

    Retitle(long item, String page, String uri) {
      this.item = item;
      this.page = page;
      this.uri = uri;
    }
  }

  /** Every saved play-while-saving file still listed, with its page (work thread or any thread). */
  public List<Retitle> retitleTargets() {
    List<Retitle> out = new ArrayList<>();
    for (TaskStore.Task t : store.tasks()) {
      if (t.kind != TaskStore.Kind.BATCH || !t.settings.optBoolean("capture")) continue;
      for (TaskStore.Item i : store.items(t.id)) {
        if (!DONE.equals(i.state) || i.uri.isEmpty()) continue;
        String page = store.secret(i.id).optString("page");
        if (!page.isEmpty()) out.add(new Retitle(i.id, page, i.uri));
      }
    }
    Collections.reverse(out); // oldest first
    return out;
  }

  /** True once the user canceled this capture item: its capture should stop without saving. */
  public boolean captureCanceled(long item) {
    return canceledCaptures.contains(item);
  }

  public void requestSync() {
    if (syncPosted) return;
    syncPosted = true;
    work.schedule(
        () -> {
          syncPosted = false;
          sync();
        },
        300,
        TimeUnit.MILLISECONDS);
  }

  /** Mirrors job states into batch items and moves each batch on when all its items are done. */
  void sync() {
    if (!ready) return;
    for (TaskStore.Task task : store.tasks()) {
      if (task.kind != TaskStore.Kind.BATCH || CANCELED.equals(task.state)) continue;
      List<TaskStore.Item> items = store.items(task.id);
      for (TaskStore.Item item : items) mirror(item);
      dropSameContent(task, store.items(task.id));
      items = store.items(task.id);
      int total = 0, done = 0, failed = 0, active = 0, percentSum = 0;
      for (TaskStore.Item i : items) {
        if (EXCLUDED.equals(i.state)) continue;
        total++;
        if (DONE.equals(i.state)) {
          done++;
          percentSum += 100;
        } else if (failedState(i.state)) failed++;
        else {
          active++;
          percentSum += i.percent;
        }
      }
      int percent = total == 0 ? 0 : percentSum / total;
      String phase = "완료 " + done + " / " + total + (failed > 0 ? " · 실패 " + failed : "");
      String state = task.state;
      boolean merges = BatchPlan.Save.valueOf(task.settings.optString("save", "EACH")).merges();
      if (ACTIVE.equals(state) && active == 0 && total > 0) {
        if (merges) {
          if (failed == 0) {
            startBatchMerge(task.id);
            continue;
          }
          state = NEEDS_DECISION;
          TaskNotifications.decision(context, task);
        } else state = failed == 0 ? COMPLETED : COMPLETED_WITH_FAILURES;
      }
      if (ACTIVE.equals(state) && total == 0) state = COMPLETED_WITH_FAILURES;
      store.task(task.id, state, MERGING.equals(state) ? null : phase, percent, null);
      store.report(task.id, TaskDiagnostics.batch(task, items));
    }
  }

  /**
   * The same video can sit behind different addresses on different pages (a clip every page plays,
   * an address carrying a per-page value), so finished items are also compared by content: a file
   * byte-identical to another finished item's is excluded (the content is kept once) and never
   * merged twice. With "merged only" its file, a copy of the kept one, is removed.
   */
  private void dropSameContent(TaskStore.Task task, List<TaskStore.Item> items) {
    // Finished items by file size; only items of exactly the same size are compared further.
    Map<String, List<TaskStore.Item>> bySize = new HashMap<>();
    boolean mergedOnly = "MERGED".equals(task.settings.optString("save"));
    for (TaskStore.Item i : items) {
      if (!DONE.equals(i.state) || i.uri.isEmpty()) continue;
      String print = ContentPrint.quick(context, i, store);
      if (print == null) continue;
      List<TaskStore.Item> same = bySize.computeIfAbsent(print.substring(0, print.indexOf(':')), k -> new ArrayList<>());
      boolean copy = false;
      for (TaskStore.Item kept : same) {
        // Same bytes (sampled, then confirmed on the whole file) ...
        if (print.equals(ContentPrint.quick(context, kept, store))) {
          String whole = ContentPrint.full(context, kept, store);
          if (whole != null && whole.equals(ContentPrint.full(context, i, store))) copy = true;
        }
        // ... or the same encoded video and sound in a container that differs (a creation time).
        if (!copy) {
          String media = ContentPrint.media(context, kept, store);
          if (media != null && media.equals(ContentPrint.media(context, i, store))) copy = true;
        }
        if (copy) break;
      }
      if (!copy) {
        same.add(i);
        continue;
      }
      store.item(i.id, EXCLUDED, "DUPLICATE_CONTENT", 100, -1, -2);
      if (mergedOnly)
        try {
          context.getContentResolver().delete(Uri.parse(i.uri), null, null);
          store.itemUri(i.id, "", -1);
        } catch (RuntimeException kept_) {
          // Left in place; it is excluded either way.
        }
    }
  }

  static boolean failedState(String state) {
    return I_FAILED.equals(state) || BLOCKED.equals(state) || NO_MEDIA.equals(state) || I_CANCELED.equals(state);
  }

  /** Copies one job's state into its item; a server refusal is classified and its job stopped. */
  private void mirror(TaskStore.Item item) {
    if (item.job <= 0) return;
    if (DONE.equals(item.state) || EXCLUDED.equals(item.state) || BLOCKED.equals(item.state)) return;
    DownloadJobStore.Job job = jobs.store.get(item.job);
    if (job == null) {
      store.item(item.id, I_FAILED, "JOB_REMOVED", 0, -1, -2);
      return;
    }
    switch (job.state) {
      case QUEUED:
        store.item(item.id, I_QUEUED, "", job.percent, job.bytes, job.total);
        break;
      case PREPARING:
      case DOWNLOADING:
      case FINALIZING:
        store.item(item.id, DOWNLOADING, "", job.percent, job.bytes, job.total);
        break;
      case PAUSED:
        store.item(item.id, I_PAUSED, job.error, job.percent, job.bytes, job.total);
        break;
      case COMPLETED:
        store.item(item.id, DONE, "", 100, job.bytes, job.total);
        store.itemUri(item.id, job.uri, -1);
        break;
      case CANCELED:
        store.item(item.id, I_CANCELED, "", job.percent, job.bytes, job.total);
        break;
      case NEEDS_REFRESH:
        if (job.error.equals("AUTH") || job.error.equals("ACCESS_BLOCKED")) {
          // The server refused this media: a separate category, and the job is stopped.
          store.item(item.id, BLOCKED, "MEDIA_" + job.error, job.percent, job.bytes, job.total);
          jobs.action(job.id, "CANCEL", null);
        } else store.item(item.id, I_FAILED, job.error.isEmpty() ? "EXPIRED_URL" : job.error, job.percent, job.bytes, job.total);
        break;
      case FAILED:
        boolean protectedMedia = job.error.equals("DRM") || job.error.equals("ENCRYPTION_UNSUPPORTED");
        store.item(item.id, protectedMedia ? BLOCKED : I_FAILED, job.error, job.percent, job.bytes, job.total);
        break;
    }
  }

  public void pause(long task) {
    work.execute(
        () -> {
          if (!store.transition(task, ACTIVE, PAUSED)) return;
          for (TaskStore.Item i : store.items(task))
            if (i.job > 0 && (I_QUEUED.equals(i.state) || DOWNLOADING.equals(i.state))) jobs.action(i.job, "PAUSE", null);
          requestSync();
        });
  }

  public void resume(long task) {
    work.execute(
        () -> {
          TaskStore.Task t = store.task(task);
          if (t == null || !(PAUSED.equals(t.state) || HELD.equals(t.state))) return;
          store.task(task, ACTIVE, null, -1, "");
          for (TaskStore.Item i : store.items(task))
            if (i.job > 0 && I_PAUSED.equals(i.state)) jobs.action(i.job, "RESUME", null);
          notifyPageWork();
          requestSync();
        });
  }

  /** Retries failed items (all of them when {@code only} is null). Server refusals are not retried. */
  public void retry(long task, Set<Long> only) {
    work.execute(
        () -> {
          TaskStore.Task t = store.task(task);
          if (t == null || CANCELED.equals(t.state)) return;
          boolean any = false;
          for (TaskStore.Item i : store.items(task)) {
            if (only != null && !only.contains(i.id)) continue;
            if (!(I_FAILED.equals(i.state) || NO_MEDIA.equals(i.state) || I_CANCELED.equals(i.state))) continue;
            boolean page = "page".equals(store.secret(i.id).optString("origin"));
            DownloadJobStore.Job job = i.job > 0 ? jobs.store.get(i.job) : null;
            if (job != null && job.state == DownloadJobStore.State.FAILED && !page) {
              jobs.action(i.job, "RETRY", null);
              store.item(i.id, I_QUEUED, "", 0, -1, -2);
            } else if (page) {
              // A page item is resolved again: its address may have changed (expired link).
              if (job != null && job.state != DownloadJobStore.State.COMPLETED) jobs.action(i.job, "CANCEL", null);
              store.link(i.id, 0);
              store.item(i.id, WAITING, "", 0, 0, -1);
              try {
                // A retried capture gets its full number of attempts again.
                JSONObject secret = store.secret(i.id);
                if (secret.has("incomplete")) {
                  secret.remove("incomplete");
                  store.secret(i.id, secret);
                }
              } catch (Exception ignored) {
              }
            } else continue;
            any = true;
          }
          if (any) {
            store.task(task, ACTIVE, null, -1, "");
            notifyPageWork();
          }
          requestSync();
        });
  }

  public void cancel(long task) {
    work.execute(
        () -> {
          TaskStore.Task t = store.task(task);
          if (t == null) return;
          if (t.kind == TaskStore.Kind.MERGE) {
            cancelMerge(task);
            return;
          }
          store.task(task, CANCELED, "취소됨", -1, "");
          for (TaskStore.Item i : store.items(task)) {
            if (DONE.equals(i.state) || EXCLUDED.equals(i.state) || failedState(i.state)) continue;
            if (i.job > 0) jobs.action(i.job, "CANCEL", null);
            else if (t.settings.optBoolean("capture")) canceledCaptures.add(i.id);
            store.item(i.id, I_CANCELED, "", -1, -1, -2);
          }
          for (TaskStore.Task child : store.tasks())
            if (child.parent == task && child.kind == TaskStore.Kind.MERGE) cancelMerge(child.id);
          TaskNotifications.clear(context, task);
        });
  }

  public void decide(long task, Decision decision) {
    switch (decision) {
      case RETRY_FAILED:
        retry(task, null);
        break;
      case CANCEL:
        cancel(task);
        break;
      case HOLD:
        work.execute(
            () -> {
              TaskStore.Task t = store.task(task);
              if (t != null && NEEDS_DECISION.equals(t.state)) store.task(task, HELD, "병합 보류", -1, null);
              TaskNotifications.clear(context, task);
            });
        break;
      case MERGE_WITHOUT_FAILED:
        work.execute(
            () -> {
              TaskStore.Task t = store.task(task);
              if (t == null || !(NEEDS_DECISION.equals(t.state) || HELD.equals(t.state) || MERGE_FAILED.equals(t.state))) return;
              for (TaskStore.Item i : store.items(task))
                if (failedState(i.state)) store.item(i.id, EXCLUDED, i.state + (i.error.isEmpty() ? "" : ":" + i.error), -1, -1, -2);
              TaskNotifications.clear(context, task);
              startBatchMerge(task);
            });
        break;
    }
  }

  /** Runs on the work thread: integrity check of every part, then one merge in the user's order. */
  private void startBatchMerge(long task) {
    TaskStore.Task t = store.task(task);
    if (t == null) return;
    List<MergeSource> sources = new ArrayList<>();
    boolean damaged = false;
    for (TaskStore.Item i : store.items(task)) {
      if (!DONE.equals(i.state)) continue;
      Uri uri = Uri.parse(i.uri);
      try (ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "r")) {
        if (fd == null) throw new java.io.IOException("missing");
        PostProcessor.Inspection inspection = PostProcessor.inspect(fd.getFileDescriptor(), 0, true, false);
        sources.add(new MergeSource(uri, i.label, inspection.durationUs / 1000));
      } catch (Exception broken) {
        store.item(i.id, I_FAILED, "INTEGRITY_CHECK_FAILED", -1, -1, -2);
        damaged = true;
      }
    }
    if (damaged) {
      store.task(task, NEEDS_DECISION, null, -1, "INTEGRITY_CHECK_FAILED");
      TaskNotifications.decision(context, store.task(task));
      requestSync();
      return;
    }
    if (sources.size() < 2) {
      store.task(task, sources.isEmpty() ? COMPLETED_WITH_FAILURES : COMPLETED, "병합할 영상이 2개 미만입니다", 100, "MERGE_NEEDS_TWO");
      return;
    }
    try {
      JSONObject s = t.settings;
      BatchPlan.Save save = BatchPlan.Save.valueOf(s.optString("save", "BOTH"));
      JSONObject settings =
          new JSONObject()
              .put("mode", s.optString("mergeMode", MergePlanner.Mode.AUTO.name()))
              // Named after the first video that goes into it (the first in the chosen order).
              .put("name", s.optString("mergeName", sources.get(0).label.isBlank() ? t.title : sources.get(0).label))
              .put("relativePath", s.optString("relativePath", "Movies/Adownloader/"))
              // "Merged only": the parts are removed, but only after the merged file is verified.
              .put("deleteSources", save == BatchPlan.Save.MERGED);
      long merge = createMergeNow(t.title + " (병합)", sources, settings, task);
      store.task(task, MERGING, "병합 대기 중", -1, "");
      if (merge <= 0) store.task(task, MERGE_FAILED, "병합 작업을 만들지 못했습니다", -1, "MERGE_CREATE_FAILED");
    } catch (Exception failed) {
      store.task(task, MERGE_FAILED, "병합 작업을 만들지 못했습니다", -1, "MERGE_CREATE_FAILED");
    }
  }

  /** States the list cleanup leaves alone: work that is still going on or waiting to go on. */
  private boolean busy(TaskStore.Task t) {
    return runningMerges.containsKey(t.id)
        || ACTIVE.equals(t.state)
        || PAUSED.equals(t.state)
        || HELD.equals(t.state)
        || MERGING.equals(t.state)
        || QUEUED.equals(t.state)
        || RUNNING.equals(t.state);
  }

  private static boolean finishedAs(TaskStore.Task t, boolean failures) {
    if (!failures) return COMPLETED.equals(t.state);
    return FAILED.equals(t.state)
        || MERGE_FAILED.equals(t.state)
        || CANCELED.equals(t.state)
        || INTERRUPTED.equals(t.state)
        || NEEDS_DECISION.equals(t.state)
        || COMPLETED_WITH_FAILURES.equals(t.state);
  }

  /**
   * Batch and merge tasks the list cleanup removes: the completed ones, or (with {@code failures})
   * the failed, canceled, interrupted and partly failed ones, with the merge tasks of a removed
   * batch. Running or waiting work is never included.
   */
  public List<TaskStore.Task> clearable(boolean failures) {
    List<TaskStore.Task> all = store.tasks();
    Set<Long> picked = new LinkedHashSet<>();
    for (TaskStore.Task t : all) if (!busy(t) && finishedAs(t, failures)) picked.add(t.id);
    // A batch with a merge still running or waiting stays. Decide that before taking any merge
    // task along with its batch, so none is taken with a batch that then stays.
    for (TaskStore.Task t : all) if (t.parent > 0 && busy(t)) picked.remove(t.parent);
    for (TaskStore.Task t : all) if (t.parent > 0 && picked.contains(t.parent)) picked.add(t.id);
    List<TaskStore.Task> out = new ArrayList<>();
    for (TaskStore.Task t : all) if (picked.contains(t.id)) out.add(t);
    return out;
  }

  /**
   * Removes {@link #clearable} tasks from the list, and the download records of their batch items
   * (saved videos and merge results stay; unfinished temporary data of failed items is deleted).
   */
  public void clearFinished(boolean failures, java.util.function.IntConsumer done) {
    work.execute(
        () -> {
          List<TaskStore.Task> targets = clearable(failures);
          Set<Long> memberJobs = new HashSet<>();
          for (TaskStore.Task t : targets)
            if (t.kind == TaskStore.Kind.BATCH)
              for (TaskStore.Item i : store.items(t.id)) if (i.job > 0) memberJobs.add(i.job);
          int removed = 0;
          for (TaskStore.Task t : targets) {
            if (runningMerges.containsKey(t.id)) continue;
            store.delete(t.id);
            TaskNotifications.clear(context, t.id);
            removed++;
          }
          if (!memberJobs.isEmpty()) jobs.clearRecords(memberJobs);
          int count = removed;
          if (done != null) main.post(() -> done.accept(count));
        });
  }

  public void delete(long task) {
    work.execute(
        () -> {
          TaskStore.Task t = store.task(task);
          if (t == null || runningMerges.containsKey(task)) return;
          if (t.kind == TaskStore.Kind.BATCH && (ACTIVE.equals(t.state) || MERGING.equals(t.state))) return;
          store.delete(task);
          TaskNotifications.clear(context, task);
        });
  }

  // ---------------------------------------------------------------- merge

  public void createMerge(String title, List<MergeSource> sources, JSONObject settings, java.util.function.LongConsumer callback) {
    work.execute(
        () -> {
          long id = -1;
          try {
            id = createMergeNow(title, sources, settings, 0);
          } catch (Exception failed) {
            id = -1;
          }
          long result = id;
          main.post(() -> callback.accept(result));
        });
  }

  private long createMergeNow(String title, List<MergeSource> sources, JSONObject settings, long parent) throws Exception {
    long id = store.create(TaskStore.Kind.MERGE, title, QUEUED, settings);
    if (parent > 0) store.parent(id, parent);
    for (int i = 0; i < sources.size(); i++) {
      MergeSource s = sources.get(i);
      long item = store.addItem(id, i, i + 1, s.label, "", "", "", null, s.uri.toString(), "READY");
      if (s.durationMs > 0) store.itemUri(item, s.uri.toString(), s.durationMs);
    }
    store.task(id, QUEUED, "병합 대기 중", 0, "");
    main.post(
        () -> {
          if (!MergeService.start(context)) TaskNotifications.mergeWaiting(context, id);
        });
    return id;
  }

  boolean hasQueuedMerge() {
    for (TaskStore.Task t : store.tasks()) if (t.kind == TaskStore.Kind.MERGE && QUEUED.equals(t.state)) return true;
    return false;
  }

  /** Called by MergeService: the oldest queued merge, now RUNNING; null when none. */
  public Long claimMerge() {
    if (!ready) return null;
    List<TaskStore.Task> tasks = store.tasks();
    Collections.reverse(tasks);
    for (TaskStore.Task t : tasks)
      if (t.kind == TaskStore.Kind.MERGE && QUEUED.equals(t.state) && store.transition(t.id, QUEUED, RUNNING))
        return t.id;
    return null;
  }

  public boolean waitReady(long millis) {
    long until = SystemClock.elapsedRealtime() + millis;
    while (!ready && SystemClock.elapsedRealtime() < until) SystemClock.sleep(100);
    return ready;
  }

  public interface MergeProgress {
    void update(String phase, int percent);
  }

  /** Runs one claimed merge on the caller's thread (MergeService's worker). */
  public void runMerge(long id, TransferControl control, MergeProgress progress) {
    runningMerges.put(id, control);
    TaskStore.Task task = store.task(id);
    MergeEngine engine = new MergeEngine(context);
    long started = System.currentTimeMillis();
    try {
      if (task == null) return;
      JSONObject s = task.settings;
      MergeEngine.Request request = new MergeEngine.Request();
      for (TaskStore.Item i : store.items(id)) request.inputs.add(Uri.parse(i.uri));
      request.mode = MergePlanner.Mode.valueOf(s.optString("mode", "AUTO"));
      request.fileName = s.optString("name", task.title);
      request.destination =
          s.has("tree")
              ? MergeEngine.Destination.tree(Uri.parse(s.optString("tree")))
              : MergeEngine.Destination.mediaStore(s.optString("relativePath", "Movies/Adownloader/"));
      request.deleteSources = s.optBoolean("deleteSources");
      request.workDirectory = workDirectory(id);
      MergeEngine.Result result =
          engine.run(
              request,
              new MergeEngine.Listener() {
                public void stage(MergeException.Stage stage, String phase, int percent) {
                  store.task(id, null, phase, percent, null);
                  progress.update(phase, percent);
                }

                public void created(Uri output) {
                  try {
                    JSONObject now = store.task(id).settings;
                    store.settings(id, now.put("pendingOutput", output.toString()));
                  } catch (Exception ignored) {
                  }
                }
              },
              control);
      JSONObject now = store.task(id).settings;
      now.remove("pendingOutput");
      now.put("output", result.output.toString())
          .put("outputName", result.name)
          .put("outputBytes", result.bytes)
          .put("outputDurationMs", result.durationMs)
          .put("method", result.method.name())
          .put("deletedSources", result.deletedSources)
          .put("keptSources", result.keptSources);
      store.settings(id, now);
      boolean fellBack = engine.report.optJSONObject("fallback") != null;
      store.task(
          id,
          COMPLETED,
          "완료 · "
              + (result.method == MergePlanner.Method.STREAM_COPY
                  ? "무손실 병합"
                  : result.method == MergePlanner.Method.JOIN
                      ? (fellBack ? "재인코딩 실패로 단순 이어붙이기" : "단순 이어붙이기")
                      : "호환성 병합"),
          100,
          "");
      finishParent(task, true, "");
      TaskNotifications.mergeDone(context, store.task(id), true);
    } catch (TransferControl.Stopped stopped) {
      boolean cancel = stopped.reason == TransferControl.Stop.CANCEL;
      store.task(id, cancel ? CANCELED : INTERRUPTED, cancel ? "취소됨 · 원본은 그대로입니다" : "중단됨 · 다시 시작할 수 있습니다", -1, cancel ? "" : "INTERRUPTED");
      if (cancel) finishParent(task, false, "MERGE_CANCELED");
    } catch (Exception failure) {
      String code = failure instanceof MergeException ? ((MergeException) failure).code : "UNEXPECTED";
      store.task(id, FAILED, "실패 · 원본은 그대로입니다", -1, code);
      finishParent(task, false, code);
      TaskNotifications.mergeDone(context, store.task(id), false);
    } finally {
      runningMerges.remove(id);
      deleteRecursively(workDirectory(id));
      try {
        JSONObject report = TaskDiagnostics.merge(store.task(id), engine.report);
        report.put("totalMs", System.currentTimeMillis() - started);
        store.report(id, report);
      } catch (Exception ignored) {
      }
    }
  }

  private void finishParent(TaskStore.Task merge, boolean ok, String code) {
    if (merge == null || merge.parent <= 0) return;
    TaskStore.Task parent = store.task(merge.parent);
    if (parent == null || CANCELED.equals(parent.state)) return;
    store.task(parent.id, ok ? COMPLETED : MERGE_FAILED, ok ? "병합 완료" : "병합 실패", ok ? 100 : -1, code);
  }

  public void cancelMerge(long id) {
    TransferControl control = runningMerges.get(id);
    if (control != null) control.userStop(TransferControl.Stop.CANCEL);
    else
      work.execute(
          () -> {
            TaskStore.Task t = store.task(id);
            if (t != null && (QUEUED.equals(t.state) || INTERRUPTED.equals(t.state))) {
              store.task(id, CANCELED, "취소됨 · 원본은 그대로입니다", -1, "");
              finishParent(t, false, "MERGE_CANCELED");
            }
          });
  }

  /** A failed, interrupted or canceled merge starts again from the beginning (originals intact). */
  public void restartMerge(long id) {
    work.execute(
        () -> {
          TaskStore.Task t = store.task(id);
          if (t == null || t.kind != TaskStore.Kind.MERGE) return;
          if (!(FAILED.equals(t.state) || INTERRUPTED.equals(t.state) || CANCELED.equals(t.state))) return;
          store.task(id, QUEUED, "병합 대기 중", 0, "");
          if (t.parent > 0) store.task(t.parent, MERGING, "병합 대기 중", -1, "");
          main.post(
              () -> {
                if (!MergeService.start(context)) TaskNotifications.mergeWaiting(context, id);
              });
        });
  }

  /** Resumes queued merges from the foreground (Android allows starting the service there). */
  public void resumeFromForeground() {
    work.execute(
        () -> {
          if (ready && hasQueuedMerge()) main.post(() -> MergeService.start(context));
          notifyPageWork();
        });
  }

  File workDirectory(long id) {
    return new File(context.getFilesDir(), "merge-work/" + id);
  }

  private static void deleteRecursively(File file) {
    File[] children = file.listFiles();
    if (children != null) for (File c : children) deleteRecursively(c);
    if (file.exists() && !file.delete()) file.deleteOnExit();
  }

  /**
   * After a restart: a merge that was running when the process died is marked INTERRUPTED, its
   * unpublished output and temporary files are removed (originals are never touched); pages that
   * were being checked are checked again.
   */
  void reconcile() {
    for (TaskStore.Task t : store.tasks()) {
      if (t.kind == TaskStore.Kind.MERGE && RUNNING.equals(t.state) && !runningMerges.containsKey(t.id)) {
        String pending = t.settings.optString("pendingOutput");
        if (!pending.isEmpty())
          try {
            Uri uri = Uri.parse(pending);
            if (android.provider.MediaStore.AUTHORITY.equals(uri.getAuthority()))
              context.getContentResolver().delete(uri, android.provider.MediaStore.MediaColumns.IS_PENDING + "=1", null);
            else android.provider.DocumentsContract.deleteDocument(context.getContentResolver(), uri);
          } catch (Exception ignored) {
          }
        t.settings.remove("pendingOutput");
        store.settings(t.id, t.settings);
        store.task(t.id, INTERRUPTED, "앱이 종료되어 중단됨 · 원본은 그대로입니다", -1, "PROCESS_ENDED");
        if (t.parent > 0) store.task(t.parent, MERGE_FAILED, "병합 중단", -1, "PROCESS_ENDED");
        deleteRecursively(workDirectory(t.id));
      }
      if (t.kind == TaskStore.Kind.BATCH)
        for (TaskStore.Item i : store.items(t.id)) {
          if (CHECKING.equals(i.state)) store.item(i.id, WAITING, "", 0, -1, -2);
          // A capture cannot continue where it stopped (its data was in the app's cache): the page
          // goes back to the queue and is saved again from the start.
          if (i.job <= 0 && DOWNLOADING.equals(i.state) && t.settings.optBoolean("capture"))
            store.item(i.id, WAITING, "", 0, 0, -1);
        }
    }
  }
}
