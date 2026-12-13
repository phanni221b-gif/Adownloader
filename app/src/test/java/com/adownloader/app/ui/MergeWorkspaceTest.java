package com.adownloader.app.ui;

import static org.junit.Assert.*;

import android.content.Context;
import androidx.test.core.app.ApplicationProvider;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class MergeWorkspaceTest {
  @Test
  public void oneMediaStoreRowHasOneKeyWhateverTheVolumeName() {
    assertEquals(
        MergeWorkspace.key("content://media/external_primary/video/media/42"),
        MergeWorkspace.key("content://media/external/video/media/42"));
    assertNotEquals(
        MergeWorkspace.key("content://media/external/video/media/42"),
        MergeWorkspace.key("content://media/external/video/media/43"));
    String document = "content://com.android.providers.media.documents/document/video%3A42";
    assertEquals(document, MergeWorkspace.key(document));
  }

  @Test
  public void copiesOfOneNameAreGrouped() {
    assertEquals(RecordsController.sameName("Clip.mp4"), RecordsController.sameName("Clip (1).mp4"));
    assertEquals(RecordsController.sameName("Clip.mp4"), RecordsController.sameName("clip (12).mp4"));
    assertNotEquals(RecordsController.sameName("Clip 1.mp4"), RecordsController.sameName("Clip 2.mp4"));
  }

  @Test
  public void deviceListSortsByTheRememberedKey() throws Exception {
    List<JSONObject> rows =
        new ArrayList<>(
            Arrays.asList(
                new JSONObject().put("name", "part 10.mp4").put("time", 1).put("bytes", 5).put("duration", 9),
                new JSONObject().put("name", "part 2.mp4").put("time", 3).put("bytes", 7).put("duration", 1),
                new JSONObject().put("name", "part 1.mp4").put("time", 2).put("bytes", 1).put("duration", 4)));
    rows.sort(DevicePicker.order("name_asc"));
    assertEquals("part 1.mp4", rows.get(0).getString("name"));
    assertEquals("part 10.mp4", rows.get(2).getString("name"));
    rows.sort(DevicePicker.order("date_desc"));
    assertEquals("part 2.mp4", rows.get(0).getString("name"));
    rows.sort(DevicePicker.order("length_desc"));
    assertEquals("part 10.mp4", rows.get(0).getString("name"));
    assertEquals(0, DevicePicker.sortIndex("unknown"));
  }

  @Test
  public void savedVideosKeepTheirOrderAndAreAddedOnce() throws Exception {
    Context context = ApplicationProvider.getApplicationContext();
    List<JSONObject> rows =
        Arrays.asList(
            new JSONObject().put("uri", "content://media/external_primary/video/media/1").put("name", "a"),
            new JSONObject().put("uri", "content://media/external_primary/video/media/2").put("name", "b"));
    assertEquals(2, MergeWorkspace.addSaved(context, rows));
    assertEquals(
        0,
        MergeWorkspace.addSaved(
            context, Collections.singletonList(new JSONObject().put("uri", "content://media/external/video/media/1"))));
    MergeWorkspace.order(
        context,
        Arrays.asList("content://media/external_primary/video/media/2", "content://media/external_primary/video/media/1"));
    assertEquals(Arrays.asList("b", "a"), names(context));
    MergeWorkspace.remove(context, Collections.singletonList("content://media/external/video/media/2"));
    assertEquals(Collections.singletonList("a"), names(context));
  }

  private static List<String> names(Context context) throws Exception {
    JSONArray saved = new JSONArray(context.getSharedPreferences("library", 0).getString("workspace", "[]"));
    List<String> out = new ArrayList<>();
    for (int i = 0; i < saved.length(); i++) out.add(saved.getJSONObject(i).getString("name"));
    return out;
  }
}
