package com.adownloader.namecleaner;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Pure renaming rules: no Android types, so the logic can be tested on a plain JVM. */
final class NamePlan {
  static final String SEPARATOR = " - ";
  /** Site names are short; a longer head is more likely part of the title itself. */
  static final int MAX_AUTO_PREFIX = 40;

  private NamePlan() {}

  /** The site-name head that auto mode would remove (including " - "), or null. */
  static String autoPrefix(String name) {
    int at = name.indexOf(SEPARATOR);
    if (at <= 0 || at > MAX_AUTO_PREFIX) return null;
    return name.substring(0, at + SEPARATOR.length());
  }

  /** The site-name head auto mode removes (with " - " and following spaces), or null. */
  static String head(String name) {
    String head = autoPrefix(name);
    if (head == null) return null;
    String rest = name.substring(head.length()).replaceFirst("^\\s+", "");
    if (rest.isEmpty() || rest.startsWith(".")) return null;
    return name.substring(0, name.length() - rest.length());
  }

  /**
   * New name, or null when this file should not change. Auto mode (custom null/empty) removes the
   * leading site name; custom mode removes every occurrence of the typed text from the name
   * (the extension is kept), then tidies doubled spaces and stray separators at the edges.
   */
  static String strip(String name, String custom) {
    if (custom == null || custom.isEmpty()) {
      String head = head(name);
      return head == null ? null : name.substring(head.length());
    }
    int dot = name.lastIndexOf('.');
    String base = dot > 0 ? name.substring(0, dot) : name;
    String ext = dot > 0 ? name.substring(dot) : "";
    if (!base.contains(custom)) return null;
    String cleaned =
        base.replace(custom, "")
            .replaceAll("\\s{2,}", " ")
            .replaceAll("^[\\s\\-_.]+|[\\s\\-_]+$", "");
    if (cleaned.isEmpty()) return null;
    String result = cleaned + ext;
    return result.equals(name) ? null : result;
  }

  /** "a.mp4" -> "a (2).mp4" */
  static String numbered(String name, int n) {
    int dot = name.lastIndexOf('.');
    if (dot <= 0) return name + " (" + n + ")";
    return name.substring(0, dot) + " (" + n + ")" + name.substring(dot);
  }

  static final class Item {
    final String oldName;
    final String site;
    final String newName;

    Item(String oldName, String site, String newName) {
      this.oldName = oldName;
      this.site = site;
      this.newName = newName;
    }
  }

  /**
   * Plans renames for all names in the folder. Existing names stay reserved, so a new name never
   * collides with a file on disk or with another planned name; clashes get " (2)", " (3)", ...
   */
  static List<Item> plan(List<String> names, String customPrefix) {
    Set<String> taken = new HashSet<>();
    for (String n : names) taken.add(key(n));
    List<Item> out = new ArrayList<>();
    for (String old : names) {
      String target = strip(old, customPrefix);
      if (target == null) continue;
      String candidate = target;
      for (int i = 2; taken.contains(key(candidate)); i++) candidate = numbered(target, i);
      taken.add(key(candidate));
      String site =
          customPrefix == null || customPrefix.isEmpty()
              ? head(old).replaceFirst("\\s*-\\s*$", "").trim()
              : customPrefix.trim();
      out.add(new Item(old, site, candidate));
    }
    return out;
  }

  /** Counts of each detected site name, most common first. */
  static Map<String, Integer> sites(List<Item> items) {
    Map<String, Integer> counts = new LinkedHashMap<>();
    for (Item it : items) counts.merge(it.site, 1, Integer::sum);
    List<Map.Entry<String, Integer>> sorted = new ArrayList<>(counts.entrySet());
    sorted.sort((a, b) -> b.getValue() - a.getValue());
    Map<String, Integer> result = new LinkedHashMap<>();
    for (Map.Entry<String, Integer> e : sorted) result.put(e.getKey(), e.getValue());
    return result;
  }

  /** Shared storage is case-insensitive on Android. */
  private static String key(String name) {
    return name.toLowerCase(Locale.ROOT);
  }
}
