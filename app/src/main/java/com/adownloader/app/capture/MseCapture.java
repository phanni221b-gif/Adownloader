package com.adownloader.app.capture;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import com.adownloader.app.download.PostProcessor;
import com.adownloader.app.download.TransferControl;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

/**
 * Play-while-saving. While active, the page's player hands every buffer it appends to its
 * MediaSource to the app (see mse_capture.js). Each SourceBuffer becomes one track file: its init
 * segment followed by its media fragments ordered by decode time (fMP4 tfdt) or by arrival (other
 * containers). The track files are then muxed into one MP4 without re-encoding and published to
 * Movies/Adownloader. Nothing is fetched from the server: these are the bytes the player received.
 */
public final class MseCapture {
  public record Stats(
      long bytes, int appends, double position, double duration, int sources, boolean ended,
      boolean encrypted, boolean hooked, int height) {}

  public record Saved(Uri uri, String name, long bytes, boolean raw) {}

  public static final class CaptureException extends Exception {
    /** NO_DATA, or INCOMPLETE when part of the video is missing from what the player received. */
    public final String code;

    CaptureException(String message) {
      this(message, "NO_DATA");
    }

    CaptureException(String message, String code) {
      super(message);
      this.code = code;
    }
  }

  private static MseCapture active;

  public static synchronized MseCapture start(Context context, Object session, String title)
      throws IOException {
    return start(context, session, title, false);
  }

  /**
   * Starts a capture (one at a time; a previous one is dropped). {@code queued}: started by the save
   * queue on a hidden page, not by the user on the visible tab.
   */
  public static synchronized MseCapture start(Context context, Object session, String title, boolean queued)
      throws IOException {
    if (active != null) active.discard();
    active = new MseCapture(context.getApplicationContext(), session, title, queued);
    return active;
  }

  public static synchronized MseCapture active() {
    return active;
  }

  /** Longest video length (s) the frames of a page reported on an mse-probe, per session. */
  private static final Map<Object, Double> probes = Collections.synchronizedMap(new WeakHashMap<>());

  /** Forgets earlier answers for this session (before asking its new page). */
  public static void clearProbe(Object session) {
    probes.remove(session);
  }

  /** The page's video length in seconds as its player knows it, or -1. */
  public static double probed(Object session) {
    Double d = probes.get(session);
    return d == null ? -1 : d;
  }

  /** Called by the extension bridge for every mse-* message of a content port. */
  public static void receive(Object session, JSONObject message) {
    if ("mse-probe-result".equals(message.optString("kind"))) {
      double d = message.optDouble("duration", -1);
      if (d > 0 && Double.isFinite(d)) probes.merge(session, d, Math::max);
      return;
    }
    MseCapture capture;
    synchronized (MseCapture.class) {
      capture = active;
    }
    if (capture != null && capture.session == session && !capture.stopped) capture.accept(message);
  }

