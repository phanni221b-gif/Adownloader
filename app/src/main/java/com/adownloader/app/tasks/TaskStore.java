package com.adownloader.app.tasks;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.*;
import java.util.*;
import org.json.*;

/**
 * Durable task groups shared by the batch-download and merge modules. A task is one group (a batch
 * or a merge); its items keep the user's order (position) and number. Page and media addresses are
 * never stored in clear: only hashes for de-duplication and one AES-GCM envelope per item.
 *
 * <p>Separate from download-jobs.db on purpose: a batch item links to an ordinary download job by
 * id, so the existing single-download schema and engine are untouched.
 */
public final class TaskStore extends SQLiteOpenHelper {
  public enum Kind {
    BATCH,
    MERGE
  }

  public interface Sealer {
    byte[] seal(String aad, String text) throws Exception;

    String open(String aad, byte[] data) throws Exception;
  }

  public static final class Task {
    public long id, created, updated, parent;
    public Kind kind;
    public String title, state, phase, error;
    public int percent;
    public JSONObject settings, report;
  }

  public static final class Item {
    public long id, task, job, bytes, total = -1, durationMs, updated;
    public int position, number, percent;
    public String label, pageHost, pageKey, mediaKey, uri, state, error;
  }

  private static final java.util.concurrent.CopyOnWriteArraySet<Runnable> listeners =
      new java.util.concurrent.CopyOnWriteArraySet<>();

  public static void observe(Runnable listener) {
    listeners.add(listener);
  }

  public static void unobserve(Runnable listener) {
    listeners.remove(listener);
  }

  private static void changed() {
    for (Runnable listener : listeners) listener.run();
  }

  private final Sealer sealer;

  public TaskStore(Context context, String name, Sealer sealer) {
    super(context.getApplicationContext(), name, null, 1);
    this.sealer = sealer;
    setWriteAheadLoggingEnabled(true);
  }

  /** The default store: envelopes from the Android keystore key that protects job contexts. */
  public static TaskStore open(Context context) {
    com.adownloader.app.jobs.JobSecrets secrets = new com.adownloader.app.jobs.JobSecrets();
    return new TaskStore(
        context,
        "tasks.db",
        new Sealer() {
          public byte[] seal(String aad, String text) throws Exception {
            return secrets.seal(aad, text);
          }

          public String open(String aad, byte[] data) throws Exception {
            return secrets.open(aad, data);
          }
        });
  }

  @Override
  public void onConfigure(SQLiteDatabase db) {
    db.setForeignKeyConstraintsEnabled(true);
    db.execSQL("PRAGMA synchronous=FULL");
  }

  @Override
  public void onCreate(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE tasks(id INTEGER PRIMARY KEY AUTOINCREMENT,kind TEXT NOT NULL,title TEXT NOT"
            + " NULL,state TEXT NOT NULL,created INTEGER NOT NULL,updated INTEGER NOT NULL,settings"
            + " TEXT NOT NULL DEFAULT '{}',phase TEXT NOT NULL DEFAULT '',percent INTEGER NOT NULL"
            + " DEFAULT 0,error TEXT NOT NULL DEFAULT '',parent INTEGER NOT NULL DEFAULT 0,report"
            + " TEXT NOT NULL DEFAULT '{}')");
    db.execSQL(
        "CREATE TABLE items(id INTEGER PRIMARY KEY AUTOINCREMENT,task INTEGER NOT NULL REFERENCES"
            + " tasks(id) ON DELETE CASCADE,position INTEGER NOT NULL,number INTEGER NOT NULL,label"
            + " TEXT NOT NULL,page_host TEXT NOT NULL DEFAULT '',page_key TEXT NOT NULL DEFAULT"
            + " '',media_key TEXT NOT NULL DEFAULT '',secret BLOB,job INTEGER NOT NULL DEFAULT"
            + " 0,uri TEXT NOT NULL DEFAULT '',state TEXT NOT NULL,error TEXT NOT NULL DEFAULT"
            + " '',percent INTEGER NOT NULL DEFAULT 0,bytes INTEGER NOT NULL DEFAULT 0,total"
            + " INTEGER NOT NULL DEFAULT -1,duration INTEGER NOT NULL DEFAULT 0,updated INTEGER NOT"
            + " NULL)");
    db.execSQL("CREATE INDEX items_by_task ON items(task,position)");
    db.execSQL("CREATE INDEX items_by_job ON items(job)");
  }

