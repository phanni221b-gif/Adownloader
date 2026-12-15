package com.adownloader.app.merge;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.*;
import com.adownloader.app.download.TransferControl;
import java.io.*;
import java.util.*;
import org.json.*;

/**
 * One merge, start to finish, independent of downloads and of the network:
 *
 * <ol>
 *   <li>ANALYZE every input (codec, format, timing, rotation, container);
 *   <li>PLAN stream copy or a compatibility re-encode according to the mode;
 *   <li>STORAGE_CHECK free space for the output (and the temporary file of a re-encode);
 *   <li>MERGE into an unpublished output (MediaStore pending row or a document);
 *   <li>VERIFY the output; only then
 *   <li>SAVE (publish) it, and DELETE_SOURCES only if the user asked and verification passed.
 * </ol>
 *
 * Inputs are never modified. On any failure or cancel the unpublished output and temporary files
 * are removed. {@link #report} collects stage timings and facts for diagnostics (no names or paths).
 */
public final class MergeEngine {
  public interface Listener {
    void stage(MergeException.Stage stage, String phase, int percent);

    /** The unpublished output now exists (recorded so a killed process can remove it later). */
    default void created(Uri output) {}
  }

  /** Where the result goes: a MediaStore folder (relative path) or a folder the user picked. */
  public static final class Destination {
    public final String relativePath;
    public final Uri tree;

    private Destination(String relativePath, Uri tree) {
      this.relativePath = relativePath;
      this.tree = tree;
    }

    public static Destination mediaStore(String relativePath) {
      String path = relativePath == null || relativePath.isBlank() ? "Movies/Adownloader/" : relativePath.trim();
      if (!path.endsWith("/")) path += "/";
      return new Destination(path, null);
    }

    public static Destination tree(Uri tree) {
      return new Destination(null, tree);
    }

    public String describe() {
      return tree == null ? relativePath : "선택한 폴더";
    }
  }

  public static final class Request {
    public final List<Uri> inputs = new ArrayList<>();
    public MergePlanner.Mode mode = MergePlanner.Mode.AUTO;
    public String fileName = "";
    public Destination destination = Destination.mediaStore(null);
    public boolean deleteSources;
    public File workDirectory;
    /** Test hook: overrides the free-space reading (bytes). */
    public java.util.function.LongSupplier freeSpace;
    /** Test hook: runs before each publish attempt (1, 2, 3) and may throw to imitate the provider. */
    public java.util.function.IntConsumer beforePublish;
    /** Test hook: runs before the re-encode and may throw to imitate a device codec failure. */
    public Callable0 beforeTranscode;
    /** Test hook: the re-encode with the device's own codecs stalls, so the software one runs. */
    public boolean stallDeviceCodecs;
  }

  /** A test hook that may throw. */
  public interface Callable0 {
    void run() throws Exception;
  }

  public static final class Result {
    public Uri output;
    public String name;
    public long bytes, durationMs;
    public MergePlanner.Method method;
    public int deletedSources, keptSources;
  }

  /** Margin kept free on the device beyond the planned output. */
  static final long RESERVE = 64L * 1024 * 1024;

  private final Context context;
  public final JSONObject report = new JSONObject();
  private final JSONObject timings = new JSONObject();
  private MergeException.Stage stage = MergeException.Stage.ANALYZE;
  private long stageStarted;

  public MergeEngine(Context context) {
    this.context = context.getApplicationContext();
  }

