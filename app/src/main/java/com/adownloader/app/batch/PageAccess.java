package com.adownloader.app.batch;

import com.adownloader.app.download.HttpConnections;
import java.net.HttpURLConnection;

/**
 * Whether a page itself can be opened, judged separately from whether its video can be downloaded.
 * The server's answer is respected: an explicit refusal is a final "blocked" result, never retried
 * with different credentials or headers.
 */
public final class PageAccess {
  private PageAccess() {}

  public enum Result {
    OK,
    /** 401/403/407/451: the server refuses access. */
    BLOCKED,
    /** 404/410. */
    NOT_FOUND,
    /** 429 or 5xx: may work later. */
    SERVER_ERROR,
    NETWORK,
    INVALID_URL
  }

  public static Result classify(int status) {
    if (status >= 200 && status < 300) return Result.OK;
    if (status == 401 || status == 403 || status == 407 || status == 451) return Result.BLOCKED;
    if (status == 404 || status == 410) return Result.NOT_FOUND;
    if (status == 429 || status >= 500) return Result.SERVER_ERROR;
    // Other 4xx: the page is not served to us; treat as a refusal rather than retrying.
    return status >= 400 ? Result.BLOCKED : Result.SERVER_ERROR;
  }

  /** The error code kept with the item (status only, never the address). */
  public static String code(Result result, int status) {
    return "PAGE_" + result.name() + (status > 0 ? "_HTTP_" + status : "");
  }

  /** {result, status}. Follows up to five redirects through the browser's own network stack. */
  public static Object[] check(String url) {
    String current = url;
    for (int hop = 0; hop < 6; hop++) {
      if (!(current.startsWith("http://") || current.startsWith("https://")))
        return new Object[] {Result.INVALID_URL, 0};
      HttpURLConnection connection = null;
      try {
        connection = HttpConnections.open(current, true);
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(15_000);
        connection.setRequestMethod("GET");
        String ua = HttpConnections.userAgent();
        if (!ua.isEmpty()) connection.setRequestProperty("User-Agent", ua);
        connection.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*;q=0.8");
        int status = connection.getResponseCode();
        if (status >= 300 && status < 400) {
          String location = connection.getHeaderField("Location");
          if (location == null || location.isEmpty()) return new Object[] {Result.SERVER_ERROR, status};
          current = new java.net.URL(new java.net.URL(current), location).toString();
          continue;
        }
        return new Object[] {classify(status), status};
      } catch (java.net.MalformedURLException | IllegalArgumentException invalid) {
        return new Object[] {Result.INVALID_URL, 0};
      } catch (Exception network) {
        return new Object[] {Result.NETWORK, 0};
      } finally {
        if (connection != null) connection.disconnect();
      }
    }
    return new Object[] {Result.SERVER_ERROR, 0};
  }
}
