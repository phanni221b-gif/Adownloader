package com.adownloader.app.tasks;

import java.util.Comparator;
import java.util.Locale;

/**
 * Natural (human) order: runs of digits compare as numbers, so "2" comes before "10" and "ep 9"
 * before "ep 10", instead of the string order 1, 10, 11, 2. Text compares case-insensitively;
 * numbers of any length are supported (no overflow), and leading zeros only break ties.
 */
public final class NaturalOrder implements Comparator<String> {
  public static final NaturalOrder INSTANCE = new NaturalOrder();

  private NaturalOrder() {}

  @Override
  public int compare(String a, String b) {
    if (a == null) a = "";
    if (b == null) b = "";
    int i = 0, j = 0, tie = 0;
    while (i < a.length() && j < b.length()) {
      char x = a.charAt(i), y = b.charAt(j);
      if (Character.isDigit(x) && Character.isDigit(y)) {
        int si = i, sj = j;
        while (i < a.length() && Character.isDigit(a.charAt(i))) i++;
        while (j < b.length() && Character.isDigit(b.charAt(j))) j++;
        String m = strip(a.substring(si, i)), n = strip(b.substring(sj, j));
        if (m.length() != n.length()) return Integer.compare(m.length(), n.length());
        int c = m.compareTo(n);
        if (c != 0) return c;
        if (tie == 0) tie = Integer.compare(i - si, j - sj); // "01" after "1"
        continue;
      }
      String p = String.valueOf(x).toLowerCase(Locale.ROOT), q = String.valueOf(y).toLowerCase(Locale.ROOT);
      int c = p.compareTo(q);
      if (c != 0) return c;
      if (tie == 0) tie = Character.compare(x, y);
      i++;
      j++;
    }
    int rest = Integer.compare(a.length() - i, b.length() - j);
    return rest != 0 ? rest : tie;
  }

  private static String strip(String digits) {
    int k = 0;
    while (k < digits.length() - 1 && digits.charAt(k) == '0') k++;
    return digits.substring(k);
  }

  /** The last number in a label ("Episode 12" → 12, "S01E05" → 5), or -1 when it has none. */
  public static long lastNumber(String label) {
    if (label == null) return -1;
    int end = -1;
    for (int k = label.length() - 1; k >= 0; k--)
      if (Character.isDigit(label.charAt(k))) {
        end = k + 1;
        break;
      }
    if (end < 0) return -1;
    int start = end - 1;
    while (start > 0 && Character.isDigit(label.charAt(start - 1))) start--;
    String digits = strip(label.substring(start, end));
    if (digits.length() > 9) return -1; // not a usable item number
    return Long.parseLong(digits);
  }
}
