package com.adownloader.app.merge;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import org.junit.Test;

public class MergeEngineNameTest {
  private static int bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8).length;
  }

  @Test
  public void longKoreanNamesAreCutByBytesNotCharacters() {
    String title = "가나다라마바사아자차카타파하".repeat(10) + " 🎬";
    String name = MergeEngine.fileName(title);
    assertTrue(name.endsWith(".mp4"));
    assertTrue("stem bytes " + bytes(name), bytes(name) - 4 <= 150);
    assertTrue(name.startsWith("가나다라마"));
    // Never half a character.
    assertFalse(name.contains("�"));
  }

  @Test
  public void anEmojiAtTheLimitIsNotSplit() {
    String title = "a".repeat(148) + "🎬🎬";
    String name = MergeEngine.fileName(title);
    assertEquals("a".repeat(148) + ".mp4", name);
  }

  @Test
  public void shortNamesStayAsTheyAre() {
    assertEquals("첫 영상 제목.mp4", MergeEngine.fileName("첫 영상 제목"));
    assertEquals("x.mp4", MergeEngine.fileName("x.MP4"));
  }

  @Test
  public void describeRemovesPathsAndTheName() {
    IllegalStateException e =
        new IllegalStateException(
            "Failed to build unique file: /storage/emulated/0/Movies/Adownloader/내 영상.mp4 Movies/Adownloader/ 내 영상 video/mp4",
            new RuntimeException("content://media/external/video/media/12 gone"));
    String d = MergeEngine.describe(e, "내 영상.mp4");
    assertTrue(d, d.startsWith("IllegalStateException: Failed to build unique file"));
    assertTrue(d, d.contains("<- RuntimeException"));
    assertFalse(d, d.contains("/storage"));
    assertFalse(d, d.contains("내 영상"));
    assertFalse(d, d.contains("content://"));
  }
}
