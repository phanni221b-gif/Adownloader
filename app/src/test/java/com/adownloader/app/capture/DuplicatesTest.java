package com.adownloader.app.capture;

import static org.junit.Assert.assertEquals;

import java.util.List;
import org.junit.Test;

public class DuplicatesTest {
  @Test
  public void keepsTheCompleteLongestFilePerPost() {
    Duplicates.Plan plan =
        Duplicates.plan(
            List.of(
                new Duplicates.Entry("a", 1, false, 600, 900),
                new Duplicates.Entry("a", 2, true, 590, 800),
                new Duplicates.Entry("a", 3, true, 595, 700),
                new Duplicates.Entry("b", 4, false, 100, 10)));
    assertEquals(2, plan.keep().size());
    assertEquals(3, plan.keep().get(0).id());
    assertEquals(4, plan.keep().get(1).id());
    assertEquals(2, plan.remove().size());
    assertEquals(2, plan.remove().get(0).id());
    assertEquals(1, plan.remove().get(1).id());
  }
}
