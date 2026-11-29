package com.adownloader.app.download;

import com.adownloader.app.media.MediaIdentity;
import java.net.URI;
import java.util.*;

/**
 * What a playlist that was actually read says about the media it describes, independent of the
 * address it was read from. Two addresses are the same content only when the playlists themselves
 * say so: the same ordered segments (file name and duration) or one address being a rendition the
 * other lists. An address alone (host, path, page) never decides it.
 *
 * <p>Holds only hashes and host names; no URL path, query or playlist text leaves this class except
 * the rendition addresses kept in memory for comparison.
 */
public final class ContentIdentity {
  /**
   * @param contentKey hash of the ordered segment list of the media playlist that would be
   *     downloaded; "" when it could not be computed (fewer than two segments, unreadable)
   * @param renditions every variant/rendition address a master playlist lists (resolved)
   * @param segmentHosts the hosts the downloaded segments are fetched from
   * @param protection CLEAR / AES_128 / SAMPLE_AES / DRM / UNKNOWN from the playlists read
   */
  public record Value(
      String contentKey, Set<String> renditions, Set<String> segmentHosts, String protection) {
    public Value {
      contentKey = contentKey == null ? "" : contentKey;
      renditions = Set.copyOf(renditions == null ? Set.of() : renditions);
      segmentHosts = Set.copyOf(segmentHosts == null ? Set.of() : segmentHosts);
      protection = protection == null || protection.isEmpty() ? "UNKNOWN" : protection;
    }
  }

  private ContentIdentity() {}

  /**
   * The ordered (duration in ms, segment file name) list of an HLS media playlist, hashed. File
   * names without their directory, query or fragment, so the same segments served from another
   * host or a signed path compare equal, while a different encoding (other names or durations) does
   * not.
   */
  public static String hlsKey(String mediaPlaylist) {
    if (mediaPlaylist == null) return "";
    String[] lines = ManifestParser.normalizeHls(mediaPlaylist).split("\\r?\\n");
    StringBuilder out = new StringBuilder();
    int count = 0;
    long pending = -1;
    for (String raw : lines) {
      String line = raw.trim();
      if (line.startsWith("#EXTINF:")) {
        try {
          pending = Math.round(Double.parseDouble(line.substring(8).split(",")[0].trim()) * 1000);
        } catch (RuntimeException invalid) {
          return "";
        }
      } else if (!line.isEmpty() && !line.startsWith("#") && pending >= 0) {
        out.append(pending).append(':').append(fileName(line)).append(';');
        count++;
        pending = -1;
      }
    }
    return count >= 2 ? MediaIdentity.hash("hls|" + count + "|" + out) : "";
  }

  /** The same list for planned tracks (DASH), using each part's file name and the track duration. */
  public static String trackKey(List<ManifestParser.Track> tracks) {
    StringBuilder out = new StringBuilder();
    int count = 0;
    for (ManifestParser.Track t : tracks) {
      if (t.audio) continue;
      out.append(Math.round(t.duration * 1000)).append('|');
      for (ManifestParser.Part p : t.parts) {
        out.append(fileName(p.url)).append('@').append(p.offset).append(';');
        count++;
      }
    }
    return count >= 2 ? MediaIdentity.hash("tracks|" + count + "|" + out) : "";
  }

  /** Every address a master playlist lists as a variant stream or an alternative rendition. */
  public static Set<String> renditions(String url, String playlist) {
    Set<String> out = new LinkedHashSet<>();
    if (playlist == null || !playlist.contains("#EXT-X-STREAM-INF")) return out;
    String[] lines = ManifestParser.normalizeHls(playlist).split("\\r?\\n");
    for (int i = 0; i < lines.length; i++) {
      String line = lines[i].trim();
      try {
        if (line.startsWith("#EXT-X-STREAM-INF:")) {
          for (int n = i + 1; n < lines.length; n++) {
            String next = lines[n].trim();
            if (next.isEmpty() || next.startsWith("#")) continue;
            out.add(URI.create(url).resolve(next).toString());
            break;
          }
        } else if (line.startsWith("#EXT-X-MEDIA:") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF:")) {
          String uri = ManifestParser.attributes(line).get("URI");
          if (uri != null && !uri.isEmpty()) out.add(URI.create(url).resolve(uri).toString());
        }
      } catch (RuntimeException invalid) {
        // An unparsable line contributes no rendition; the comparison stays conservative.
      }
      if (out.size() >= 64) break;
    }
    return out;
  }

  public static Set<String> segmentHosts(List<ManifestParser.Track> tracks) {
    Set<String> hosts = new TreeSet<>();
    for (ManifestParser.Track t : tracks)
      for (ManifestParser.Part p : t.parts) {
        try {
          String h = URI.create(p.url).getHost();
          if (h != null) hosts.add(h.toLowerCase(Locale.ROOT));
        } catch (RuntimeException ignored) {
        }
        if (hosts.size() >= 8) return hosts;
      }
    return hosts;
  }

  static String fileName(String reference) {
    String path = reference;
    int cut = path.indexOf('?');
    if (cut >= 0) path = path.substring(0, cut);
    cut = path.indexOf('#');
    if (cut >= 0) path = path.substring(0, cut);
    return path.substring(path.lastIndexOf('/') + 1);
  }
}
