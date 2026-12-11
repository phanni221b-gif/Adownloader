package com.adownloader.app.jobs;

import android.content.*;
import android.database.*;
import android.database.sqlite.*;
import android.net.Uri;
import android.os.Process;
import android.provider.MediaStore;
import com.adownloader.app.download.*;
import java.io.*;
import java.util.*;
import org.json.*;

/** SQLite is authoritative. Request context and manifests are one AES-GCM envelope per job. */
public final class DownloadJobStore extends SQLiteOpenHelper {
  public enum State {
    QUEUED,
    PREPARING,
    DOWNLOADING,
    PAUSED,
    FINALIZING,
    COMPLETED,
    FAILED,
    CANCELED,
    NEEDS_REFRESH
  }

  public static final class Job {
    public long id, created, updated, bytes, total = -1;
    public int percent, segment, segments, pid;
    public String identity, type, name, host, phase, error, pending, uri, etag, modified, hash;
    public State state;
    public boolean hasPage;
    public String owner;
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

  private int update(ContentValues values, String where, String[] args) {
    SQLiteDatabase database = getWritableDatabase();
    int count = database.update("jobs", values, where, args);
    changed();
    return count;
  }

  private static final String PROCESS_TOKEN = java.util.UUID.randomUUID().toString();
  private final Context context;
  private final JobSecrets secrets = new JobSecrets();

  public DownloadJobStore(Context context) {
    this(context, "download-jobs.db");
  }

  public static final int SCHEMA_VERSION = 2;

  public DownloadJobStore(Context context, String database) {
    super(context.getApplicationContext(), database, null, SCHEMA_VERSION);
    this.context = context.getApplicationContext();
    setWriteAheadLoggingEnabled(true);
  }

  @Override
  public void onConfigure(SQLiteDatabase db) {
    db.setForeignKeyConstraintsEnabled(true);
    db.execSQL("PRAGMA synchronous=FULL");
  }

  @Override
  public void onCreate(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE jobs(id INTEGER PRIMARY KEY AUTOINCREMENT,identity TEXT NOT NULL,type TEXT"
            + " NOT NULL,name TEXT NOT NULL,host TEXT NOT NULL,state TEXT NOT NULL,created INTEGER"
            + " NOT NULL,updated INTEGER NOT NULL,bytes INTEGER NOT NULL DEFAULT 0,total"
            + " INTEGER,percent INTEGER NOT NULL DEFAULT 0,segment INTEGER NOT NULL DEFAULT"
            + " 0,segments INTEGER,phase TEXT NOT NULL DEFAULT '',error TEXT NOT NULL DEFAULT"
            + " '',has_page INTEGER NOT NULL DEFAULT 0,priority INTEGER NOT NULL DEFAULT 0,pending"
            + " TEXT,uri TEXT,pid INTEGER NOT NULL DEFAULT 0,etag TEXT,modified TEXT,hash"
            + " TEXT,owner TEXT NOT NULL DEFAULT '',secret BLOB)");
    db.execSQL("CREATE INDEX jobs_queue ON jobs(state,created)");
    db.execSQL("CREATE INDEX jobs_refresh ON jobs(state,identity)");
    db.execSQL(
        "CREATE TABLE parts(job INTEGER NOT NULL REFERENCES jobs(id) ON DELETE CASCADE,track"
            + " INTEGER NOT NULL,part INTEGER NOT NULL,bytes INTEGER NOT NULL,hash TEXT NOT"
            + " NULL,PRIMARY KEY(job,track,part))");
    db.execSQL(
        "CREATE TABLE contexts(job INTEGER NOT NULL REFERENCES jobs(id) ON DELETE CASCADE,part"
            + " INTEGER NOT NULL,data BLOB NOT NULL,PRIMARY KEY(job,part))");
    db.execSQL("CREATE TABLE flags(name TEXT PRIMARY KEY)");
    migrateOneToTwo(db);
  }