  public Result run(Request request, Listener listener, TransferControl control) throws Exception {
    Uri output = null;
    File temp = null;
    boolean published = false;
    try {
      report.put("inputs", request.inputs.size()).put("mode", request.mode.name()).put("timingsMs", timings);
      int swept = sweepLeftovers(context, LEFTOVER_AGE_MS);
      if (swept > 0) report.put("sweptLeftovers", swept);
      // 1. Analyze.
      begin(MergeException.Stage.ANALYZE, listener, "영상 정보 분석 중", 0);
      List<ClipInfo> clips = new ArrayList<>();
      JSONArray clipFacts = new JSONArray();
      for (int i = 0; i < request.inputs.size(); i++) {
        control.check();
        ClipInfo clip;
        try {
          clip = MediaAnalyzer.analyze(context, request.inputs.get(i), i);
        } catch (Exception unreadable) {
          report.put("unreadableInput", i + 1);
          throw new MergeException(MergeException.Stage.ANALYZE, "SOURCE_UNREADABLE_" + (i + 1), unreadable);
        }
        clips.add(clip);
        clipFacts.put(clip.toJson());
        listener.stage(stage, "영상 정보 분석 중 (" + (i + 1) + "/" + request.inputs.size() + ")", (i + 1) * 10 / request.inputs.size());
      }
      report.put("clips", clipFacts);
      JSONArray timestamps = new JSONArray();
      for (ClipInfo c : clips)
        for (String issue : c.timestampIssues) timestamps.put((c.index + 1) + ":" + issue);
      report.put("timestampIssues", timestamps);

      // 2. Plan.
      begin(MergeException.Stage.PLAN, listener, "병합 방식 결정 중", 10);
      MergePlanner.Plan plan = MergePlanner.plan(clips, request.mode);
      report.put("plan", plan.toJson());
      if (plan.refused) throw new MergeException(MergeException.Stage.PLAN, plan.refusal);

      // 3. Storage.
      begin(MergeException.Stage.STORAGE_CHECK, listener, "저장 공간 확인 중", 11);
      long free = free(request);
      long required =
          plan.method != MergePlanner.Method.TRANSCODE
              ? plan.estimatedBytes + plan.estimatedBytes / 50 + RESERVE
              // The re-encode writes a temporary file first, then copies it to the destination.
              : plan.estimatedBytes * 3 + RESERVE;
      report.put("storage", new JSONObject().put("requiredBytes", required).put("availableBytes", free));
      if (free >= 0 && free < required)
        throw new MergeException(MergeException.Stage.STORAGE_CHECK, "STORAGE_INSUFFICIENT");

      // 4. Merge.
      begin(MergeException.Stage.MERGE, listener, plan.method == MergePlanner.Method.STREAM_COPY ? "무손실 병합 중" : plan.method == MergePlanner.Method.JOIN ? "단순 이어붙이기 중" : "호환성 병합(재인코딩) 중", 12);
      String name = fileName(request.fileName);
      output = create(request.destination, name);
      listener.created(output);
      MergeVerifier.Expectation expectation = new MergeVerifier.Expectation();
      expectation.audio = plan.method == MergePlanner.Method.TRANSCODE ? plan.audio : clips.get(0).hasAudio;
      expectation.streamCopy = plan.method != MergePlanner.Method.TRANSCODE;
      long totalInput = 0;
      for (ClipInfo c : clips) totalInput += Math.max(1, c.fileBytes);
      final long inputBytes = totalInput;
      if (plan.method == MergePlanner.Method.STREAM_COPY || plan.method == MergePlanner.Method.JOIN) {
        copyClips(request, clips, output, expectation, control, listener, inputBytes, plan.method == MergePlanner.Method.JOIN);
      } else {
        File work = request.workDirectory != null ? request.workDirectory : new File(context.getFilesDir(), "merge-work");
        if (!work.isDirectory() && !work.mkdirs()) throw new MergeException(MergeException.Stage.MERGE, "WORK_DIRECTORY");
        temp = new File(work, "merge-" + System.nanoTime() + ".mp4");
        JSONObject facts;
        JSONObject transcodeFacts = new JSONObject();
        // Filled while the re-encode runs, so a failure still shows its attempts and codecs.
        report.put("transcode", transcodeFacts);
        try {
          if (request.beforeTranscode != null) request.beforeTranscode.run();
          facts =
              TranscodeMerger.merge(
                  context,
                  request.inputs,
                  clips,
                  plan,
                  temp,
                  transcodeFacts,
                  request.stallDeviceCodecs,
                  control,
                  percent -> listener.stage(MergeException.Stage.MERGE, "호환성 병합(재인코딩) 중", 12 + percent * 70 / 100));
        } catch (TransferControl.Stopped stopped) {
          throw stopped;
        } catch (Exception failed) {
          String code = failed instanceof MergeException ? ((MergeException) failed).code : "UNEXPECTED_" + failed.getClass().getSimpleName();
          if (!plan.joinFallback || MergeException.noSpace(failed) || code.startsWith("STORAGE")) throw failed;
          // A cancel that surfaced as a re-encode error stops here instead of starting a join.
          control.check();
          // The re-encode failed on this device; the clips can still be put one after another as
          // they are (no re-encoding). The result says so; the reason is kept for diagnostics.
          report.put(
              "fallback",
              new JSONObject().put("from", "TRANSCODE").put("to", "JOIN").put("reason", code).put("detail", describe(failed, request.fileName)));
          if (temp.exists() && !temp.delete()) temp.deleteOnExit();
          temp = null;
          plan.method = MergePlanner.Method.JOIN;
          report.put("plan", plan.toJson());
          expectation.audio = clips.get(0).hasAudio;
          expectation.streamCopy = true;
          listener.stage(MergeException.Stage.MERGE, "재인코딩 실패 · 단순 이어붙이기로 병합 중", 12);
          copyClips(request, clips, output, expectation, control, listener, inputBytes, true);
          facts = null;
        }
        if (facts != null) {
          report.put("transcode", facts);
          long at = 0;
          for (ClipInfo c : clips) {
            expectation.starts.add(at);
            expectation.lengths.add(c.durationUs);
            at += c.durationUs;
          }
          expectation.durationUs = at;
          // Copy the finished file to the destination (streamed).
          listener.stage(MergeException.Stage.MERGE, "결과 파일 저장 중", 83);
          copy(temp, output, control, request);
        }
      }

      // 5. Verify.
      begin(MergeException.Stage.VERIFY, listener, "결과 파일 검증 중", 88);
      JSONObject verification = MergeVerifier.verify(context, output, expectation);
      report.put("verification", verification);

      // 6. Publish.
      begin(MergeException.Stage.SAVE, listener, "저장 완료 처리 중", 95);
      long writtenBytes = length(output);
      Uri saved = publish(output, name, request, listener);
      if (!saved.equals(output)) {
        // The verified file was written again under a short name; the unpublished first copy goes.
        discard(output);
        output = saved;
      }
      published = true;
      Result result = new Result();
      result.output = output;
      result.method = plan.method;
      result.name = displayName(output, name);
      // The media index fills in size and date from a scan; without it file apps can list the
      // result as 0 B from 1970, or miss it.
      scan(output);
      result.bytes = Math.max(MediaAnalyzer.size(context, output), length(output));
      result.durationMs = expectation.durationUs / 1000;
      report.put("outputBytes", result.bytes).put("outputDurationMs", result.durationMs);

      // 7. Optional: remove the originals, only now that the result is verified and published.
      if (request.deleteSources && plan.method == MergePlanner.Method.JOIN) {
        // A plain join plays on Android's own player but not on every player: the originals stay.
        report.put("sourcesKept", "JOIN_MAY_NOT_PLAY_EVERYWHERE");
        result.keptSources = request.inputs.size();
        report.put("deletedSources", 0).put("keptSources", result.keptSources);
      } else if (request.deleteSources) {
        begin(MergeException.Stage.DELETE_SOURCES, listener, "원본 정리 중", 98);
        // The originals go only when the saved result is really there: as long as what was
        // verified, known to the media index, and readable as a video under its final name.
        String problem = confirmSaved(output, writtenBytes);
        if (problem != null) {
          report.put("sourcesKept", problem);
          result.keptSources = request.inputs.size();
        } else {
          for (Uri source : request.inputs) {
            if (deleteSource(source)) result.deletedSources++;
            else result.keptSources++;
          }
          // The result was named after the first clip, so the index gave it a "(1)" while that
          // clip still existed. With the originals gone it takes the plain name.
          if (result.keptSources == 0) result.name = rename(output, name, result.name);
        }
        report.put("deletedSources", result.deletedSources).put("keptSources", result.keptSources);
      }
      end();
      listener.stage(stage, "완료", 100);
      return result;
    } catch (TransferControl.Stopped stopped) {
      end();
      report.put("failedStage", stage.name()).put("failure", stopped.reason == TransferControl.Stop.CANCEL ? "CANCELED" : "INTERRUPTED");
      throw stopped;
    } catch (MergeException failure) {
      end();
      report.put("failedStage", failure.stage.name()).put("failure", failure.code);
      throw failure;
    } catch (Exception unexpected) {
      end();
      MergeException wrapped =
          new MergeException(stage, MergeException.noSpace(unexpected) ? "STORAGE_FULL" : "UNEXPECTED_" + unexpected.getClass().getSimpleName(), unexpected);
      report.put("failedStage", wrapped.stage.name()).put("failure", wrapped.code);
      report.put("failureDetail", describe(unexpected, request.fileName));
      throw wrapped;
    } finally {
      if (temp != null && temp.exists() && !temp.delete()) temp.deleteOnExit();
      if (output != null && !published) discard(output);
    }
  }

