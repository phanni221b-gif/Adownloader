package com.adownloader.app.media;

import com.adownloader.app.MediaCandidate;
import com.adownloader.app.download.CandidateAccess;
import java.net.URI;
import java.util.*;
import java.util.function.Function;

/**
 * Groups the candidates of one page by what their playlists say, so the same media found at
 * several addresses is offered once while different media found on the same page stays separate.
 *
 * <p>Two candidates are joined only on evidence read from the playlists:
 *
 * <ul>
 *   <li>SAME_CONTENT: both playlists were read and list the same ordered segments (file name and
 *       duration), whatever host, path or query each address has;
 *   <li>RENDITION_OF: a master playlist that was read lists the other address as one of its
 *       variants or renditions;
 *   <li>REFUSED_SEGMENT_HOST: the other address was refused by its server and is on the very host
 *       that serves the segments of a playlist that was read. It is shown under that entry as a
 *       related address whose content could not be compared, never as a second download.
 * </ul>
 *
 * Nothing is joined because of a shared page, a similar path, or an unchecked address.
 */
public final class CandidateGroups {
  public enum Relation {
    SAME_CONTENT,
    RENDITION_OF,
    REFUSED_SEGMENT_HOST
  }

  public record Member(MediaCandidate candidate, Relation relation, CandidateAccess.Assessment access) {}

  public record Group(MediaCandidate primary, CandidateAccess.Assessment access, List<Member> related) {
    public Group {
      related = List.copyOf(related);
    }
  }

  private CandidateGroups() {}

  public static List<Group> group(
      List<MediaCandidate> ordered, Function<String, CandidateAccess.Assessment> accessOf) {
    int n = ordered.size();
    CandidateAccess.Assessment[] access = new CandidateAccess.Assessment[n];
    for (int i = 0; i < n; i++) {
      CandidateAccess.Assessment a = accessOf.apply(ordered.get(i).getUrl());
      access[i] = a == null ? CandidateAccess.Assessment.UNCHECKED : a;
    }
    int[] parent = new int[n];
    for (int i = 0; i < n; i++) parent[i] = i;
    // Content evidence first: equal segment lists, or one listed as the other's rendition.
    for (int i = 0; i < n; i++)
      for (int j = 0; j < n; j++) {
        Relation r = i == j ? null : relation(ordered.get(i), access[i], ordered.get(j), access[j]);
        if (r == Relation.SAME_CONTENT || r == Relation.RENDITION_OF) union(parent, i, j);
      }
    // A refused address is attached only when exactly one group's readable playlists fetch their
    // segments from its host; with two such groups it stays on its own (it cannot be compared).
    for (int i = 0; i < n; i++) {
      if (access[i].state() != CandidateAccess.State.SERVER_REFUSED) continue;
      Set<Integer> roots = new HashSet<>();
      for (int j = 0; j < n; j++)
        if (j != i
            && find(parent, j) != find(parent, i)
            && relation(ordered.get(j), access[j], ordered.get(i), access[i]) == Relation.REFUSED_SEGMENT_HOST)
          roots.add(find(parent, j));
      if (roots.size() == 1) union(parent, i, roots.iterator().next());
    }
    Map<Integer, List<Integer>> members = new LinkedHashMap<>();
    for (int i = 0; i < n; i++) members.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(i);
    List<Group> out = new ArrayList<>();
    for (List<Integer> set : members.values()) {
      int primary = set.get(0);
      for (int i : set) if (better(ordered.get(i), access[i], ordered.get(primary), access[primary])) primary = i;
      List<Member> related = new ArrayList<>();
      for (int i : set) {
        if (i == primary) continue;
        Relation r = relation(ordered.get(primary), access[primary], ordered.get(i), access[i]);
        if (r == null)
          // Joined through a third member: name the relation it has with that member.
          for (int k : set)
            if (k != i && (r = relation(ordered.get(k), access[k], ordered.get(i), access[i])) != null) break;
        related.add(new Member(ordered.get(i), r == null ? Relation.SAME_CONTENT : r, access[i]));
      }
      out.add(new Group(ordered.get(primary), access[primary], related));
    }
    return out;
  }

  /** How {@code b} relates to {@code a}, or null when the playlists give no evidence. */
  static Relation relation(
      MediaCandidate a, CandidateAccess.Assessment aa, MediaCandidate b, CandidateAccess.Assessment ba) {
    if (!segmented(a) || !segmented(b) || !samePage(a, b)) return null;
    boolean aRead = aa.identity() != null, bRead = ba.identity() != null;
    if (aRead && bRead) {
      String ka = aa.identity().contentKey(), kb = ba.identity().contentKey();
      if (!ka.isEmpty() && ka.equals(kb)) return Relation.SAME_CONTENT;
    }
    if (aRead && aa.identity().renditions().contains(b.getUrl())) return Relation.RENDITION_OF;
    if (aRead
        && ba.state() == CandidateAccess.State.SERVER_REFUSED
        && aa.identity().segmentHosts().contains(host(b.getUrl()))) return Relation.REFUSED_SEGMENT_HOST;
    return null;
  }

  /** The entry offered for download: readable first, then the strongest evidence, then playing. */
  private static boolean better(
      MediaCandidate x, CandidateAccess.Assessment xa, MediaCandidate y, CandidateAccess.Assessment ya) {
    int rx = rank(xa), ry = rank(ya);
    if (rx != ry) return rx > ry;
    int ex = CandidateEvidence.of(x).ordinal(), ey = CandidateEvidence.of(y).ordinal();
    if (ex != ey) return ex > ey;
    return "ELEMENT_PLAYING".equals(x.getMetadata().get("playbackState"))
        && !"ELEMENT_PLAYING".equals(y.getMetadata().get("playbackState"));
  }

  private static int rank(CandidateAccess.Assessment a) {
    return switch (a.state()) {
      case READABLE -> 3;
      case UNCHECKED, FAILED -> 2;
      case DRM_PROTECTED, UNSUPPORTED -> 1;
      case SERVER_REFUSED -> 0;
    };
  }

  private static boolean segmented(MediaCandidate c) {
    return c.getType() == MediaCandidate.MediaType.HLS || c.getType() == MediaCandidate.MediaType.DASH;
  }

  private static boolean samePage(MediaCandidate a, MediaCandidate b) {
    return Objects.equals(pageKey(a.getPageUrl()), pageKey(b.getPageUrl()));
  }

  private static String pageKey(String page) {
    return page == null ? "" : page.split("#", 2)[0];
  }

  static String host(String url) {
    try {
      String h = URI.create(url).getHost();
      return h == null ? "" : h.toLowerCase(Locale.ROOT);
    } catch (RuntimeException e) {
      return "";
    }
  }

  private static int find(int[] p, int i) {
    while (p[i] != i) i = p[i] = p[p[i]];
    return i;
  }

  private static void union(int[] p, int a, int b) {
    int ra = find(p, a), rb = find(p, b);
    if (ra != rb) p[Math.max(ra, rb)] = Math.min(ra, rb);
  }
}