  private final Context context;
  private final Object session;
  private final String title;
  /** Started by the save queue (hidden page) rather than from the menu on the visible tab. */
  public final boolean queued;
  private final File dir;
  private final ExecutorService io =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "mse-capture");
            t.setDaemon(true);
            return t;
          });
  private final Map<String, Track> tracks = new LinkedHashMap<>();
  private final Map<String, Pieces> pieces = new HashMap<>();
  private volatile boolean stopped, ended, encrypted, hooked;
  private volatile long bytes;
  private volatile int appends, sources;
  private volatile double position = -1, duration = -1;
  /** Picture height of the video the player is fed (from its init segment), 0 until known. */
  private volatile int height;
  private volatile IOException failure;
  /**
   * Resumes: the page was opened again after the player stopped loading, and the capture goes on
   * from where it was. The reopened page's SourceBuffers report under new keys; each is taken as
   * the earlier buffer of the same type (see {@link #continuing}), so one file still comes out.
   */
  private volatile int round, resumes;
  private final Map<String, String> alias = new HashMap<>();
  private final Set<String> claimed = new HashSet<>();
  private int claimedRound;

  private MseCapture(Context context, Object session, String title, boolean queued) throws IOException {
    this.context = context;
    this.queued = queued;
    this.session = session;
    this.title = title == null ? "" : title;
    File root = new File(context.getCacheDir(), "mse-capture");
    deleteTree(root);
    dir = new File(root, String.valueOf(System.currentTimeMillis()));
    if (!dir.mkdirs()) throw new IOException("capture directory");
  }

  public Stats stats() {
    return new Stats(bytes, appends, position, duration, sources, ended, encrypted, hooked, height);
  }

  private void accept(JSONObject m) {
    switch (m.optString("kind")) {
      case "mse-started" -> {
        hooked |= m.optBoolean("hooked");
        sources = Math.max(sources, m.optInt("sources"));
      }
      case "mse-ended" -> ended = true;
      case "mse-encrypted" -> encrypted = true;
      case "mse-data" -> io.execute(() -> data(m));
      case "mse-state-result" -> {
        JSONObject state = m.optJSONObject("state");
        // Several frames answer; the one that has a player wins over one that has none.
        if (state != null && (!state.isNull("player") || playerState == null || playerState.isNull("player"))) {
          playerState = state;
          playerStateAt = android.os.SystemClock.elapsedRealtime();
        }
      }
      default -> {}
    }
  }

  private static final class Pieces {
    final byte[][] parts;
    int received;

    Pieces(int n) {
      parts = new byte[n][];
    }
  }

  private void data(JSONObject m) {
    if (stopped || failure != null) return;
    try {
      int parts = m.optInt("parts", 1), part = m.optInt("part");
      if (parts < 1 || parts > 4096 || part < 0 || part >= parts) return;
      String sb = m.optString("frame") + m.optInt("sb"), key = sb + ":" + m.optInt("seq");
      byte[] chunk = Base64.getDecoder().decode(m.optString("data"));
      Pieces p = pieces.computeIfAbsent(key, k -> new Pieces(parts));
      if (p.parts.length != parts || p.parts[part] != null) return;
      p.parts[part] = chunk;
      if (++p.received < parts) return;
      pieces.remove(key);
      ByteArrayOutputStream all = new ByteArrayOutputStream();
      for (byte[] b : p.parts) all.write(b);
      double pos = m.optDouble("pos", -1), dur = m.optDouble("dur", -1);
      if (pos > position) position = pos;
      if (dur > 0) duration = dur;
      Track track = tracks.get(sb);
      if (track == null && alias.containsKey(sb)) track = tracks.get(alias.get(sb));
      if (track == null && round > 0) {
        if (claimedRound != round) {
          claimed.clear();
          claimedRound = round;
        }
        String earlier = continuing(tracks, claimed, m.optString("mime"));
        if (earlier != null) {
          alias.put(sb, earlier);
          claimed.add(earlier);
          track = tracks.get(earlier);
        }
      }
      if (track == null) {
        track = new Track(new File(dir, "sb" + tracks.size() + ".bin"), m.optString("mime"));
        tracks.put(sb, track);
      }
      track.add(all.toByteArray(), m.optBoolean("init"), m.optInt("seq"));
      if (track.height > height) height = track.height;
      appends++;
      bytes += all.size();
    } catch (IOException e) {
      failure = e;
    } catch (RuntimeException ignored) {
      // A malformed message is dropped; the remaining appends still form a file.
    }
  }

  // ------------------------------------------------------------------ why a capture stalled

  private final long createdAt = android.os.SystemClock.elapsedRealtime();
  /** The page's last answer to mse-state (see mse_capture.js state()) and when it came. */
  private volatile JSONObject playerState;
  private volatile long playerStateAt;
  /** HTTP failures (400+) of the player's own media requests during this capture, by status. */
  private final Map<Integer, int[]> requestFailures = new TreeMap<>();
  private final org.json.JSONArray stalls = new org.json.JSONArray();

  /**
   * A media request of the page's player failed with this status (reported once per host and
   * status per frame by the extension). Kept by the running capture: count, first and last time
   * (seconds after the capture started).
   */
  public static void requestFailed(int status) {
    MseCapture capture;
    synchronized (MseCapture.class) {
      capture = active;
    }
    if (capture == null || capture.stopped || status < 400) return;
    int at = (int) ((android.os.SystemClock.elapsedRealtime() - capture.createdAt) / 1000);
    synchronized (capture.requestFailures) {
      int[] c = capture.requestFailures.computeIfAbsent(status, k -> new int[] {0, at, at});
      c[0]++;
      c[2] = at;
    }
  }

  /** Player requests of this capture's page that failed with no status, by error name. */
  private final Map<String, int[]> requestErrors = new TreeMap<>();

  /**
   * A media or XHR request of a page failed without an HTTP status (timeout, reset, aborted...).
   * Kept by the running capture when it is on that page: count, first and last time.
   */
  public static void requestError(Object session, String error) {
    MseCapture capture;
    synchronized (MseCapture.class) {
      capture = active;
    }
    if (capture == null || capture.stopped || session == null || capture.session != session) return;
    String name = error == null || error.isEmpty() ? "UNKNOWN" : error;
    int at = (int) ((android.os.SystemClock.elapsedRealtime() - capture.createdAt) / 1000);
    synchronized (capture.requestErrors) {
      if (capture.requestErrors.size() >= 16 && !capture.requestErrors.containsKey(name)) return;
      int[] c = capture.requestErrors.computeIfAbsent(name, k -> new int[] {0, at, at});
      c[0]++;
      c[2] = at;
    }
  }

  private org.json.JSONArray failuresJson() throws org.json.JSONException {
    org.json.JSONArray out = new org.json.JSONArray();
    synchronized (requestFailures) {
      for (Map.Entry<Integer, int[]> e : requestFailures.entrySet())
        out.put(new JSONObject().put("status", e.getKey()).put("count", e.getValue()[0])
            .put("firstS", e.getValue()[1]).put("lastS", e.getValue()[2]));
    }
    synchronized (requestErrors) {
      for (Map.Entry<String, int[]> e : requestErrors.entrySet())
        out.put(new JSONObject().put("error", e.getKey()).put("count", e.getValue()[0])
            .put("firstS", e.getValue()[1]).put("lastS", e.getValue()[2]));
    }
    return out;
  }

  /**
   * Records why the data stopped: {@code context} (what the app saw: wait, device and connection
   * state, what it does next) with the page player's last reported state and the request
   * failures so far. At most 8 entries; kept in the capture report.
   */
  public void noteStall(JSONObject context) {
    try {
      long now = android.os.SystemClock.elapsedRealtime();
      context.put("atS", (now - createdAt) / 1000).put("bytes", bytes).put("position", position);
      JSONObject state = playerState;
      if (state != null) context.put("page", state).put("pageStateAgeS", (now - playerStateAt) / 1000);
      else context.put("page", JSONObject.NULL);
      context.put("requestFailures", failuresJson());
      synchronized (stalls) {
        if (stalls.length() < 8) stalls.put(context);
      }
    } catch (Exception ignored) {
    }
  }

  private void diagnostics(JSONObject report) throws org.json.JSONException {
    synchronized (stalls) {
      if (stalls.length() > 0) report.put("stalls", new org.json.JSONArray(stalls.toString()));
    }
    org.json.JSONArray failures = failuresJson();
    if (failures.length() > 0) report.put("requestFailures", failures);
  }

  /**
   * The page is about to be opened again to go on from where its player stopped: buffers the
   * reopened page creates continue the tracks received so far instead of starting new ones.
   */
  public void resumed() {
    resumes++;
    round++;
  }

  /**
   * The earlier track a buffer of the reopened page continues: same type, not already taken by
   * another buffer of that page, the one with the most data. Null: a new track.
   */
  static String continuing(Map<String, Track> tracks, Set<String> claimed, String mime) {
    String type = mime.length() > 120 ? mime.substring(0, 120) : mime;
    String best = null;
    long most = -1;
    for (Map.Entry<String, Track> e : tracks.entrySet())
      if (!claimed.contains(e.getKey()) && e.getValue().mime.equals(type) && e.getValue().written > most) {
        best = e.getKey();
        most = e.getValue().written;
      }
    return best;
  }

  /** Stops receiving. The page keeps playing; its player is not touched further. */
  public void stop() {
    stopped = true;
  }

  /** True once stopped, finished or discarded: no more data is taken. */
  public boolean isStopped() {
    return stopped;
  }

  /**
   * Waits for queued appends, then builds and publishes the file. Runs off the main thread. Every
   * outcome keeps a capture report ({@link #report()}; no URLs, no data).
   */
  public Saved finish(TransferControl control) throws Exception {
    return finish(control, false);
  }

  /**
   * As above; with {@code requireComplete} nothing is saved unless the received fragments cover
   * the whole video without a hole (the save queue then tries the page again).
   */
  public Saved finish(TransferControl control, boolean requireComplete) throws Exception {
    stopped = true;
    io.submit(() -> {}).get(5, TimeUnit.MINUTES);
    io.shutdown();
    JSONObject report = new JSONObject();
    try {
      report.put("kind", "mse-capture").put("hooked", hooked).put("sources", sources)
          .put("appends", appends).put("bytes", bytes).put("ended", ended)
          .put("encrypted", encrypted).put("position", position).put("duration", duration)
          .put("resumes", resumes);
      diagnostics(report);
      if (failure != null) throw failure;
      if (encrypted) throw new CaptureException("DRM으로 보호된 영상이라 저장할 수 없습니다.");
      List<Track> ordered = new ArrayList<>(tracks.values());
      ordered.sort(Comparator.comparingInt(t -> t.video ? 0 : 1));
      List<File> files = new ArrayList<>();
      org.json.JSONArray trackReports = new org.json.JSONArray();
      for (Track track : ordered) {
        File out = track.build();
        JSONObject r = track.report();
        r.put("built", out != null);
        if (out != null) {
          r.put("builtBytes", out.length());
          r.put("extractor", Remux.describe(out));
          files.add(out);
        }
        trackReports.put(r);
      }
      report.put("tracks", trackReports);
      String missing = files.isEmpty() ? null : missing(ordered);
      report.put("coverage", missing == null ? "COMPLETE" : missing);
      if (missing != null && requireComplete)
        throw new CaptureException("영상 일부 구간을 받지 못했습니다 (" + missing + ").", "INCOMPLETE");
      if (files.isEmpty())
        throw new CaptureException(
            hooked
                ? "플레이어가 받은 영상 데이터가 없습니다. 저장을 켠 뒤 영상을 재생해 주세요."
                : "이 페이지의 플레이어에서 데이터를 받을 수 없었습니다(MSE 재생이 아닙니다).");
      control.check();
      File output = new File(dir, "capture.mp4");
      try {
        Remux.Result mux = Remux.mux(files, output, control);
        report.put("mux", mux.toJson());
        PostProcessor.inspect(output, 0, false, false);
        report.put("result", "MUXED");
        return publish(output, "video/mp4", ".mp4", false);
      } catch (TransferControl.Stopped stopped) {
        throw stopped;
      } catch (Exception muxFailure) {
        report.put("muxError", muxFailure.getClass().getSimpleName() + ": " + safe(muxFailure.getMessage()));
      }
      // The track files are already playable fragmented MP4 (init + fragments). Keep the video one
      // (or the only one) as is rather than losing the capture.
      File keep = files.get(0);
      report.put("result", "RAW_TRACK");
      return publish(keep, ordered.get(0).video || files.size() == 1 ? "video/mp4" : "audio/mp4",
          ".mp4", true);
    } catch (Exception e) {
      try {
        report.put("result", "FAILED").put("error", e.getClass().getSimpleName() + ": " + safe(e.getMessage()));
      } catch (Exception ignored) {
      }
      throw e;
    } finally {
      keepReport(report);
      deleteTree(dir);
      synchronized (MseCapture.class) {
        if (active == this) active = null;
      }
    }
  }

  /**
   * Whether every built track covers the video: no hole between its fragments and, with a known
   * length, a span from the first to the end of the last fragment as long as the video. Null when
   * complete (or not checkable: no fragment times), else what is missing.
   */
  String missing(List<Track> built) {
    for (Track t : built) {
      if (t.coveredSeconds < 0) continue;
      if (t.holeSeconds > 0) return String.format(Locale.ROOT, "HOLE_%.1fs", t.holeSeconds);
      double tolerance = Math.max(3.0, 2 * t.stepSeconds);
      if (duration > 0 && t.coveredSeconds < duration - tolerance)
        return String.format(Locale.ROOT, "SHORT_%.1fs_OF_%.1fs", t.coveredSeconds, duration);
    }
    return null;
  }

  private static String safe(String message) {
    return String.valueOf(message).replaceAll("[a-z][a-z0-9+.-]*://\\S+", "<url>").replaceAll("/[^\\s]+", "<path>");
  }

  /** Device facts added to the report (no addresses, no data). */
  private void keepReport(JSONObject report) {
    try {
      report.put("app", com.adownloader.app.BuildConfig.VERSION_NAME).put("android", android.os.Build.VERSION.SDK_INT)
          .put("model", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL);
    } catch (Exception ignored) {
    }
    lastReport = report;
  }

  private volatile JSONObject lastReport;

  /**
   * The capture's diagnostic report (kept with its downloads-tab entry and saved only when the user
   * asks for the diagnostic file): the build report once finished, else the counters so far.
   */
  public JSONObject report() {
    JSONObject done = lastReport;
    if (done != null) return done;
    JSONObject o = new JSONObject();
    try {
      o.put("kind", "mse-capture").put("hooked", hooked).put("sources", sources).put("appends", appends)
          .put("bytes", bytes).put("ended", ended).put("encrypted", encrypted).put("position", position)
          .put("duration", duration).put("queued", queued).put("resumes", resumes)
          .put("result", "NOT_FINISHED");
      diagnostics(o);
    } catch (Exception ignored) {
    }
    return o;
  }

  /** Drops everything without saving. */
  public void discard() {
    stopped = true;
    io.shutdownNow();
    deleteTree(dir);
    synchronized (MseCapture.class) {
      if (active == this) active = null;
    }
  }

  private Saved publish(File source, String mime, String extension, boolean raw) throws IOException {
    ContentResolver resolver = context.getContentResolver();
    String name = freeName(context, fileName(title).replaceAll("\\.mp4$", extension), null);
    ContentValues values = new ContentValues();
    values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
    values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
    values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/Adownloader");
    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
    Uri uri =
        resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
    if (uri == null) throw new IOException("저장소에 파일을 만들지 못했습니다.");
    try {
      try (InputStream in = new FileInputStream(source);
          OutputStream out = resolver.openOutputStream(uri, "w")) {
        if (out == null) throw new IOException("no output stream");
        byte[] buffer = new byte[1 << 16];
        for (int n; (n = in.read(buffer)) != -1; ) out.write(buffer, 0, n);
      }
      ContentValues done = new ContentValues();
      done.put(MediaStore.MediaColumns.IS_PENDING, 0);
      resolver.update(uri, done, null, null);
    } catch (IOException | RuntimeException e) {
      try {
        resolver.delete(uri, null, null);
      } catch (RuntimeException ignored) {
      }
      throw e instanceof IOException io ? io : new IOException(e);
    }
    try (Cursor c =
        resolver.query(uri, new String[] {MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
      if (c != null && c.moveToFirst()) name = c.getString(0);
    } catch (RuntimeException ignored) {
    }
    rescan(context, uri);
    return new Saved(uri, name, source.length(), raw);
  }

  /**
   * Asks the media scanner to read the saved file again, so the device's file lists show its real
   * size and date (not 0 B / 1970) after it was written or renamed.
   */
  public static void rescan(Context context, Uri uri) {
    String path = null;
    try (Cursor c =
        context.getContentResolver().query(uri, new String[] {MediaStore.MediaColumns.DATA}, null, null, null)) {
      if (c != null && c.moveToFirst()) path = c.getString(0);
    } catch (RuntimeException unreadable) {
      return;
    }
    if (path == null || path.isEmpty()) return;
    try {
      android.media.MediaScannerConnection.scanFile(
          context.getApplicationContext(), new String[] {path}, new String[] {"video/mp4"}, null);
    } catch (RuntimeException ignored) {
    }
  }

  /** The numbered form of a taken name: "제목.mp4", then "제목 (2).mp4", "제목 (3).mp4", ... */
  public static String numbered(String name, int n) {
    if (n <= 1) return name;
    int dot = name.lastIndexOf('.');
    String base = dot > 0 ? name.substring(0, dot) : name, ext = dot > 0 ? name.substring(dot) : "";
    return base + " (" + n + ")" + ext;
  }

  /**
   * The first of {@code name}, "name (2)", "name (3)", ... not used by another file in
   * Movies/Adownloader ({@code self}, the file being renamed, does not count).
   */
  public static String freeName(Context context, String name, Uri self) {
    ContentResolver resolver = context.getContentResolver();
    long selfId = -1;
    try {
      if (self != null) selfId = android.content.ContentUris.parseId(self);
    } catch (RuntimeException notNumbered) {
    }
    for (int n = 1; n < 1000; n++) {
      String candidate = numbered(name, n);
      boolean taken = false;
      try (Cursor c =
          resolver.query(
              MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
              new String[] {MediaStore.MediaColumns._ID},
              MediaStore.MediaColumns.DISPLAY_NAME
                  + "=? AND "
                  + MediaStore.MediaColumns.RELATIVE_PATH
                  + " LIKE ?",
              new String[] {candidate, "Movies/Adownloader%"},
              null)) {
        while (c != null && c.moveToNext()) if (c.getLong(0) != selfId) taken = true;
      } catch (RuntimeException unreadable) {
        return candidate;
      }
      if (!taken) return candidate;
    }
    return name;
  }

  /**
   * The saved file's name: the post title as it is (a taken name gets " (2)", " (3)"), so
   * copies of one post line up. Without a usable title, a dated generic name.
   */
  public static String fileName(String title) {
    String base =
        title == null || title.contains("://")
            ? ""
            : title.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
    base = base.replaceAll("^[.\\s]+|[.\\s]+$", "");
    byte[] utf8 = base.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    if (utf8.length > 150) {
      int end = 150;
      while (end > 0 && (utf8[end] & 0xC0) == 0x80) end--;
      base = new String(utf8, 0, end, java.nio.charset.StandardCharsets.UTF_8).trim();
    }
    if (!base.isEmpty()) return base + ".mp4";
    String stamp =
        new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT).format(new Date());
    return "재생 저장_" + stamp + ".mp4";
  }

  static void deleteTree(File f) {
    if (f == null || !f.exists()) return;
    File[] children = f.listFiles();
    if (children != null) for (File c : children) deleteTree(c);
    //noinspection ResultOfMethodCallIgnored
    f.delete();
  }

  /** One SourceBuffer: its init segments (by generation) and its media fragments on disk. */
  static final class Track {
    record Entry(long offset, int length, int generation, long tfdt, int seq) {}

    final File file;
    final boolean mp4, video;
    final List<byte[]> inits = new ArrayList<>();
    final List<Entry> entries = new ArrayList<>();
    int generation = -1, height;
    long written;

    Track(File file, String mime) {
      this.file = file;
      String m = mime.toLowerCase(Locale.ROOT);
      this.mp4 = !m.contains("mp2t") && !m.contains("webm");
      this.video = m.startsWith("video/") && !(m.contains("mp4a") && !m.contains("avc") && !m.contains("hvc") && !m.contains("hev") && !m.contains("av01") && !m.contains("vp"));
      this.mime = mime.length() > 120 ? mime.substring(0, 120) : mime;
    }

    void add(byte[] data, boolean init, int seq) throws IOException {
      byte[] media = data;
      if (init || Fmp4.startsWithInit(data)) {
        int moof = mp4 ? Fmp4.firstBox(data, "moof") : -1;
        byte[] head = moof > 0 ? Arrays.copyOf(data, moof) : data;
        int found = -1;
        for (int i = 0; i < inits.size(); i++) if (Arrays.equals(inits.get(i), head)) found = i;
        if (found < 0) {
          inits.add(head);
          found = inits.size() - 1;
          if (mp4) height = Math.max(height, Fmp4.height(head));
        }
        generation = found;
        if (moof <= 0) return;
        media = Arrays.copyOfRange(data, moof, data.length);
      }
      if (generation < 0) {
        // Media before any init (capture joined mid-stream on a non-fMP4 container): keep it in
        // arrival order under an empty init.
        inits.add(new byte[0]);
        generation = inits.size() - 1;
      }
      try (FileOutputStream out = new FileOutputStream(file, true)) {
        out.write(media);
      }
      entries.add(new Entry(written, media.length, generation, mp4 ? Fmp4.tfdt(media) : -1, seq));
      written += media.length;
    }

    String mime = "";
    int lastChosen;
    /** From the last build: seconds from the first fragment to the end of the last, the largest
     * hole between fragments, and the usual fragment length; -1 / 0 when not measurable. */
    double coveredSeconds = -1, holeSeconds, stepSeconds;

    JSONObject report() throws org.json.JSONException {
      long first = Long.MAX_VALUE, last = Long.MIN_VALUE;
      int timed = 0;
      for (Entry e : entries)
        if (e.tfdt >= 0) {
          timed++;
          first = Math.min(first, e.tfdt);
          last = Math.max(last, e.tfdt);
        }
      return new JSONObject()
          .put("mime", mime)
          .put("mp4", mp4)
          .put("video", video)
          .put("fragments", entries.size())
          .put("bytes", written)
          .put("initGenerations", inits.size())
          .put("initBytes", inits.isEmpty() ? 0 : inits.get(inits.size() - 1).length)
          .put("timedFragments", timed)
          .put("tfdtFirst", timed == 0 ? -1 : first)
          .put("tfdtLast", timed == 0 ? -1 : last)
          .put("chosenFragments", lastChosen)
          .put("coveredSeconds", coveredSeconds)
          .put("holeSeconds", holeSeconds)
          .put("stepSeconds", stepSeconds);
    }

    /** Coverage of the chosen fragments (ordered by time), in seconds. */
    void measure(List<Entry> chosen, long timescale) {
      coveredSeconds = -1;
      holeSeconds = 0;
      stepSeconds = 0;
      if (timescale <= 0 || chosen.size() < 2) return;
      long[] steps = new long[chosen.size() - 1];
      for (int i = 1; i < chosen.size(); i++) steps[i - 1] = chosen.get(i).tfdt - chosen.get(i - 1).tfdt;
      long[] sorted = steps.clone();
      Arrays.sort(sorted);
      long step = sorted[sorted.length / 2];
      if (step <= 0) return;
      stepSeconds = step / (double) timescale;
      for (long d : steps)
        if (d > step * 1.8 && (d - step) / (double) timescale > 1.0)
          holeSeconds = Math.max(holeSeconds, (d - step) / (double) timescale);
      coveredSeconds = (chosen.get(chosen.size() - 1).tfdt + step - chosen.get(0).tfdt) / (double) timescale;
    }

    /** Init + fragments of the generation with the most data, ordered and de-duplicated. */
    File build() throws IOException {
      if (entries.isEmpty()) return null;
      Map<Integer, Long> size = new HashMap<>();
      for (Entry e : entries) size.merge(e.generation, (long) e.length, Long::sum);
      int best = Collections.max(size.entrySet(), Map.Entry.comparingByValue()).getKey();
      List<Entry> chosen = new ArrayList<>();
      for (Entry e : entries) if (e.generation == best) chosen.add(e);
      boolean timed = mp4 && chosen.stream().allMatch(e -> e.tfdt >= 0);
      if (timed) {
        // A seek makes the player append the same fragment again; keep the latest copy.
        Map<Long, Entry> byTime = new TreeMap<>();
        for (Entry e : chosen) byTime.put(e.tfdt, e);
        chosen = new ArrayList<>(byTime.values());
      }
      lastChosen = chosen.size();
      measure(timed ? chosen : List.of(), mp4 ? Fmp4.timescale(inits.get(best)) : 0);
      File out = new File(file.getPath() + ".track" + (mp4 ? ".mp4" : ".ts"));
      try (RandomAccessFile in = new RandomAccessFile(file, "r");
          FileOutputStream os = new FileOutputStream(out)) {
        os.write(inits.get(best));
        byte[] buffer = new byte[1 << 16];
        for (Entry e : chosen) {
          in.seek(e.offset);
          int left = e.length;
          while (left > 0) {
            int n = in.read(buffer, 0, Math.min(buffer.length, left));
            if (n < 0) throw new EOFException();
            os.write(buffer, 0, n);
            left -= n;
          }
        }
      }
      return out;
    }
  }
}