  private void begin(MergeException.Stage next, Listener listener, String phase, int percent) throws JSONException {
    end();
    stage = next;
    stageStarted = SystemClock.elapsedRealtime();
    listener.stage(next, phase, percent);
  }

  private void end() {
    if (stageStarted > 0)
      try {
        timings.put(stage.name(), timings.optLong(stage.name()) + SystemClock.elapsedRealtime() - stageStarted);
      } catch (JSONException impossible) {
      }
    stageStarted = 0;
  }

  /** Stream copy (or, with {@code join}, a plain join) of every clip into the output. */
  private void copyClips(
      Request request,
      List<ClipInfo> clips,
      Uri output,
      MergeVerifier.Expectation expectation,
      TransferControl control,
      Listener listener,
      long inputBytes,
      boolean join)
      throws Exception {
    String phase = join ? "단순 이어붙이기 중" : "무손실 병합 중";
    StreamCopyMerger.Timeline timeline;
    try (ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(output, "rw")) {
      if (fd == null) throw new MergeException(MergeException.Stage.MERGE, "OUTPUT_UNAVAILABLE");
      timeline =
          StreamCopyMerger.merge(
              context,
              request.inputs,
              clips,
              fd.getFileDescriptor(),
              control,
              new StreamCopyMerger.Listener() {
                public void progress(long read) {
                  listener.stage(MergeException.Stage.MERGE, phase, 12 + (int) Math.min(75, read * 75 / inputBytes));
                }

                public void checkSpace(long written) throws MergeException {
                  long now = free(request);
                  if (now >= 0 && now < RESERVE / 2)
                    throw new MergeException(MergeException.Stage.MERGE, "STORAGE_LOW_DURING_MERGE");
                }
              },
              join);
      if (timeline.sampleEntries != null) {
        // Each clip described by its own sample entry, so players that follow the MP4 rules (not
        // only those that read in-band parameter sets) switch configuration at each clip.
        try {
          StreamCopyMerger.describeClips(fd.getFileDescriptor(), timeline);
          report.put("sampleEntries", timeline.sampleEntries.size());
        } catch (java.io.IOException | RuntimeException failed) {
          // The file is left as the writer made it (in-band parameter sets only); still playable.
          report.put("sampleEntriesFailed", failed.getClass().getSimpleName() + ": " + failed.getMessage());
        }
      }
      fd.getFileDescriptor().sync();
    }
    expectation.starts.clear();
    expectation.lengths.clear();
    for (int i = 0; i < timeline.starts.size(); i++) {
      long start = timeline.starts.get(i);
      long end = i + 1 < timeline.starts.size() ? timeline.starts.get(i + 1) : timeline.endUs;
      expectation.starts.add(start);
      expectation.lengths.add(end - start);
    }
    expectation.durationUs = timeline.endUs;
    report.put("writtenSampleBytes", timeline.writtenBytes);
  }

