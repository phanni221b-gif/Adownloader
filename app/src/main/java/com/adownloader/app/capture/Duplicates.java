package com.adownloader.app.capture;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Groups saved files by the post they came from and picks the one to keep in each group: a
 * complete file first, then the longest, then the largest. The rest of a group are duplicates.
 */
public final class Duplicates {
  /** One saved file: {@code key} names its post, {@code id} the file's record. */
  public record Entry(String key, long id, boolean complete, double seconds, long bytes) {}

  public record Plan(List<Entry> keep, List<Entry> remove) {}

  private static final Comparator<Entry> BEST =
      Comparator.comparing(Entry::complete)
          .thenComparingDouble(Entry::seconds)
          .thenComparingLong(Entry::bytes)
          .reversed();

  private Duplicates() {}

  public static Plan plan(List<Entry> entries) {
    Map<String, List<Entry>> groups = new LinkedHashMap<>();
    for (Entry e : entries) groups.computeIfAbsent(e.key(), k -> new ArrayList<>()).add(e);
    List<Entry> keep = new ArrayList<>(), remove = new ArrayList<>();
    for (List<Entry> group : groups.values()) {
      List<Entry> sorted = new ArrayList<>(group);
      sorted.sort(BEST);
      keep.add(sorted.get(0));
      remove.addAll(sorted.subList(1, sorted.size()));
    }
    return new Plan(keep, remove);
  }
}
