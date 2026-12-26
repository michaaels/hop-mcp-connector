package io.github.michaaels.hop.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.hop.core.HopClientEnvironment;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.server.HopServerMeta;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HopServerClientTest {
  private final List<String> requests = new CopyOnWriteArrayList<>();
  private HttpServer http;

  @BeforeAll
  static void initializeHop() throws Exception {
    HopClientEnvironment.init();
  }

  @BeforeEach
  void start() throws Exception {
    http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    http.start();
  }

  @AfterEach
  void stop() {
    http.stop(0);
  }

  @Test
  void sendsTheUserAndReadsAnObject() throws Exception {
    answer(
        "/hop/api/v1/metadata/execution-info-location/my%20audit", 200, "{\"name\":\"my audit\"}");
    assertEquals(
        "{\"name\":\"my audit\"}",
        client(port()).readMetadata("execution-info-location", "my audit"));
    assertEquals(1, requests.size());
    assertTrue(
        requests.getFirst().endsWith("Basic Y2x1c3RlcjpzZWNyZXQtdmFsdWU="), requests::toString);
  }

  @Test
  void neverFollowsARedirectWithTheCredentials() throws Exception {
    http.createContext(
        "/hop",
        exchange -> {
          requests.add(exchange.getRequestURI().toString());
          exchange
              .getResponseHeaders()
              .add("Location", "http://127.0.0.1:" + port() + "/elsewhere");
          exchange.sendResponseHeaders(302, -1);
          exchange.close();
        });
    McpException refused =
        assertThrows(McpException.class, () -> client(port()).readMetadata("server", "x"));
    assertEquals("HOP_SERVER_ERROR", refused.code());
    assertEquals(1, requests.size());
  }

  @Test
  void tellsAMissingObjectFromAServerWithoutTheApi() throws Exception {
    answer("/hop/api/v1/metadata/types", 200, "[]");
    assertNull(client(port()).readMetadata("execution-info-location", "none"));
    http.removeContext("/hop/api/v1/metadata/types");
    McpException old =
        assertThrows(
            McpException.class,
            () -> client(port()).readMetadata("execution-info-location", "none"));
    assertEquals("HOP_SERVER_WITHOUT_METADATA_API", old.code());
  }

  @Test
  void boundsAnAnswerAndHidesTheAddressAndTheUser() throws Exception {
    answer(
        "/hop/api/v1/metadata/server/x", 200, "x".repeat(HopServerClient.MAX_METADATA_BYTES + 1));
    IOException large =
        assertThrows(IOException.class, () -> client(port()).readMetadata("server", "x"));
    assertTrue(large.getMessage().contains("size limit"));

    answer("/hop/api/v1/metadata/server/y", 401, "for cluster on this host");
    McpException unauthorized =
        assertThrows(McpException.class, () -> client(port()).readMetadata("server", "y"));
    assertEquals("HOP_SERVER_UNAUTHORIZED", unauthorized.code());
    for (String hidden : List.of("cluster", "127.0.0.1", "secret-value")) {
      assertFalse(unauthorized.getMessage().contains(hidden), unauthorized.getMessage());
    }
  }

  @Test
  void boundsTheTimeToReadAnAnswerThatStopsHalfway() throws Exception {
    CountDownLatch end = new CountDownLatch(1);
    http.createContext(
        "/hop",
        exchange -> {
          exchange.sendResponseHeaders(200, 1_000);
          exchange.getResponseBody().write("{\"name\"".getBytes(StandardCharsets.UTF_8));
          exchange.getResponseBody().flush();
          try {
            end.await(30, TimeUnit.SECONDS);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
          exchange.close();
        });
    try {
      McpException late =
          assertTimeoutPreemptively(
              Duration.ofSeconds(10),
              () ->
                  assertThrows(
                      McpException.class,
                      () -> client(port(), Duration.ofSeconds(1)).readMetadata("server", "x")));
      assertEquals("HOP_SERVER_TIMEOUT", late.code());
    } finally {
      end.countDown();
    }
  }

  @Test
  void endsTheWaitForWhatHopDoesWithoutALimit() throws Exception {
    assertEquals("read", HopServerClient.within(Duration.ofSeconds(20), () -> "read"));
    IOException broken = new IOException("broken");
    assertSame(
        broken,
        assertThrows(
            IOException.class,
            () ->
                HopServerClient.within(
                    Duration.ofSeconds(20),
                    () -> {
                      throw broken;
                    })));
    CountDownLatch never = new CountDownLatch(1);
    McpException late =
        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            () ->
                assertThrows(
                    McpException.class,
                    () ->
                        HopServerClient.within(
                            Duration.ofMillis(200),
                            () -> {
                              never.await();
                              return null;
                            })));
    assertEquals("HOP_SERVER_TIMEOUT", late.code());
  }

  @Test
  void failsAtOnceWhenNothingListens() throws Exception {
    int closed = HopServerFixture.freePort();
    assertThrows(
        ConnectException.class, () -> client(closed).requireListener(Duration.ofSeconds(2)));
    client(port()).requireListener(Duration.ofSeconds(2));
    HopServerMeta invalid = new HopServerMeta("s", "127.0.0.1", "x", "cluster", "");
    assertThrows(
        IllegalArgumentException.class,
        () -> new HopServerClient(invalid, new Variables()).requireListener(Duration.ofSeconds(2)));
  }

  private int port() {
    return http.getAddress().getPort();
  }

  private static HopServerClient client(int port) {
    return client(port, Duration.ofSeconds(20));
  }

  private static HopServerClient client(int port, Duration timeout) {
    Variables variables = new Variables();
    variables.setVariable("SERVER_PASSWORD", "secret-value");
    return new HopServerClient(
        new HopServerMeta("s", "127.0.0.1", "" + port, "cluster", "${SERVER_PASSWORD}"),
        variables,
        timeout);
  }

  private void answer(String path, int status, String body) {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    // The JDK server matches the decoded path of a request.
    http.createContext(
        path.replace("%20", " "),
        exchange -> {
          requests.add(
              exchange.getRequestURI()
                  + " "
                  + exchange.getRequestHeaders().getFirst("Authorization"));
          exchange.sendResponseHeaders(status, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
  }
}