  long free(Request request) {
    if (request.freeSpace != null) return request.freeSpace.getAsLong();
    try {
      return new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes();
    } catch (RuntimeException unavailable) {
      return -1;
    }
  }

  /** A safe ".mp4" file name from the user's text (a dated default when empty). */
  public static String fileName(String requested) {
    String name = requested == null ? "" : requested.trim().replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
    if (name.toLowerCase(Locale.ROOT).endsWith(".mp4")) name = name.substring(0, name.length() - 4);
    if (name.isBlank())
      name = "병합 영상 " + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
    // File systems limit a name to 255 bytes, not characters (a Korean character is 3 bytes), and
    // MediaStore adds a ".pending-<time>-" prefix and a " (n)" suffix: keep the stem to 150 bytes.
    name = clip(name, 150).replaceAll("[.\\s]+$", "");
    if (name.isBlank()) name = "병합 영상";
    return name + ".mp4";
  }

  /** At most {@code max} UTF-8 bytes of {@code text}, never splitting a character. */
  static String clip(String text, int max) {
    StringBuilder out = new StringBuilder();
    int bytes = 0;
    for (int at = 0; at < text.length(); ) {
      int cp = text.codePointAt(at);
      int size = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
      if (bytes + size > max) break;
      out.appendCodePoint(cp);
      bytes += size;
      at += Character.charCount(cp);
    }
    return out.toString();
  }