  @Override
  public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    throw new SQLiteException("UNSUPPORTED_TASK_SCHEMA_UPGRADE");
  }

  public synchronized long create(Kind kind, String title, String state, JSONObject settings) {
    ContentValues v = new ContentValues();
    long now = System.currentTimeMillis();
    v.put("kind", kind.name());
    v.put("title", title == null ? "" : title);
    v.put("state", state);
    v.put("created", now);
    v.put("updated", now);
    v.put("settings", settings == null ? "{}" : settings.toString());
    long id = getWritableDatabase().insertOrThrow("tasks", null, v);
    changed();
    return id;
  }

  /** Adds an item; {@code secret} (page/media addresses) is sealed to this item's id. */
  public synchronized long addItem(
      long task,
      int position,
      int number,
      String label,
      String pageHost,
      String pageKey,
      String mediaKey,
      JSONObject secret,
      String uri,
      String state)
      throws Exception {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      ContentValues v = new ContentValues();
      v.put("task", task);
      v.put("position", position);
      v.put("number", number);
      v.put("label", label == null ? "" : label);
      v.put("page_host", pageHost == null ? "" : pageHost);
      v.put("page_key", pageKey == null ? "" : pageKey);
      v.put("media_key", mediaKey == null ? "" : mediaKey);
      v.put("uri", uri == null ? "" : uri);
      v.put("state", state);
      v.put("updated", System.currentTimeMillis());
      long id = db.insertOrThrow("items", null, v);
      if (secret != null) {
        ContentValues s = new ContentValues();
        s.put("secret", sealer.seal("task-item:" + id, secret.toString()));
        db.update("items", s, "id=?", new String[] {"" + id});
      }
      db.setTransactionSuccessful();
      return id;
    } finally {
      db.endTransaction();
      changed();
    }
  }

  public synchronized JSONObject secret(long item) {
    try (Cursor c =
        getReadableDatabase()
            .rawQuery("SELECT secret FROM items WHERE id=?", new String[] {"" + item})) {
      if (!c.moveToFirst() || c.isNull(0)) return new JSONObject();
      return new JSONObject(sealer.open("task-item:" + item, c.getBlob(0)));
    } catch (Exception unreadable) {
      return new JSONObject();
    }
  }

  public synchronized void secret(long item, JSONObject secret) throws Exception {
    ContentValues s = new ContentValues();
    s.put("secret", sealer.seal("task-item:" + item, secret.toString()));
    getWritableDatabase().update("items", s, "id=?", new String[] {"" + item});
  }

  public synchronized List<Task> tasks() {
    List<Task> out = new ArrayList<>();
    try (Cursor c = getReadableDatabase().rawQuery("SELECT * FROM tasks ORDER BY created DESC,id DESC", null)) {
      while (c.moveToNext()) out.add(readTask(c));
    }
    return out;
  }

  public synchronized Task task(long id) {
    try (Cursor c =
        getReadableDatabase().rawQuery("SELECT * FROM tasks WHERE id=?", new String[] {"" + id})) {
      return c.moveToFirst() ? readTask(c) : null;
    }
  }

  public synchronized List<Item> items(long task) {
    List<Item> out = new ArrayList<>();
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT * FROM items WHERE task=? ORDER BY position,id", new String[] {"" + task})) {
      while (c.moveToNext()) out.add(readItem(c));
    }
    return out;
  }

  public synchronized Item item(long id) {
    try (Cursor c =
        getReadableDatabase().rawQuery("SELECT * FROM items WHERE id=?", new String[] {"" + id})) {
      return c.moveToFirst() ? readItem(c) : null;
    }
  }

  /** Download job ids that belong to a batch (listed inside their batch, not as single jobs). */
  public synchronized Set<Long> memberJobs() {
    Set<Long> out = new HashSet<>();
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT items.job FROM items JOIN tasks ON tasks.id=items.task WHERE items.job>0"
                    + " AND tasks.kind='BATCH'",
                null)) {
      while (c.moveToNext()) out.add(c.getLong(0));
    }
    return out;
  }

  public synchronized boolean task(long id, String state, String phase, int percent, String error) {
    ContentValues v = new ContentValues();
    if (state != null) v.put("state", state);
    if (phase != null) v.put("phase", phase);
    if (percent >= 0) v.put("percent", Math.min(100, percent));
    if (error != null) v.put("error", error);
    v.put("updated", System.currentTimeMillis());
    int n = getWritableDatabase().update("tasks", v, "id=?", new String[] {"" + id});
    changed();
    return n > 0;
  }

  /** Changes the state only if it is still {@code expected} (a cancel is never overwritten). */
  public synchronized boolean transition(long id, String expected, String state) {
    ContentValues v = new ContentValues();
    v.put("state", state);
    v.put("updated", System.currentTimeMillis());
    int n =
        getWritableDatabase()
            .update("tasks", v, "id=? AND state=?", new String[] {"" + id, expected});
    changed();
    return n == 1;
  }

  public synchronized void settings(long id, JSONObject settings) {
    ContentValues v = new ContentValues();
    v.put("settings", settings.toString());
    getWritableDatabase().update("tasks", v, "id=?", new String[] {"" + id});
    changed();
  }

  /** Renames a task (when {@code task} > 0) and an item (when {@code item} > 0) (e.g. once a page's own title is known). */
  public synchronized void rename(long task, long item, String title) {
    if (title == null || title.isBlank()) return;
    if (task > 0) {
      ContentValues v = new ContentValues();
      v.put("title", title);
      getWritableDatabase().update("tasks", v, "id=?", new String[] {"" + task});
    }
    if (item > 0) {
      ContentValues i = new ContentValues();
      i.put("label", title);
      getWritableDatabase().update("items", i, "id=?", new String[] {"" + item});
    }
    changed();
  }

  public synchronized void report(long id, JSONObject report) {
    ContentValues v = new ContentValues();
    v.put("report", report.toString());
    getWritableDatabase().update("tasks", v, "id=?", new String[] {"" + id});
  }

  public synchronized void parent(long id, long parent) {
    ContentValues v = new ContentValues();
    v.put("parent", parent);
    getWritableDatabase().update("tasks", v, "id=?", new String[] {"" + id});
    changed();
  }

  public synchronized void item(
      long id, String state, String error, int percent, long bytes, long total) {
    ContentValues v = new ContentValues();
    if (state != null) v.put("state", state);
    if (error != null) v.put("error", error);
    if (percent >= 0) v.put("percent", Math.min(100, percent));
    if (bytes >= 0) v.put("bytes", bytes);
    if (total >= -1) v.put("total", total);
    v.put("updated", System.currentTimeMillis());
    getWritableDatabase().update("items", v, "id=?", new String[] {"" + id});
    changed();
  }

  public synchronized void link(long item, long job) {
    ContentValues v = new ContentValues();
    v.put("job", job);
    v.put("updated", System.currentTimeMillis());
    getWritableDatabase().update("items", v, "id=?", new String[] {"" + item});
    changed();
  }

  public synchronized void itemUri(long item, String uri, long durationMs) {
    ContentValues v = new ContentValues();
    v.put("uri", uri == null ? "" : uri);
    if (durationMs >= 0) v.put("duration", durationMs);
    getWritableDatabase().update("items", v, "id=?", new String[] {"" + item});
    changed();
  }

  /** Length of the item's video in ms (known before the file exists, e.g. while capturing). */
  public synchronized void duration(long item, long durationMs) {
    ContentValues v = new ContentValues();
    v.put("duration", durationMs);
    getWritableDatabase().update("items", v, "id=?", new String[] {"" + item});
  }

  public synchronized void mediaKey(long item, String key) {
    ContentValues v = new ContentValues();
    v.put("media_key", key == null ? "" : key);
    getWritableDatabase().update("items", v, "id=?", new String[] {"" + item});
  }

  /** New positions in the given order (the user's custom order). */
  public synchronized void reorder(long task, List<Long> items) {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      for (int i = 0; i < items.size(); i++) {
        ContentValues v = new ContentValues();
        v.put("position", i);
        db.update("items", v, "id=? AND task=?", new String[] {"" + items.get(i), "" + task});
      }
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
      changed();
    }
  }

  public synchronized void delete(long task) {
    getWritableDatabase().delete("tasks", "id=?", new String[] {"" + task});
    changed();
  }

  private static Task readTask(Cursor c) {
    Task t = new Task();
    t.id = c.getLong(c.getColumnIndexOrThrow("id"));
    t.kind = Kind.valueOf(c.getString(c.getColumnIndexOrThrow("kind")));
    t.title = c.getString(c.getColumnIndexOrThrow("title"));
    t.state = c.getString(c.getColumnIndexOrThrow("state"));
    t.created = c.getLong(c.getColumnIndexOrThrow("created"));
    t.updated = c.getLong(c.getColumnIndexOrThrow("updated"));
    t.phase = c.getString(c.getColumnIndexOrThrow("phase"));
    t.percent = c.getInt(c.getColumnIndexOrThrow("percent"));
    t.error = c.getString(c.getColumnIndexOrThrow("error"));
    t.parent = c.getLong(c.getColumnIndexOrThrow("parent"));
    t.settings = json(c.getString(c.getColumnIndexOrThrow("settings")));
    t.report = json(c.getString(c.getColumnIndexOrThrow("report")));
    return t;
  }

  private static Item readItem(Cursor c) {
    Item i = new Item();
    i.id = c.getLong(c.getColumnIndexOrThrow("id"));
    i.task = c.getLong(c.getColumnIndexOrThrow("task"));
    i.position = c.getInt(c.getColumnIndexOrThrow("position"));
    i.number = c.getInt(c.getColumnIndexOrThrow("number"));
    i.label = c.getString(c.getColumnIndexOrThrow("label"));
    i.pageHost = c.getString(c.getColumnIndexOrThrow("page_host"));
    i.pageKey = c.getString(c.getColumnIndexOrThrow("page_key"));
    i.mediaKey = c.getString(c.getColumnIndexOrThrow("media_key"));
    i.job = c.getLong(c.getColumnIndexOrThrow("job"));
    i.uri = c.getString(c.getColumnIndexOrThrow("uri"));
    i.state = c.getString(c.getColumnIndexOrThrow("state"));
    i.error = c.getString(c.getColumnIndexOrThrow("error"));
    i.percent = c.getInt(c.getColumnIndexOrThrow("percent"));
    i.bytes = c.getLong(c.getColumnIndexOrThrow("bytes"));
    i.total = c.getLong(c.getColumnIndexOrThrow("total"));
    i.durationMs = c.getLong(c.getColumnIndexOrThrow("duration"));
    i.updated = c.getLong(c.getColumnIndexOrThrow("updated"));
    return i;
  }

  private static JSONObject json(String text) {
    try {
      return new JSONObject(text == null || text.isEmpty() ? "{}" : text);
    } catch (JSONException invalid) {
      return new JSONObject();
    }
  }
}
