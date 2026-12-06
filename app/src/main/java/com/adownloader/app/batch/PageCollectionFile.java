package com.adownloader.app.batch;

import android.content.Context;
import android.util.AtomicFile;
import com.adownloader.app.jobs.JobSecrets;
import java.io.File;
import java.io.FileOutputStream;

/**
 * Keeps the page collection in app storage, sealed with the Android keystore key that already
 * protects download request contexts (entries hold media addresses and request headers). Written
 * atomically, so a crash mid-write leaves the previous list.
 */
public final class PageCollectionFile implements PageCollection.Storage {
  private static final String AAD = "page-collection/1";
  private final AtomicFile file;
  private final JobSecrets secrets = new JobSecrets();

  public PageCollectionFile(Context context) {
    file = new AtomicFile(new File(context.getApplicationContext().getFilesDir(), "page-collection.sealed"));
  }

  @Override
  public String load() throws Exception {
    if (!file.getBaseFile().exists()) return null;
    return secrets.open(AAD, file.readFully());
  }

  @Override
  public void save(String json) throws Exception {
    byte[] sealed = secrets.seal(AAD, json);
    FileOutputStream out = file.startWrite();
    try {
      out.write(sealed);
      file.finishWrite(out);
    } catch (Exception failed) {
      file.failWrite(out);
      throw failed;
    }
  }
}