  private Uri create(Destination destination, String name) throws MergeException {
    try {
      if (destination.tree != null) {
        Uri parent =
            DocumentsContract.buildDocumentUriUsingTree(
                destination.tree, DocumentsContract.getTreeDocumentId(destination.tree));
        Uri doc = DocumentsContract.createDocument(context.getContentResolver(), parent, "video/mp4", name);
        if (doc == null) throw new MergeException(MergeException.Stage.MERGE, "OUTPUT_CREATE_FAILED");
        return doc;
      }
      ContentValues values = new ContentValues();
      values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
      values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
      values.put(MediaStore.MediaColumns.RELATIVE_PATH, destination.relativePath);
      values.put(MediaStore.MediaColumns.IS_PENDING, 1);
      Uri uri =
          context
              .getContentResolver()
              .insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
      if (uri == null) throw new MergeException(MergeException.Stage.MERGE, "OUTPUT_CREATE_FAILED");
      remember(context, uri);
      return uri;
    } catch (MergeException e) {
      throw e;
    } catch (Exception e) {
      throw new MergeException(MergeException.Stage.MERGE, "OUTPUT_CREATE_FAILED", e);
    }
  }

  private void copy(File source, Uri output, TransferControl control, Request request) throws Exception {
    try (InputStream in = new FileInputStream(source);
        OutputStream out = context.getContentResolver().openOutputStream(output, "wt")) {
      if (out == null) throw new MergeException(MergeException.Stage.MERGE, "OUTPUT_UNAVAILABLE");
      byte[] buffer = new byte[256 * 1024];
      long copied = 0, nextCheck = 0;
      for (int n; (n = in.read(buffer)) != -1; ) {
        control.check();
        out.write(buffer, 0, n);
        copied += n;
        if (copied >= nextCheck) {
          long now = free(request);
          if (now >= 0 && now < RESERVE / 2)
            throw new MergeException(MergeException.Stage.MERGE, "STORAGE_LOW_DURING_MERGE");
          nextCheck = copied + 32L * 1024 * 1024;
        }
      }
    } catch (IOException io) {
      if (MergeException.noSpace(io)) throw new MergeException(MergeException.Stage.MERGE, "STORAGE_FULL", io);
      throw io;
    }
  }

