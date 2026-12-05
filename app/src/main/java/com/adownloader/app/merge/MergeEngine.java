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
          plan.method == MergePlanner.Method.STREAM_COPY
              ? plan.estimatedBytes + plan.estimatedBytes / 50 + RESERVE
              // The re-encode writes a temporary file first, then copies it to the destination.
              : plan.estimatedBytes * 3 + RESERVE;
      report.put("storage", new JSONObject().put("requiredBytes", required).put("availableBytes", free));
      if (free >= 0 && free < required)
        throw new MergeException(MergeException.Stage.STORAGE_CHECK, "STORAGE_INSUFFICIENT");

      // 4. Merge.
      begin(MergeException.Stage.MERGE, listener, plan.method == MergePlanner.Method.STREAM_COPY ? "무손실 병합 중" : "호환성 병합(재인코딩) 중", 12);
      String name = fileName(request.fileName);
      output = create(request.destination, name);
      listener.created(output);
      MergeVerifier.Expectation expectation = new MergeVerifier.Expectation();
      expectation.audio = plan.method == MergePlanner.Method.TRANSCODE ? plan.audio : clips.get(0).hasAudio;
      expectation.streamCopy = plan.method == MergePlanner.Method.STREAM_COPY;
      long totalInput = 0;
      for (ClipInfo c : clips) totalInput += Math.max(1, c.fileBytes);
      final long inputBytes = totalInput;
      if (plan.method == MergePlanner.Method.STREAM_COPY) {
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
                      listener.stage(MergeException.Stage.MERGE, "무손실 병합 중", 12 + (int) Math.min(75, read * 75 / inputBytes));
                    }

                    public void checkSpace(long written) throws MergeException {
                      long now = free(request);
                      if (now >= 0 && now < RESERVE / 2)
                        throw new MergeException(MergeException.Stage.MERGE, "STORAGE_LOW_DURING_MERGE");
                    }
                  });
          fd.getFileDescriptor().sync();
        }
        for (int i = 0; i < timeline.starts.size(); i++) {
          long start = timeline.starts.get(i);
          long end = i + 1 < timeline.starts.size() ? timeline.starts.get(i + 1) : timeline.endUs;
          expectation.starts.add(start);
          expectation.lengths.add(end - start);
        }
        expectation.durationUs = timeline.endUs;
        report.put("writtenSampleBytes", timeline.writtenBytes);
      } else {
        File work = request.workDirectory != null ? request.workDirectory : new File(context.getFilesDir(), "merge-work");
        if (!work.isDirectory() && !work.mkdirs()) throw new MergeException(MergeException.Stage.MERGE, "WORK_DIRECTORY");
        temp = new File(work, "merge-" + System.nanoTime() + ".mp4");
        JSONObject facts =
            TranscodeMerger.merge(
                context,
                request.inputs,
                clips,
                plan,
                temp,
                control,
                percent -> listener.stage(MergeException.Stage.MERGE, "호환성 병합(재인코딩) 중", 12 + percent * 70 / 100));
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

      // 5. Verify.
      begin(MergeException.Stage.VERIFY, listener, "결과 파일 검증 중", 88);
      JSONObject verification = MergeVerifier.verify(context, output, expectation);
      report.put("verification", verification);

      // 6. Publish.
      begin(MergeException.Stage.SAVE, listener, "저장 완료 처리 중", 95);
      publish(output);
      published = true;
      Result result = new Result();
      result.output = output;
      result.method = plan.method;
      result.name = displayName(output, name);
      result.bytes = MediaAnalyzer.size(context, output);
      result.durationMs = expectation.durationUs / 1000;
      report.put("outputBytes", result.bytes).put("outputDurationMs", result.durationMs);

      // 7. Optional: remove the originals, only now that the result is verified and published.
      if (request.deleteSources) {
        begin(MergeException.Stage.DELETE_SOURCES, listener, "원본 정리 중", 98);
        for (Uri source : request.inputs) {
          if (deleteSource(source)) result.deletedSources++;
          else result.keptSources++;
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
    if (name.length() > 120) name = name.substring(0, 120);
    return name + ".mp4";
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

  private void publish(Uri output) throws MergeException {
    if (!MediaStore.AUTHORITY.equals(output.getAuthority())) return;
    ContentValues done = new ContentValues();
    done.put(MediaStore.MediaColumns.IS_PENDING, 0);
    if (context.getContentResolver().update(output, done, null, null) <= 0)
      throw new MergeException(MergeException.Stage.SAVE, "PUBLISH_FAILED");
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
      if (MediaStore.AUTHORITY.equals(output.getAuthority())) context.getContentResolver().delete(output, null, null);
      else DocumentsContract.deleteDocument(context.getContentResolver(), output);
    } catch (Exception ignored) {
      // A leftover pending row is reclaimed at the next start (see TaskManager.reconcile).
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
