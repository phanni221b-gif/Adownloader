package com.adownloader.app.capture;

import static org.junit.Assert.*;

import androidx.test.core.app.ApplicationProvider;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** A stalled capture's report says what the page's player and its requests were doing. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class CaptureStallReportTest {
  @Test
  public void stallKeepsPlayerStateAndRequestFailures() throws Exception {
    Object session = new Object();
    MseCapture capture =
        MseCapture.start(ApplicationProvider.getApplicationContext(), session, "제목", true);
    try {
      JSONObject player = new JSONObject().put("readyState", 2).put("networkState", 2).put("errorCode", 0);
      JSONObject withPlayer = new JSONObject().put("visibility", "hidden").put("player", player);
      JSONObject noPlayer = new JSONObject().put("visibility", "visible").put("player", JSONObject.NULL);
      MseCapture.receive(session, new JSONObject().put("kind", "mse-state-result").put("state", withPlayer));
      // A frame without a player answers too: it does not replace the one that has one.
      MseCapture.receive(session, new JSONObject().put("kind", "mse-state-result").put("state", noPlayer));
      MseCapture.requestFailed(403);
      MseCapture.requestFailed(403);
      MseCapture.requestFailed(200);
      MseCapture.requestError(session, "NS_ERROR_NET_TIMEOUT");
      // Another page's request is not this capture's.
      MseCapture.requestError(new Object(), "NS_ERROR_NET_RESET");
      capture.noteStall(new JSONObject().put("action", "RESUME_1").put("noDataS", 90));

      JSONObject report = capture.report();
      JSONArray stalls = report.getJSONArray("stalls");
      assertEquals(1, stalls.length());
      JSONObject stall = stalls.getJSONObject(0);
      assertEquals("RESUME_1", stall.getString("action"));
      assertEquals("hidden", stall.getJSONObject("page").getString("visibility"));
      assertEquals(2, stall.getJSONObject("page").getJSONObject("player").getInt("readyState"));
      JSONArray failures = report.getJSONArray("requestFailures");
      assertEquals(2, failures.length());
      assertEquals(403, failures.getJSONObject(0).getInt("status"));
      assertEquals(2, failures.getJSONObject(0).getInt("count"));
      assertEquals("NS_ERROR_NET_TIMEOUT", failures.getJSONObject(1).getString("error"));
    } finally {
      capture.discard();
    }
  }
}