  /**
   * Makes the verified output visible and returns where it is. Clearing the pending flag makes
   * MediaProvider rename the file to its final name, which can fail on a device (a name the file
   * system or the provider refuses, a rename error). The verified result is not thrown away for
   * that: the provider is asked again with a short name, and if that fails too the file is written
   * once more as a new entry with a short name. Every attempt is recorded (without names or paths).
   */
  private Uri publish(Uri output, String name, Request request, Listener listener) throws Exception {
    if (!MediaStore.AUTHORITY.equals(output.getAuthority())) return output;
    JSONArray attempts = new JSONArray();
    report.put("publishAttempts", attempts);
    String stem = name.endsWith(".mp4") ? name.substring(0, name.length() - 4) : name;
    String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
    String shortName = (clip(stem, 60).trim().isEmpty() ? "병합 영상" : clip(stem, 60).trim()) + " " + stamp + ".mp4";
    for (int attempt = 1; attempt <= 3; attempt++) {
      Uri fresh = null;
      try {
        if (request.beforePublish != null) request.beforePublish.accept(attempt);
        Uri saved = output;
        if (attempt == 3) {
          fresh = create(Destination.mediaStore(request.destination.relativePath), "Adownloader " + stamp + ".mp4");
          saved = fresh;
          listener.created(fresh);
          copyEntry(output, fresh);
        }
        ContentValues done = new ContentValues();
        if (attempt == 2) done.put(MediaStore.MediaColumns.DISPLAY_NAME, shortName);
        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
        if (context.getContentResolver().update(saved, done, null, null) <= 0)
          throw new IllegalStateException("no row updated");
        forget(context, saved);
        attempts.put(new JSONObject().put("attempt", attempt).put("result", "OK"));
        report.put("publishedAs", attempt == 1 ? "NAME" : attempt == 2 ? "SHORT_NAME" : "NEW_ENTRY");
        return saved;
      } catch (TransferControl.Stopped stopped) {
        if (fresh != null) discard(fresh);
        throw stopped;
      } catch (Exception e) {
        if (fresh != null) discard(fresh);
        if (MergeException.noSpace(e)) throw new MergeException(MergeException.Stage.SAVE, "STORAGE_FULL", e);
        attempts.put(new JSONObject().put("attempt", attempt).put("result", describe(e, stem)));
        if (attempt == 3) throw new MergeException(MergeException.Stage.SAVE, "PUBLISH_FAILED", e);
      }
    }
    throw new MergeException(MergeException.Stage.SAVE, "PUBLISH_FAILED");
  }

