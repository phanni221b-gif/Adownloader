package com.adownloader.app.merge;

/** A merge failure with the stage it happened in and a stable code (never a path or a name). */
public final class MergeException extends Exception {
  public enum Stage {
    ANALYZE,
    PLAN,
    STORAGE_CHECK,
    MERGE,
    VERIFY,
    SAVE,
    DELETE_SOURCES
  }

  public final Stage stage;
  public final String code;

  public MergeException(Stage stage, String code) {
    super(stage + ":" + code);
    this.stage = stage;
    this.code = code;
  }

  public MergeException(Stage stage, String code, Throwable cause) {
    super(stage + ":" + code, cause);
    this.stage = stage;
    this.code = code;
  }

  public boolean storage() {
    return code.startsWith("STORAGE");
  }

  /** Recognises a full device behind a platform or muxer exception. */
  static boolean noSpace(Throwable error) {
    for (Throwable e = error; e != null; e = e.getCause()) {
      String text = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
      if (text.contains("enospc") || text.contains("no space")) return true;
    }
    return false;
  }
}