  @Override
  public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    if (oldVersion < 1 || newVersion > SCHEMA_VERSION || oldVersion >= newVersion)
      throw new android.database.sqlite.SQLiteException("UNSUPPORTED_JOB_SCHEMA_UPGRADE");
    for (int version = oldVersion; version < newVersion; version++) {
      try {
        switch (version) {
          case 1:
            migrateOneToTwo(db);
            break;
          default:
            throw new android.database.sqlite.SQLiteException("MISSING_JOB_SCHEMA_STEP");
        }
      } catch (RuntimeException failure) {
        android.util.Log.e(
            "Adownloader", "JOB_SCHEMA_UPGRADE_FAILED_" + version + "_" + (version + 1));
        throw new android.database.sqlite.SQLiteException(
            "JOB_SCHEMA_UPGRADE_FAILED_" + version + "_" + (version + 1), failure);
      }
    }
  }

  private static void migrateOneToTwo(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE finalized_media(job INTEGER PRIMARY KEY REFERENCES jobs(id) ON DELETE"
            + " CASCADE,bytes INTEGER NOT NULL,hash TEXT NOT NULL,mime TEXT NOT NULL,extension TEXT"
            + " NOT NULL)");
    db.execSQL("CREATE INDEX parts_by_job ON parts(job)");
  }