  /** The stored length of an entry, read from the file itself (not from the media index). */
  private long length(Uri uri) {
    try (ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "r")) {
      return fd == null ? -1 : fd.getStatSize();
    } catch (Exception unavailable) {
      return -1;
    }
  }

  /** The file path of a media entry, or null. */
  private String path(Uri uri) {
    if (!MediaStore.AUTHORITY.equals(uri.getAuthority())) return null;
    try (Cursor c =
        context.getContentResolver().query(uri, new String[] {MediaStore.MediaColumns.DATA}, null, null, null)) {
      return c != null && c.moveToFirst() ? c.getString(0) : null;
    } catch (RuntimeException unavailable) {
      return null;
    }
  }

  /** Asks the media scanner to read a published entry again and waits for it (at most 15 s). */
  private boolean scan(Uri uri) {
    String path = path(uri);
    if (path == null) return false;
    java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
    try {
      android.media.MediaScannerConnection.scanFile(context, new String[] {path}, new String[] {"video/mp4"}, (p, u) -> done.countDown());
      boolean finished = done.await(15, java.util.concurrent.TimeUnit.SECONDS);
      report.put("scanned", finished);
      return finished;
    } catch (Exception unavailable) {
      return false;
    }
  }

  /** The media index's own size for an entry (0 when it never scanned the file), or -1. */
  private long indexedSize(Uri uri) {
    try (Cursor c =
        context.getContentResolver().query(uri, new String[] {MediaStore.MediaColumns.SIZE}, null, null, null)) {
      return c != null && c.moveToFirst() && !c.isNull(0) ? c.getLong(0) : 0;
    } catch (RuntimeException unavailable) {
      return -1;
    }
  }

  /**
   * Checks the published result again before any original is deleted. Returns null when it is
   * safe to delete, otherwise the reason (recorded in the diagnostic) the originals are kept.
   */
  String confirmSaved(Uri output, long writtenBytes) {
    String problem = null;
    long now = length(output);
    if (now <= 0 || (writtenBytes > 0 && now != writtenBytes)) problem = "OUTPUT_SIZE_MISMATCH";
    if (problem == null && MediaStore.AUTHORITY.equals(output.getAuthority())) {
      String path = path(output);
      if (path == null || !new File(path).isFile() || new File(path).length() != now) problem = "OUTPUT_FILE_MISSING";
      else if (new File(path).getName().startsWith(".")) problem = "OUTPUT_NOT_PUBLISHED";
      else {
        long indexed = indexedSize(output);
        if (indexed != now && scan(output)) indexed = indexedSize(output);
        if (indexed != now) problem = "OUTPUT_NOT_INDEXED";
      }
    }
    if (problem == null) {
      try {
        if (MediaAnalyzer.analyze(context, output, 0).durationUs <= 0) problem = "OUTPUT_UNREADABLE";
      } catch (Exception unreadable) {
        problem = "OUTPUT_UNREADABLE";
      }
    }
    try {
      report.put("outputConfirmed", problem == null ? "OK" : problem);
    } catch (JSONException impossible) {
    }
    return problem;
  }

  /** Gives a published media entry the wanted name when it got another one; returns its name. */
  private String rename(Uri output, String wanted, String current) {
    if (!MediaStore.AUTHORITY.equals(output.getAuthority()) || wanted.equals(current)) return current;
    try {
      ContentValues values = new ContentValues();
      values.put(MediaStore.MediaColumns.DISPLAY_NAME, wanted);
      boolean renamed = context.getContentResolver().update(output, values, null, null) > 0;
      String now = displayName(output, current);
      report.put("renamed", renamed && wanted.equals(now));
      if (renamed) scan(output);
      return now;
    } catch (Exception refused) {
      try {
        report.put("renamed", false);
      } catch (JSONException impossible) {
      }
      return current;
    }
  }

  /** Copies one (pending) entry's bytes into another and checks the length. */
  private void copyEntry(Uri from, Uri to) throws Exception {
    long copied = 0;
    try (InputStream in = context.getContentResolver().openInputStream(from);
        OutputStream out = context.getContentResolver().openOutputStream(to, "wt")) {
      if (in == null || out == null) throw new IOException("entry unavailable");
      byte[] buffer = new byte[256 * 1024];
      for (int n; (n = in.read(buffer)) != -1; ) {
        out.write(buffer, 0, n);
        copied += n;
      }
    } catch (Exception e) {
      discard(to);
      throw e;
    }
    long expected = MediaAnalyzer.size(context, from);
    if (expected > 0 && copied != expected) {
      discard(to);
      throw new IOException("copied " + copied + " of " + expected);
    }
  }

  /**
   * An exception for the diagnostic: class names along the cause chain, the errno name when there
   * is one, and the message with paths and the file name removed.
   */
  public static String describe(Throwable error, String name) {
    StringBuilder out = new StringBuilder();
    String stem = name == null ? "" : name.replaceFirst("(?i)\\.mp4$", "").trim();
    Set<Throwable> seen = new HashSet<>();
    for (Throwable t = error; t != null && seen.add(t) && out.length() < 400; t = t.getCause()) {
      if (out.length() > 0) out.append(" <- ");
      out.append(t.getClass().getSimpleName());
      if (t instanceof android.system.ErrnoException)
        out.append('[').append(android.system.OsConstants.errnoName(((android.system.ErrnoException) t).errno)).append(']');
      String message = t.getMessage();
      if (message == null || message.isEmpty()) continue;
      if (!stem.isEmpty()) message = message.replace(stem, "<name>");
      message = message.replaceAll("(content|file)://\\S*", "<uri>").replaceAll("/\\S+", "<path>").replaceAll("https?\\S*", "<uri>");
      out.append(": ").append(message.length() > 160 ? message.substring(0, 160) : message);
    }
    return out.toString();
  }

  private String displayName(Uri uri, String fallback) {
    try (Cursor c =
        context.getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
      return c != null && c.moveToFirst() && c.getString(0) != null ? c.getString(0) : fallback;
    } catch (RuntimeException unavailable) {
      return fallback;
    }
  }

  /** Removes an unpublished, incomplete output. Never touches inputs. */
  private void discard(Uri output) {
    try {
      if (MediaStore.AUTHORITY.equals(output.getAuthority())) {
        context.getContentResolver().delete(output, null, null);
        if (!rowExists(context, output)) forget(context, output);
      } else DocumentsContract.deleteDocument(context.getContentResolver(), output);
    } catch (Exception ignored) {
      // Still remembered: removed by a later merge (sweepLeftovers).
    }
  }

  /** Unpublished outputs older than this are left over from an earlier merge, never a running one. */
  public static final long LEFTOVER_AGE_MS = 6L * 60 * 60 * 1000;

  private static final String LEFTOVERS = "merge-leftovers";

  /** Records an unpublished output until it is published or removed. */
  public static void remember(Context context, Uri uri) {
    context.getSharedPreferences(LEFTOVERS, Context.MODE_PRIVATE).edit().putLong(uri.toString(), System.currentTimeMillis()).commit();
  }

  public static void forget(Context context, Uri uri) {
    context.getSharedPreferences(LEFTOVERS, Context.MODE_PRIVATE).edit().remove(uri.toString()).commit();
  }

  /** Whether a media row exists, pending or not. */
  public static boolean rowExists(Context context, Uri uri) {
    Bundle args = new Bundle();
    args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    try (Cursor c = context.getContentResolver().query(uri, new String[] {BaseColumns._ID}, args, null)) {
      return c != null && c.moveToFirst();
    } catch (RuntimeException unavailable) {
      return true;
    }
  }

  /**
   * Removes unpublished outputs that an earlier merge created and could not remove (its pending
   * copy after the result was saved again under another name, or a killed process). Only rows this
   * app recorded and that are still pending are deleted; a published result is never touched.
   * Returns how many were removed.
   */
  public static int sweepLeftovers(Context context, long olderThanMs) {
    SharedPreferences prefs = context.getSharedPreferences(LEFTOVERS, Context.MODE_PRIVATE);
    long now = System.currentTimeMillis();
    int removed = 0;
    for (Map.Entry<String, ?> e : new HashMap<>(prefs.getAll()).entrySet()) {
      if (!(e.getValue() instanceof Long) || now - (Long) e.getValue() < olderThanMs) continue;
      Uri uri = Uri.parse(e.getKey());
      try {
        Bundle where = new Bundle();
        where.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        where.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, MediaStore.MediaColumns.IS_PENDING + "=1");
        if (context.getContentResolver().delete(uri, where) > 0) removed++;
        if (!rowExists(context, uri) || !pending(context, uri)) forget(context, uri);
      } catch (Exception keep) {
        // Tried again by the next merge.
      }
    }
    return removed;
  }

  private static boolean pending(Context context, Uri uri) {
    Bundle args = new Bundle();
    args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
    try (Cursor c = context.getContentResolver().query(uri, new String[] {MediaStore.MediaColumns.IS_PENDING}, args, null)) {
      return c != null && c.moveToFirst() && c.getInt(0) == 1;
    } catch (RuntimeException unavailable) {
      return true;
    }
  }

  /** Deletes an original only where the app may (its own MediaStore file or a deletable document). */
  private boolean deleteSource(Uri source) {
    try {
      if ("file".equals(source.getScheme())) return new File(source.getPath()).delete();
      if (MediaStore.AUTHORITY.equals(source.getAuthority()))
        return context.getContentResolver().delete(source, null, null) > 0;
      if (DocumentsContract.isDocumentUri(context, source))
        return DocumentsContract.deleteDocument(context.getContentResolver(), source);
    } catch (Exception notAllowed) {
      // Kept: the app has no right to delete it. Reported as kept, never as deleted.
    }
    return false;
  }
}
