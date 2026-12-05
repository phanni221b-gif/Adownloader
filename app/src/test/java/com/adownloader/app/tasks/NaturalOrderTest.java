package com.adownloader.app.tasks;

import static org.junit.Assert.*;

import java.util.*;
import org.junit.Test;

public class NaturalOrderTest {
  @Test
  public void numbersCompareByValueNotAsText() {
    List<String> names = new ArrayList<>(List.of("10", "2", "11", "1", "3"));
    names.sort(NaturalOrder.INSTANCE);
    assertEquals(List.of("1", "2", "3", "10", "11"), names);
  }

  @Test
  public void labelsWithNumbersSortNaturally() {
    List<String> names =
        new ArrayList<>(List.of("ep 10.mp4", "ep 2.mp4", "Ep 1.mp4", "ep 11.mp4", "ep 9.mp4"));
    names.sort(NaturalOrder.INSTANCE);
    assertEquals(List.of("Ep 1.mp4", "ep 2.mp4", "ep 9.mp4", "ep 10.mp4", "ep 11.mp4"), names);
  }

  @Test
  public void leadingZerosAndHugeNumbers() {
    assertTrue(NaturalOrder.INSTANCE.compare("clip 007", "clip 10") < 0);
    assertTrue(NaturalOrder.INSTANCE.compare("1", "01") < 0); // equal value: shorter first
    assertTrue(NaturalOrder.INSTANCE.compare("part 99999999999999999999", "part 100000000000000000000") < 0);
    assertEquals(0, NaturalOrder.INSTANCE.compare("same", "same"));
  }

  @Test
  public void hundredsInOrder() {
    List<String> names = new ArrayList<>();
    for (int i = 200; i >= 1; i--) names.add("영상 " + i);
    Collections.shuffle(names, new Random(7));
    names.sort(NaturalOrder.INSTANCE);
    for (int i = 0; i < 200; i++) assertEquals("영상 " + (i + 1), names.get(i));
  }

  @Test
  public void lastNumberOfALabel() {
    assertEquals(12, NaturalOrder.lastNumber("Episode 12"));
    assertEquals(5, NaturalOrder.lastNumber("S01E05"));
    assertEquals(3, NaturalOrder.lastNumber("page3.html"));
    assertEquals(-1, NaturalOrder.lastNumber("no number"));
    assertEquals(-1, NaturalOrder.lastNumber("id 12345678901234"));
  }
}