  @Override
  public void onDowngrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    throw new android.database.sqlite.SQLiteException(
        "JOB_SCHEMA_DOWNGRADE_UNSUPPORTED_" + oldVersion + "_" + newVersion);
  }

  public synchronized JSONObject finalizedMedia(long id) throws Exception {
    try (Cursor cursor =
        getReadableDatabase()
            .rawQuery(
                "SELECT bytes,hash,mime,extension FROM finalized_media WHERE job=?",
                new String[] {"" + id})) {
      if (!cursor.moveToFirst()) return null;
      return new JSONObject()
          .put("bytes", cursor.getLong(0))
          .put("hash", cursor.getString(1))
          .put("mime", cursor.getString(2))
          .put("extension", cursor.getString(3));
    }
  }

  public synchronized void finalizedMedia(
      long id, long bytes, String hash, String mime, String extension) {
    ContentValues value = new ContentValues();
    value.put("job", id);
    value.put("bytes", bytes);
    value.put("hash", hash);
    value.put("mime", mime);
    value.put("extension", extension);
    getWritableDatabase()
        .insertWithOnConflict("finalized_media", null, value, SQLiteDatabase.CONFLICT_REPLACE);
  }

  public synchronized long committedSegmentBytes(long id) {
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT COALESCE(SUM(bytes),0) FROM parts WHERE job=?", new String[] {"" + id})) {
      return c.moveToFirst() ? c.getLong(0) : 0;
    }
  }

  public synchronized void resetFinalizedMedia(long id) {
    getWritableDatabase().delete("finalized_media", "job=?", new String[] {"" + id});
  }

  public synchronized long enqueue(
      String identity, String type, String name, String host, JSONObject request) throws Exception {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      ContentValues values = new ContentValues();
      long now = System.currentTimeMillis();
      values.put("identity", identity);
      values.put("type", type);
      values.put("name", name);
      values.put("host", host == null ? "" : host);
      values.put("has_page", hasPage(request) ? 1 : 0);
      values.put("state", State.QUEUED.name());
      values.put("created", now);
      values.put("updated", now);
      long id = db.insertOrThrow("jobs", null, values);
      AutoResume.reset(context, this, id);
      writeContext(id, request);
      db.setTransactionSuccessful();
      return id;
    } finally {
      db.endTransaction();
      changed();
    }
  }

  public synchronized JSONObject request(long id) throws Exception {
    byte[] encrypted;
    SQLiteDatabase db = getReadableDatabase();
    try (Cursor cursor =
        db.rawQuery("SELECT secret FROM jobs WHERE id=?", new String[] {"" + id})) {
      if (!cursor.moveToFirst()) throw new IOException("JOB_MISSING");
      encrypted = cursor.getBlob(0);
    }
    if (encrypted == null) {
      ByteArrayOutputStream joined = new ByteArrayOutputStream();
      try (Cursor cursor =
          db.rawQuery(
              "SELECT part,data FROM contexts WHERE job=? ORDER BY part", new String[] {"" + id})) {
        int index = 0;
        while (cursor.moveToNext()) {
          if (cursor.getInt(0) != index++)
            throw new java.security.GeneralSecurityException("CONTEXT_INVALID");
          byte[] piece = cursor.getBlob(1);
          if (piece == null
              || piece.length > 512 * 1024
              || joined.size() + (long) piece.length > 9 * 1024 * 1024)
            throw new java.security.GeneralSecurityException("CONTEXT_TOO_LARGE");
          joined.write(piece);
        }
      }
      encrypted = joined.toByteArray();
    }
    return new JSONObject(secrets.open(id, encrypted));
  }

  public synchronized void writeContext(long id, JSONObject request) throws Exception {
    String text = request.toString();
    if (text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 8 * 1024 * 1024)
      throw new DownloadError(DownloadError.Category.MANIFEST_INVALID);
    byte[] encrypted = secrets.seal(id, text);
    if (encrypted.length > 9 * 1024 * 1024)
      throw new DownloadError(DownloadError.Category.MANIFEST_INVALID);
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      db.delete("contexts", "job=?", new String[] {"" + id});
      ContentValues values = new ContentValues();
      if (encrypted.length <= 512 * 1024) values.put("secret", encrypted);
      else {
        values.putNull("secret");
        int part = 0;
        for (int offset = 0; offset < encrypted.length; offset += 512 * 1024) {
          ContentValues piece = new ContentValues();
          piece.put("job", id);
          piece.put("part", part++);
          piece.put(
              "data",
              java.util.Arrays.copyOfRange(
                  encrypted, offset, Math.min(encrypted.length, offset + 512 * 1024)));
          db.insertOrThrow("contexts", null, piece);
        }
      }
      db.update("jobs", values, "id=?", new String[] {"" + id});
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  public synchronized Job get(long id) {
    try (Cursor cursor =
        getReadableDatabase()
            .rawQuery(
                "SELECT"
                    + " id,identity,type,name,host,state,created,updated,bytes,total,percent,segment,segments,phase,error,pending,uri,etag,modified,hash,pid,has_page,owner"
                    + " FROM jobs WHERE id=?",
                new String[] {"" + id})) {
      return cursor.moveToFirst() ? read(cursor) : null;
    }
  }

  public synchronized List<Job> list() {
    List<Job> jobs = new ArrayList<>();
    try (Cursor cursor =
        getReadableDatabase()
            .rawQuery(
                "SELECT"
                    + " id,identity,type,name,host,state,created,updated,bytes,total,percent,segment,segments,phase,error,pending,uri,etag,modified,hash,pid,has_page,owner"
                    + " FROM jobs ORDER BY CASE state WHEN 'PREPARING' THEN 0 WHEN 'DOWNLOADING'"
                    + " THEN 0 WHEN 'FINALIZING' THEN 0 WHEN 'QUEUED' THEN 1 ELSE 2 END,CASE WHEN"
                    + " state='QUEUED' THEN priority END DESC,CASE WHEN state='QUEUED' THEN created"
                    + " END ASC,created DESC",
                null)) {
      while (cursor.moveToNext()) jobs.add(read(cursor));
    }
    return jobs;
  }

  private static Job read(Cursor c) {
    Job j = new Job();
    j.id = c.getLong(c.getColumnIndexOrThrow("id"));
    j.identity = str(c, "identity");
    j.type = str(c, "type");
    j.name = str(c, "name");
    j.host = str(c, "host");
    j.state = State.valueOf(str(c, "state"));
    j.created = num(c, "created");
    j.updated = num(c, "updated");
    j.bytes = num(c, "bytes");
    int total = c.getColumnIndexOrThrow("total");
    j.total = c.isNull(total) ? -1 : c.getLong(total);
    j.percent = (int) num(c, "percent");
    j.segment = (int) num(c, "segment");
    j.segments = (int) num(c, "segments");
    j.phase = str(c, "phase");
    j.error = str(c, "error");
    j.pending = str(c, "pending");
    j.uri = str(c, "uri");
    j.etag = str(c, "etag");
    j.modified = str(c, "modified");
    j.hash = str(c, "hash");
    j.pid = (int) num(c, "pid");
    j.hasPage = num(c, "has_page") != 0;
    j.owner = str(c, "owner");
    return j;
  }

  private static long num(Cursor c, String name) {
    return c.getLong(c.getColumnIndexOrThrow(name));
  }

  private static String str(Cursor c, String name) {
    String s = c.getString(c.getColumnIndexOrThrow(name));
    return s == null ? "" : s;
  }

  public synchronized Job claim() {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      long id = -1;
      try (Cursor c =
          db.rawQuery(
              "SELECT id FROM jobs WHERE state='QUEUED' ORDER BY priority DESC,created,id LIMIT 1",
              null)) {
        if (c.moveToFirst()) id = c.getLong(0);
      }
      if (id < 0) return null;
      ContentValues v = new ContentValues();
      v.put("state", State.PREPARING.name());
      v.put("pid", Process.myPid());
      v.put("owner", PROCESS_TOKEN);
      v.put("updated", System.currentTimeMillis());
      db.update("jobs", v, "id=? AND state='QUEUED'", new String[] {"" + id});
      db.setTransactionSuccessful();
      return get(id);
    } finally {
      db.endTransaction();
    }
  }

  public synchronized boolean transition(long id, State from, State to) {
    ContentValues values = new ContentValues();
    values.put("state", to.name());
    values.put("updated", System.currentTimeMillis());
    return update(values, "id=? AND state=?", new String[] {"" + id, from.name()}) == 1;
  }

  private static boolean hasPage(JSONObject request) {
    try {
      java.net.URI uri = java.net.URI.create(request.optString("page"));
      return java.util.Set.of("http", "https").contains(uri.getScheme())
          && uri.getHost() != null
          && uri.getUserInfo() == null;
    } catch (Exception invalid) {
      return false;
    }
  }

  /**
   * A job for the same media that a new request should reuse instead of downloading again: one
   * waiting, running or paused, or completed with its file still present.
   */
  public synchronized Job reusable(String identity) {
    if (identity == null || identity.isEmpty()) return null;
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT id FROM jobs WHERE identity=? AND state IN"
                    + " ('QUEUED','PREPARING','DOWNLOADING','PAUSED','FINALIZING','COMPLETED')"
                    + " ORDER BY updated DESC",
                new String[] {identity})) {
      while (c.moveToNext()) {
        Job job = get(c.getLong(0));
        if (job == null) continue;
        if (job.state != State.COMPLETED) return job;
        if (!job.uri.isEmpty() && exists(Uri.parse(job.uri))) return job;
      }
    }
    return null;
  }

  private boolean exists(Uri uri) {
    try (Cursor c =
        context
            .getContentResolver()
            .query(uri, new String[] {MediaStore.MediaColumns._ID}, null, null, null)) {
      return c != null && c.moveToFirst();
    } catch (Exception unavailable) {
      return false;
    }
  }

  public synchronized Job needsRefresh(String identity) {
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT id FROM jobs WHERE state='NEEDS_REFRESH' AND identity=? ORDER BY updated"
                    + " DESC LIMIT 1",
                new String[] {identity})) {
      return c.moveToFirst() ? get(c.getLong(0)) : null;
    }
  }

  public synchronized boolean refreshed(long id, JSONObject request, String name, boolean restart)
      throws Exception {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      Job job = get(id);
      if (job == null || job.state != State.NEEDS_REFRESH) return false;
      writeContext(id, request);
      ContentValues values = new ContentValues();
      values.put("state", State.QUEUED.name());
      values.put("has_page", hasPage(request) ? 1 : 0);
      values.put("error", "");
      values.put("name", name);
      values.put("phase", restart ? "새 주소 확인 · 처음부터 다시 받기" : "새 주소로 이어받기");
      values.put("updated", System.currentTimeMillis());
      if (restart) {
        values.put("bytes", 0);
        values.putNull("total");
        values.put("percent", 0);
        values.put("segment", 0);
        values.putNull("segments");
      }
      db.update("jobs", values, "id=? AND state='NEEDS_REFRESH'", new String[] {"" + id});
      db.setTransactionSuccessful();
      return true;
    } finally {
      db.endTransaction();
      changed();
    }
  }

  public synchronized void prioritize(long id) {
    getWritableDatabase()
        .execSQL(
            "UPDATE jobs SET priority=(SELECT COALESCE(MAX(priority),0)+1 FROM jobs) WHERE id=? AND"
                + " state='QUEUED'",
            new Object[] {id});
    changed();
  }

  public static boolean failedOrCanceled(State state) {
    return state == State.FAILED || state == State.CANCELED;
  }

  /**
   * What "실패·취소 기록 정리" removes: everything the downloads list counts as a failure, which
   * includes jobs waiting for the page to be reopened (NEEDS_REFRESH, "사이트 요청 차단").
   */
  public static boolean clearableFailure(State state) {
    return failedOrCanceled(state) || state == State.NEEDS_REFRESH;
  }

  public synchronized void clearTerminal(State state) {
    clearTerminal(state, Collections.emptySet());
  }

  public synchronized void clearTerminal(State state, Set<Long> busy) {
    if (state != State.COMPLETED && !failedOrCanceled(state))
      throw new IllegalArgumentException("Not terminal");
    for (Job job : list())
      if (!busy.contains(job.id)
          && (job.state == state || state == State.FAILED && clearableFailure(job.state)))
        clearTerminalRecord(job.id, job.state);
    changed();
  }

  public synchronized void clearFailedOrCanceled(long id) {
    Job job = get(id);
    if (job != null && clearableFailure(job.state)) clearTerminalRecord(id, job.state);
  }

  /** Removes one completed or failed/canceled job's record; false when it is not finished. */
  public synchronized boolean clearFinishedRecord(long id) {
    Job job = get(id);
    if (job == null || !(job.state == State.COMPLETED || clearableFailure(job.state))) return false;
    clearTerminalRecord(id, job.state);
    return get(id) == null;
  }

  private void clearTerminalRecord(long id, State expected) {
    if (cleanup(id)) {
      int deleted =
          getWritableDatabase()
              .delete("jobs", "id=? AND state=?", new String[] {"" + id, expected.name()});
      if (deleted > 0 && clearableFailure(expected))
        com.adownloader.app.diagnostics.FailureJournal.get(context).deleteJob(id);
      changed();
    }
  }

  public synchronized boolean state(long id, State state, String error) {
    ContentValues v = new ContentValues();
    v.put("state", state.name());
    v.put("error", error == null ? "" : error);
    v.put("updated", System.currentTimeMillis());
    return update(v, "id=? AND state NOT IN ('COMPLETED','CANCELED')", new String[] {"" + id}) > 0;
  }

  public synchronized void progress(
      long id, String phase, int percent, long bytes, long total, int segment, int segments) {
    ContentValues v = new ContentValues();
    v.put("phase", phase);
    v.put("percent", Math.max(0, Math.min(100, percent)));
    v.put("bytes", bytes);
    if (total >= 0) v.put("total", total);
    else v.putNull("total");
    v.put("segment", segment);
    if (segments > 0) v.put("segments", segments);
    v.put("updated", System.currentTimeMillis());
    update(v, "id=? AND state IN ('PREPARING','DOWNLOADING','FINALIZING')", new String[] {"" + id});
  }

  public synchronized void directCheckpoint(long id, DirectTransfer.State s) throws Exception {
    JSONObject request = request(id);
    request.put(
        "direct",
        new JSONObject()
            .put("bytes", s.bytes)
            .put("total", s.total)
            .put("etag", s.etag)
            .put("modified", s.modified)
            .put("hash", s.sha256)
            .put("complete", s.complete));
    writeContext(id, request);
    progress(
        id,
        s.restarted ? "파일 변경 · 처음부터 다시 받는 중" : "원본 저장 중",
        s.total > 0 ? (int) (s.bytes * 100 / s.total) : 0,
        s.bytes,
        s.total,
        0,
        0);
  }

  public synchronized void pending(long id, String uri) {
    ContentValues v = new ContentValues();
    v.put("pending", uri);
    update(v, "id=?", new String[] {"" + id});
  }

  android.os.ParcelFileDescriptor openPending(long id, String mode) throws Exception {
    Job job = get(id);
    if (job == null || job.pending.isEmpty())
      throw new DownloadError(DownloadError.Category.STORAGE);
    android.os.ParcelFileDescriptor fd =
        context.getContentResolver().openFileDescriptor(Uri.parse(job.pending), mode);
    if (fd == null) throw new DownloadError(DownloadError.Category.STORAGE);
    return fd;
  }

  public synchronized void complete(long id, String uri, String name) {
    ContentValues v = new ContentValues();
    v.put("state", State.COMPLETED.name());
    v.put("uri", uri);
    v.put("name", name);
    v.put("percent", 100);
    v.put("updated", System.currentTimeMillis());
    v.putNull("secret");
    v.putNull("pending");
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      if (update(v, "id=? AND state='FINALIZING'", new String[] {"" + id}) == 1)
        db.delete("contexts", "job=?", new String[] {"" + id});
      db.setTransactionSuccessful();
    } finally {
      db.endTransaction();
    }
  }

  public File directory(long id) throws IOException {
    File directory =
        new File(context.getFilesDir(), getDatabaseName().replace(".db", "") + "/" + id);
    if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("JOB_DIRECTORY");
    return directory;
  }

  public synchronized void part(long id, int track, int part, long bytes, String hash) {
    ContentValues v = new ContentValues();
    v.put("job", id);
    v.put("track", track);
    v.put("part", part);
    v.put("bytes", bytes);
    v.put("hash", hash);
    getWritableDatabase().insertWithOnConflict("parts", null, v, SQLiteDatabase.CONFLICT_REPLACE);
  }

  public synchronized String partHash(long id, int track, int part, long length) {
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT hash FROM parts WHERE job=? AND track=? AND part=? AND bytes=?",
                new String[] {"" + id, "" + track, "" + part, "" + length})) {
      return c.moveToFirst() ? c.getString(0) : null;
    }
  }

  public synchronized boolean cleanup(long id) {
    Job job = get(id);
    if (job == null) return true;
    boolean pendingDone = true, filesDone = true;
    if (!job.pending.isEmpty() && job.state != State.COMPLETED) pendingDone = cleanupPending(job);
    try {
      File base =
          new File(context.getFilesDir(), getDatabaseName().replace(".db", "")).getCanonicalFile();
      File root = new File(base, "" + id);
      delete(root, root.getAbsolutePath());
    } catch (IOException failure) {
      filesDone = false;
    }
    if (filesDone) getWritableDatabase().delete("parts", "job=?", new String[] {"" + id});
    ContentValues values = new ContentValues();
    if (pendingDone) values.putNull("pending");
    if (job.state == State.CANCELED || job.state == State.COMPLETED) {
      values.putNull("secret");
      getWritableDatabase().delete("contexts", "job=?", new String[] {"" + id});
    }
    if (!pendingDone || !filesDone) {
      values.put("error", "CLEANUP_PENDING");
      values.put("phase", "임시 파일 정리 대기");
    } else if (job.error.equals("CLEANUP_PENDING")) {
      values.put("error", "");
      values.put("phase", "");
    }
    if (values.size() > 0) update(values, "id=?", new String[] {"" + id});
    return pendingDone && filesDone;
  }

  /** Only remove an exact, owned, unpublished output that no other job references. */
  private boolean cleanupPending(Job job) {
    try {
      Uri uri = Uri.parse(job.pending);
      if (!"content".equals(uri.getScheme()) || !"media".equals(uri.getAuthority())) return false;
      List<String> path = uri.getPathSegments();
      if (path.size() != 4
          || !Set.of("audio", "video").contains(path.get(1))
          || !path.get(2).equals("media")
          || uri.getQuery() != null
          || uri.getFragment() != null) return false;
      long mediaId = ContentUris.parseId(uri);
      if (mediaId <= 0 || !Long.toString(mediaId).equals(path.get(3))) return false;
      try (Cursor c =
          context
              .getContentResolver()
              .query(
                  uri,
                  new String[] {
                    MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.OWNER_PACKAGE_NAME
                  },
                  null,
                  null,
                  null)) {
        if (c == null) return false;
        if (!c.moveToFirst()) return true;
        if (!context.getPackageName().equals(c.getString(1))) return false;
        if (c.getInt(0) == 0)
          return true; // Published content is preserved even if the job state is stale.
      }
      try (Cursor refs =
          getReadableDatabase()
              .rawQuery("SELECT pending,uri FROM jobs WHERE id<>?", new String[] {"" + job.id})) {
        while (refs.moveToNext())
          for (int column = 0; column < 2; column++)
            if (sameMediaRow(uri, refs.getString(column))) return false;
      }
      context.getContentResolver().delete(uri, null, null);
      try (Cursor c =
          context
              .getContentResolver()
              .query(uri, new String[] {MediaStore.MediaColumns._ID}, null, null, null)) {
        return c != null && !c.moveToFirst();
      }
    } catch (Exception unavailable) {
      return false;
    }
  }

  private static boolean sameMediaRow(Uri target, String raw) {
    try {
      Uri other = Uri.parse(raw);
      if (!"content".equals(other.getScheme())
          || !"media".equals(other.getAuthority())
          || ContentUris.parseId(target) != ContentUris.parseId(other)) return false;
      String a = target.getPathSegments().get(0), b = other.getPathSegments().get(0);
      return a.equals(b)
          || a.equals("external") && !b.equals("internal")
          || b.equals("external") && !a.equals("internal");
    } catch (Exception invalid) {
      return false;
    }
  }

  private static void delete(File f, String root) throws IOException {
    String path = f.getCanonicalPath();
    if (!path.equals(root) && !path.startsWith(root + File.separator))
      throw new IOException("CLEANUP_OUTSIDE_JOB");
    File[] children = f.listFiles();
    if (children != null) for (File child : children) delete(child, root);
    if (f.exists() && !f.delete()) throw new IOException("CLEANUP_FAILED");
  }

  public static boolean ownedHere(Job job) {
    return job.pid == Process.myPid() && PROCESS_TOKEN.equals(job.owner);
  }

  public synchronized Uri ensurePending(long id, String name, String mime) throws DownloadError {
    Job job = get(id);
    if (job == null) throw new DownloadError(DownloadError.Category.STORAGE);
    if (!job.pending.isEmpty()) return Uri.parse(job.pending);
    try {
      ContentValues values = new ContentValues();
      values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
      values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
      values.put(
          MediaStore.MediaColumns.RELATIVE_PATH,
          (mime.startsWith("audio/")
                  ? android.os.Environment.DIRECTORY_MUSIC
                  : android.os.Environment.DIRECTORY_MOVIES)
              + "/Adownloader");
      values.put(MediaStore.MediaColumns.IS_PENDING, 1);
      Uri collection =
          mime.startsWith("audio/")
              ? MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
              : MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
      Uri uri = context.getContentResolver().insert(collection, values);
      if (uri == null) throw new DownloadError(DownloadError.Category.STORAGE);
      pending(id, uri.toString());
      return uri;
    } catch (DownloadError error) {
      throw error;
    } catch (Exception storage) {
      throw new DownloadError(DownloadError.Category.STORAGE);
    }
  }

  /** Reclaims only app-owned unpublished rows in our two directories, never published media. */
  private void cleanupOrphanPending() {
    Set<Long> referenced = new HashSet<>();
    for (Job job : list())
      for (String uri : new String[] {job.pending, job.uri})
        if (uri != null && !uri.isEmpty())
          try {
            referenced.add(ContentUris.parseId(Uri.parse(uri)));
          } catch (Exception invalid) {
          }
    Uri collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    try (Cursor cursor =
        context
            .getContentResolver()
            .query(
                MediaStore.setIncludePending(collection),
                new String[] {MediaStore.MediaColumns._ID},
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME
                    + "=? AND "
                    + MediaStore.MediaColumns.IS_PENDING
                    + "=1 AND "
                    + MediaStore.MediaColumns.RELATIVE_PATH
                    + " IN (?,?)",
                new String[] {
                  context.getPackageName(), "Movies/Adownloader/", "Music/Adownloader/"
                },
                null)) {
      while (cursor != null && cursor.moveToNext()) {
        long id = cursor.getLong(0);
        if (!referenced.contains(id))
          context
              .getContentResolver()
              .delete(
                  ContentUris.withAppendedId(collection, id),
                  MediaStore.MediaColumns.IS_PENDING
                      + "=1 AND "
                      + MediaStore.MediaColumns.OWNER_PACKAGE_NAME
                      + "=?",
                  new String[] {context.getPackageName()});
      }
    } catch (Exception providerUnavailable) {
      /* The next startup retries; completed rows are never targeted. */
    }
  }

  public synchronized void reconcile() {
    for (Job j : list()) {
      if (j.state == State.CANCELED || j.state == State.COMPLETED) {
        cleanup(j.id);
        continue;
      }
      if (j.state != State.PREPARING && j.state != State.DOWNLOADING && j.state != State.FINALIZING)
        continue;
      if (j.pid == Process.myPid() && PROCESS_TOKEN.equals(j.owner)) continue;
      boolean published = false;
      if (!j.pending.isEmpty())
        try (Cursor c =
            context
                .getContentResolver()
                .query(
                    Uri.parse(j.pending),
                    new String[] {
                      MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.DISPLAY_NAME
                    },
                    null,
                    null,
                    null)) {
          if (c != null && c.moveToFirst() && c.getInt(0) == 0) {
            ContentValues v = new ContentValues();
            v.put("state", State.FINALIZING.name());
            update(v, "id=?", new String[] {"" + j.id});
            try (android.os.ParcelFileDescriptor descriptor =
                context.getContentResolver().openFileDescriptor(Uri.parse(j.pending), "r")) {
              if (descriptor == null) throw new IOException("MISSING");
              PostProcessor.inspect(
                  descriptor.getFileDescriptor(),
                  0,
                  j.type.equals("VIDEO"),
                  j.type.equals("AUDIO"));
            }
            complete(j.id, j.pending, c.getString(1));
            published = true;
          }
        } catch (Exception ignored) {
        }
      if (!published)
        try {
          request(j.id);
          new JobJournal(this, j.id).verifyAll();
          // The process died mid-transfer (often the OS reclaiming memory in the background).
          // Verified checkpoints are intact, so continue automatically within the retry budget.
          state(j.id, AutoResume.take(context, this, j.id, false) ? State.QUEUED : State.PAUSED, "");
        } catch (DownloadError damaged) {
          state(j.id, State.FAILED, damaged.category.name());
        } catch (Exception unreadable) {
          state(j.id, State.NEEDS_REFRESH, "AUTH");
        }
    }
    cleanupOrphanPending();
  }

  public synchronized void migrate() {
    SQLiteDatabase db = getWritableDatabase();
    try (Cursor c = db.rawQuery("SELECT name FROM flags WHERE name='v050'", null)) {
      if (c.moveToFirst()) {
        context.getSharedPreferences("downloads", 0).edit().remove("items").apply();
        return;
      }
    }
    db.beginTransaction();
    try {
      JSONObject old =
          new JSONObject(context.getSharedPreferences("downloads", 0).getString("items", "{}"));
      Iterator<String> keys = old.keys();
      while (keys.hasNext()) {
        JSONObject row = old.optJSONObject(keys.next());
        if (row == null) continue;
        ContentValues v = new ContentValues();
        long time = row.optLong("time", System.currentTimeMillis());
        v.put("identity", "legacy");
        v.put("type", row.optString("type", "VIDEO"));
        v.put("name", row.optString("name", "Adownloader"));
        v.put("host", row.optString("host"));
        v.put("created", time);
        v.put("updated", time);
        boolean done = "완료".equals(row.optString("state")) && !row.optString("uri").isEmpty();
        v.put("state", done ? State.COMPLETED.name() : State.FAILED.name());
        v.put("error", done ? "" : "LEGACY_INTERRUPTED");
        if (done) v.put("uri", row.optString("uri"));
        db.insertOrThrow("jobs", null, v);
      }
      db.execSQL("INSERT INTO flags VALUES('v050')");
      db.setTransactionSuccessful();
    } catch (JSONException invalid) {
      throw new IllegalStateException("Legacy history invalid", invalid);
    } finally {
      db.endTransaction();
    }
    context.getSharedPreferences("downloads", 0).edit().remove("items").apply();
  }
}
