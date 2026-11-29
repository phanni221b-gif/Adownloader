package com.adownloader.app.media;

import com.adownloader.app.MediaCandidate;

/**
 * How a candidate became known, from weakest to strongest. A PAGE_HINT was only found in the page
 * (a media element's src, a source element, a data attribute, a resource timing entry); nothing says
 * the browser ever requested it. A PLAYER_REQUEST is an address the browser itself requested and
 * received as media. A VERIFIED_RESPONSE is a response whose body was confirmed to be the media or
 * playlist (or whose successful request context was captured).
 */
public enum CandidateEvidence {
  PAGE_HINT,
  PLAYER_REQUEST,
  VERIFIED_RESPONSE;

  public static CandidateEvidence of(MediaCandidate c) {
    String source = c.getSource();
    if ("response-signature".equals(source)
        || "redirect-observation".equals(source)
        || "true".equals(c.getMetadata().get("requestContextVerified"))) return VERIFIED_RESPONSE;
    if ("network-response".equals(source) || "protected-response".equals(source)) return PLAYER_REQUEST;
    return PAGE_HINT;
  }
}
