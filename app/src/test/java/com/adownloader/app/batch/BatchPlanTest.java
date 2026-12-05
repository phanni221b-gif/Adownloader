package com.adownloader.app.batch;

import static org.junit.Assert.*;

import java.util.*;
import org.junit.Test;

public class BatchPlanTest {
  private static List<BatchPlan.Entry> entries(String... labels) {
    List<BatchPlan.Entry> out = new ArrayList<>();
    for (String l : labels) out.add(new BatchPlan.Entry("key:" + l, l, 0, l));
    return out;
  }

  private static List<Integer> numbers(List<BatchPlan.Entry> list) {
    List<Integer> out = new ArrayList<>();
    for (BatchPlan.Entry e : list) out.add(e.number);
    return out;
  }

  @Test
  public void numbersFromLabelsSortNumericallyNotAsText() {
    List<BatchPlan.Entry> list = entries("ep 10", "ep 2", "ep 1", "ep 11", "ep 3");
    BatchPlan.number(list);
    assertEquals(List.of(1, 2, 3, 10, 11), numbers(BatchPlan.sorted(list, BatchPlan.Sort.NUMBER_ASC)));
    assertEquals(List.of(11, 10, 3, 2, 1), numbers(BatchPlan.sorted(list, BatchPlan.Sort.NUMBER_DESC)));
  }

  @Test
  public void unnumberedOrDuplicatedNumbersUsePosition() {
    List<BatchPlan.Entry> list = entries("intro", "main", "outro");
    BatchPlan.number(list);
    assertEquals(List.of(1, 2, 3), numbers(list));
    List<BatchPlan.Entry> dup = entries("part 1", "part 1 again", "x");
    BatchPlan.number(dup);
    assertEquals(List.of(1, 2, 3), numbers(dup));
  }

  @Test
  public void fileExtensionsAreNotTakenForNumbers() {
    List<BatchPlan.Entry> list = entries("page · 3.mp4", "page · 1.mp4", "page · 2.mp4");
    BatchPlan.number(list);
    assertEquals(List.of(3, 1, 2), numbers(list));
    List<BatchPlan.Entry> plain = entries("a.mp4", "b.mp4");
    BatchPlan.number(plain);
    assertEquals(List.of(1, 2), numbers(plain));
  }

  @Test
  public void customOrderIsKeptAsGiven() {
    List<BatchPlan.Entry> list = entries("ep 3", "ep 1", "ep 2");
    BatchPlan.number(list);
    assertEquals(List.of(3, 1, 2), numbers(BatchPlan.sorted(list, BatchPlan.Sort.CUSTOM)));
  }

  @Test
  public void rangeSelectsInclusiveEitherDirectionAndChosenKeepsDisplayOrder() {
    List<BatchPlan.Entry> list = new ArrayList<>();
    for (int i = 1; i <= 20; i++) list.add(new BatchPlan.Entry("k" + i, "영상 " + i, 0, i));
    BatchPlan.number(list);
    BatchPlan.selectRange(list, 12, 5);
    List<BatchPlan.Entry> desc = BatchPlan.sorted(list, BatchPlan.Sort.NUMBER_DESC);
    assertEquals(List.of(12, 11, 10, 9, 8, 7, 6, 5), numbers(BatchPlan.chosen(desc)));
    BatchPlan.selectAll(list, false);
    assertTrue(BatchPlan.chosen(list).isEmpty());
    BatchPlan.selectAll(list, true);
    assertEquals(20, BatchPlan.chosen(list).size());
    assertEquals(1, BatchPlan.minNumber(list));
    assertEquals(20, BatchPlan.maxNumber(list));
  }

  @Test
  public void duplicatesAreRemovedOnce() {
    List<BatchPlan.Entry> list = new ArrayList<>();
    list.add(new BatchPlan.Entry("same", "a", 0, null));
    list.add(new BatchPlan.Entry("other", "b", 0, null));
    list.add(new BatchPlan.Entry("same", "c", 0, null));
    list.add(new BatchPlan.Entry("", "empty", 0, null));
    assertEquals(2, BatchPlan.dedupe(list));
    assertEquals(2, list.size());
    assertEquals("a", list.get(0).label);
  }

  @Test
  public void pageAddressesAreParsedNormalizedAndDeduplicated() {
    List<String> urls =
        BatchPlan.pageUrls(
            "https://Example.test/v/1\nhttps://example.test/v/1/\nnot a url\nftp://x.test/a\n"
                + "https://example.test/v/2#t=10  https://example.test/v/3\nhttps://example.test:443/v/2");
    assertEquals(
        List.of("https://Example.test/v/1", "https://example.test/v/2", "https://example.test/v/3"), urls);
    assertEquals(BatchPlan.pageKey("https://EXAMPLE.test/v/1/"), BatchPlan.pageKey("https://example.test/v/1"));
    assertNotEquals(BatchPlan.pageKey("https://example.test/v?id=1"), BatchPlan.pageKey("https://example.test/v?id=2"));
    assertEquals("", BatchPlan.pageKey("javascript:alert(1)"));
    assertEquals("page7.html", BatchPlan.pageLabel("https://example.test/a/page7.html"));
  }

  @Test
  public void estimateCountsKnownAndUnknownSizes() {
    List<BatchPlan.Entry> list = entries("a", "b", "c");
    list.get(0).bytes = 100;
    list.get(1).bytes = 50;
    list.get(2).selected = false;
    assertArrayEquals(new long[] {150, 0}, BatchPlan.estimate(list));
    list.get(1).bytes = -1;
    assertArrayEquals(new long[] {100, 1}, BatchPlan.estimate(list));
  }

  @Test
  public void pageAccessClassifiesServerAnswers() {
    assertEquals(PageAccess.Result.OK, PageAccess.classify(200));
    assertEquals(PageAccess.Result.BLOCKED, PageAccess.classify(403));
    assertEquals(PageAccess.Result.BLOCKED, PageAccess.classify(401));
    assertEquals(PageAccess.Result.BLOCKED, PageAccess.classify(451));
    assertEquals(PageAccess.Result.NOT_FOUND, PageAccess.classify(404));
    assertEquals(PageAccess.Result.SERVER_ERROR, PageAccess.classify(503));
    assertEquals(PageAccess.Result.SERVER_ERROR, PageAccess.classify(429));
    assertEquals("PAGE_BLOCKED_HTTP_403", PageAccess.code(PageAccess.Result.BLOCKED, 403));
  }
}
