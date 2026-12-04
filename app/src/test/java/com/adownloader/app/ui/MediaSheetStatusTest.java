package com.adownloader.app.ui;

import static org.junit.Assert.*;

import com.adownloader.app.MediaCandidate;
import com.adownloader.app.download.CandidateAccess;
import com.adownloader.app.media.CandidateGroups;
import java.util.*;
import org.junit.Test;

/** The media list's status line: counts, playback, source verification, search time, loading. */
public class MediaSheetStatusTest {
  private static MediaCandidate candidate(String url, String source, Map<String, String> meta) {
    return new MediaCandidate(
        url, MediaCandidate.MediaType.HLS, source, "https://page.test/w", Map.of(), 1L, meta);
  }

  private static List<CandidateGroups.Group> groups(List<MediaCandidate> list) {
    return CandidateGroups.group(list, url -> CandidateAccess.Assessment.UNCHECKED);
  }

  @Test
  public void showsCountsPlaybackVerificationSearchAndLoading() {
    var played =
        candidate(
            "https://cdn.test/a.m3u8",
            "response-signature",
            Map.of("playbackState", "ELEMENT_PLAYING"));
    var hint = candidate("https://other.test/b.m3u8", "dom-media", Map.of());
    String text =
        MediaSheetController.statusText(
            groups(List.of(played, hint)),
            2,
            true,
            false,
            100,
            false,
            MediaSheetController.Search.RESCAN,
            1,
            1);
    assertTrue(text, text.startsWith("후보 2개 · 재생 확인 (후보 주소와 일치) · 소스 검증 1/2\n"));
    assertTrue(text, text.contains("마지막 검색 ") && text.contains("(재검색)"));
    assertTrue(text, text.endsWith("페이지 로딩 완료"));
  }

  @Test
  public void pagePlaybackWithoutAMatchingAddressIsNotShownAsConfirmed() {
    var hint = candidate("https://other.test/b.m3u8", "dom-media", Map.of());
    String text =
        MediaSheetController.statusText(
            groups(List.of(hint)), 1, true, true, 40, false, MediaSheetController.Search.OPENED, 1, -1);
    assertTrue(text, text.contains("재생 감지 · 재생 주소가 후보와 일치하지 않음"));
    assertTrue(text, text.contains("소스 검증 0/1"));
    assertTrue(text, text.endsWith("페이지 로딩 중 40%"));
  }

  @Test
  public void reloadAndEmptyRescanAreNamed() {
    String reloading =
        MediaSheetController.statusText(
            List.of(), 0, false, true, 10, true, MediaSheetController.Search.RELOAD, 1, -1);
    assertTrue(reloading, reloading.startsWith("후보 0개 · 재생 미확인 · 소스 검증 0/0\n"));
    assertTrue(reloading, reloading.contains("(새로고침)") && reloading.endsWith("새로고침 중 10%"));
    String noFrames =
        MediaSheetController.statusText(
            List.of(), 0, false, false, 100, false, MediaSheetController.Search.RESCAN, 1, 0);
    assertTrue(noFrames, noFrames.contains("응답할 프레임 없음"));
  }

  @Test
  public void mergedAddressesAreCountedSeparately() {
    var a = candidate("https://cdn.test/a.m3u8", "dom-media", Map.of());
    var g = groups(List.of(a));
    String text =
        MediaSheetController.statusText(
            g, 3, false, false, 100, false, MediaSheetController.Search.OPENED, 0, -1);
    assertTrue(text, text.startsWith("후보 1개 (주소 3개)"));
    assertTrue(text, text.contains("검색 기록 없음"));
  }
}
