package com.adownloader.app.ui;

import static org.junit.Assert.*;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class TaskTextTest {
  @Test
  public void pageAndMediaRefusalsAreNamedWithTheirStatus() {
    assertTrue(TaskText.error("PAGE_BLOCKED_HTTP_403").contains("HTTP 403"));
    assertTrue(TaskText.error("PAGE_BLOCKED_HTTP_403").contains("거부"));
    assertTrue(TaskText.error("PAGE_NOT_FOUND_HTTP_404").contains("HTTP 404"));
    assertTrue(TaskText.error("MEDIA_ACCESS_BLOCKED").contains("거부"));
    assertTrue(TaskText.error("MEDIA_PROTECTED").contains("DRM"));
    assertEquals("", TaskText.error(""));
  }

  @Test
  public void mergeCodesAndIncompatibilities() {
    assertTrue(TaskText.error("LOSSLESS_NOT_POSSIBLE").contains("무손실"));
    assertTrue(TaskText.error("SOURCE_UNREADABLE_3").startsWith("3번"));
    assertTrue(TaskText.error("VERIFY_CLIP_MISSING").contains("저장하지 않았"));
    assertTrue(TaskText.error("STORAGE_INSUFFICIENT").contains("저장 공간"));
    assertEquals("해상도가 다름", TaskText.incompatibility("RESOLUTION_DIFFERS"));
    assertTrue(TaskText.failedTask("NEEDS_DECISION"));
    assertTrue(TaskText.activeTask("RUNNING"));
  }
}
