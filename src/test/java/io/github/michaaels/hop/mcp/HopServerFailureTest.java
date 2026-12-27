package io.github.michaaels.hop.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;

class HopServerFailureTest {
  @Test
  void namesTheReasonUnderTheLayersThatWrapIt() {
    Map<Exception, String> reasons = new LinkedHashMap<>();
    reasons.put(new UnknownHostException("mini.invalid"), "HOP_SERVER_HOST_UNKNOWN");
    reasons.put(new ConnectException("Connection refused"), "HOP_SERVER_REFUSED");
    reasons.put(new NoRouteToHostException("No route to host"), "HOP_SERVER_UNREACHABLE");
    reasons.put(new SocketTimeoutException("Read timed out"), "HOP_SERVER_TIMEOUT");
    reasons.put(new HttpConnectTimeoutException("connect timed out"), "HOP_SERVER_TIMEOUT");
    reasons.put(new SSLHandshakeException("PKIX path building failed"), "HOP_SERVER_TLS");
    reasons.put(new IOException("HTTP Status 401 - x"), "HOP_SERVER_UNAUTHORIZED");
    reasons.put(new IOException("HTTP Status 404 - x"), "HOP_SERVER_NOT_FOUND");
    reasons.put(new IOException("HTTP Status 500 - x"), "HOP_SERVER_ERROR");
    reasons.forEach(
        (reason, code) -> {
          ConnectException general = new ConnectException("general");
          general.initCause(reason);
          HopServerFailure found =
              HopServerFailure.of(new RuntimeException("http://user:pw@mini:8181", general));
          assertEquals(code, found.code());
          assertFalse(found.hint().isBlank());
          assertFalse((found.message() + found.hint()).contains("pw@"));
        });
  }

  @Test
  void tellsSilenceFromAnAnswer() {
    for (Exception silent :
        List.of(
            new ConnectException("refused"),
            new RuntimeException(new SocketTimeoutException("late")),
            HopServerFailure.disconnected().exception(),
            HopServerFailure.of(new NoRouteToHostException("x")).exception())) {
      assertTrue(HopServerFailure.isSilence(silent), silent::toString);
    }
    for (Exception answered :
        List.of(
            new IOException("HTTP Status 500 - x"),
            HopServerFailure.ofStatus(401).exception(),
            HopServerFailure.ofStatus(404).exception(),
            new IllegalStateException("The answer is not XML"))) {
      assertFalse(HopServerFailure.isSilence(answered), answered::toString);
    }
  }

  @Test
  void leavesOtherProblemsAlone() {
    assertNull(HopServerFailure.of(new IllegalStateException("no such plugin")));
    assertNull(HopServerFailure.of(null));
    Exception circular = new Exception("a");
    circular.initCause(new Exception("b", circular));
    assertNull(HopServerFailure.of(circular));
  }

  @Test
  void isRetryableAndSaysWhetherTheTimeRanOut() {
    McpException timeout = HopServerFailure.of(new SocketTimeoutException("x")).exception();
    assertEquals("TIMEOUT", timeout.category());
    assertTrue(timeout.retryable());
    McpException refused = HopServerFailure.of(new ConnectException("x")).exception();
    assertEquals("PRECONDITION_FAILED", refused.category());
    assertTrue(refused.retryable());
  }
}
