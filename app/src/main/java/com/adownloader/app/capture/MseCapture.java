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
      boolean encrypted, boolean hooked) {}

  public record Saved(Uri uri, String name, long bytes, boolean raw) {}

  public static final class CaptureException extends Exception {
    CaptureException(String message) {
      super(message);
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

  /** Called by the extension bridge for every mse-* message of a content port. */
  public static void receive(Object session, JSONObject message) {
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
  private volatile IOException failure;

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
    return new Stats(bytes, appends, position, duration, sources, ended, encrypted, hooked);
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
      if (track == null) {
        track = new Track(new File(dir, "sb" + tracks.size() + ".bin"), m.optString("mime"));
        tracks.put(sb, track);
      }
      track.add(all.toByteArray(), m.optBoolean("init"), m.optInt("seq"));
      appends++;
      bytes += all.size();
    } catch (IOException e) {
      failure = e;
    } catch (RuntimeException ignored) {
      // A malformed message is dropped; the remaining appends still form a file.
    }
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
   * outcome also leaves a capture report in Download/ADownloader/Diagnostics (no URLs, no data).
   */
  public Saved finish(TransferControl control) throws Exception {
    stopped = true;
    io.submit(() -> {}).get(5, TimeUnit.MINUTES);
    io.shutdown();
    JSONObject report = new JSONObject();
    try {
      report.put("kind", "mse-capture").put("hooked", hooked).put("sources", sources)
          .put("appends", appends).put("bytes", bytes).put("ended", ended)
          .put("encrypted", encrypted).put("position", position).put("duration", duration);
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
      writeReport(report);
      deleteTree(dir);
      synchronized (MseCapture.class) {
        if (active == this) active = null;
      }
    }
  }

  private static String safe(String message) {
    return String.valueOf(message).replaceAll("[a-z][a-z0-9+.-]*://\\S+", "<url>").replaceAll("/[^\\s]+", "<path>");
  }

  private void writeReport(JSONObject report) {
    try {
      report.put("app", com.adownloader.app.BuildConfig.VERSION_NAME).put("android", android.os.Build.VERSION.SDK_INT)
          .put("model", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL);
      String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
      File file = new File(context.getCacheDir(), "Adownloader-Capture-" + stamp + ".json");
      try (Writer w = new OutputStreamWriter(new FileOutputStream(file), java.nio.charset.StandardCharsets.UTF_8)) {
        w.write(report.toString(2));
      }
      lastReport = com.adownloader.app.ui.DiagnosticDownloads.save(context, file).name();
      //noinspection ResultOfMethodCallIgnored
      file.delete();
    } catch (Exception ignored) {
      lastReport = null;
    }
  }

  private volatile String lastReport;

  /** File name of the capture report saved in Download/ADownloader/Diagnostics, or null. */
  public String reportName() {
    return lastReport;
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
    String name = fileName(title).replaceAll("\\.mp4$", extension);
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
    return new Saved(uri, name, source.length(), raw);
  }

  static String fileName(String title) {
    String base =
        title.contains("://")
            ? ""
            : title.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
    if (base.isEmpty()) base = "재생 저장";
    byte[] utf8 = base.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    if (utf8.length > 150) {
      int end = 150;
      while (end > 0 && (utf8[end] & 0xC0) == 0x80) end--;
      base = new String(utf8, 0, end, java.nio.charset.StandardCharsets.UTF_8).trim();
    }
    String stamp =
        new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT).format(new Date());
    return base + "_" + stamp + ".mp4";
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
    int generation = -1;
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
          .put("chosenFragments", lastChosen);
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
