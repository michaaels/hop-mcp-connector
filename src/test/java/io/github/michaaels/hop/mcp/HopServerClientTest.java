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
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.hop.core.HopClientEnvironment;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.server.HopServerMeta;
import org.apache.hop.www.HopServerWorkflowStatus;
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
    answer("/hop/api/v1/metadata/list/execution-info-location", 200, "[\"other\",\"my audit\"]");
    answer(
        "/hop/api/v1/metadata/execution-info-location/my%20audit", 200, "{\"name\":\"my audit\"}");
    assertEquals(
        "{\"name\":\"my audit\"}",
        client(port()).readMetadata("execution-info-location", "my audit"));
    assertEquals(2, requests.size());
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
    // It does not ask for what is not there, because the server would log an error for that.
    answer("/hop/api/v1/metadata/list/execution-info-location", 200, "[\"audit\"]");
    assertNull(client(port()).readMetadata("execution-info-location", "none"));
    assertEquals(1, requests.size(), requests::toString);

    http.removeContext("/hop/api/v1/metadata/list/execution-info-location");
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
  void saysThatTheServerCannotReadAPasswordWithOtherThanAsciiCharacters() throws Exception {
    answer("/hop/stopPipeline", 401, "");
    McpException plain =
        assertThrows(McpException.class, () -> client(port()).stopPipeline("load", "1"));
    assertTrue(plain.getMessage().contains("pwd/hop.pwd of the server"), plain.getMessage());
    HopServerClient accented =
        new HopServerClient(
            new HopServerMeta("s", "127.0.0.1", "" + port(), "cluster", "contraseña"),
            new Variables());
    McpException unreadable =
        assertThrows(McpException.class, () -> accented.stopPipeline("load", "1"));
    assertEquals("HOP_SERVER_UNAUTHORIZED", unreadable.code());
    assertTrue(unreadable.getMessage().contains("ñ or a letter with an accent"));
    assertFalse(unreadable.getMessage().contains("contraseña"));
    assertNull(accented.explained(null));
    assertEquals("HOP_SERVER_ERROR", accented.explained(HopServerFailure.ofStatus(500)).code());
  }

  @Test
  void saysThatTheConnectionEndedWithoutAnAnswer() throws Exception {
    http.createContext("/hop/stopPipeline", com.sun.net.httpserver.HttpExchange::close);
    McpException ended =
        assertThrows(McpException.class, () -> client(port()).stopPipeline("load", "1"));
    assertEquals("HOP_SERVER_DISCONNECTED", ended.code());
    assertTrue(HopServerFailure.isSilence(ended));
  }

  @Test
  void boundsAnAnswerAndHidesTheAddressAndTheUser() throws Exception {
    answer("/hop/api/v1/metadata/list/server", 200, "[\"x\",\"y\"]");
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
  void deliversAStopThoughItsThreadIsInterrupted() throws Exception {
    answer("/hop/stopPipeline", 200, "<webresult/>");
    Thread.currentThread().interrupt();
    client(port()).stopPipeline("load", "id");
    assertTrue(Thread.interrupted(), "The thread still knows that it was interrupted");
    assertEquals(1, requests.size());

    // A session that ends interrupts more than once, also while the request is on its way.
    CountDownLatch arrived = new CountDownLatch(1);
    CountDownLatch answer = new CountDownLatch(1);
    http.createContext(
        "/hop/stopWorkflow",
        exchange -> {
          arrived.countDown();
          await(answer);
          requests.add("stopped");
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        });
    answer("/hop/workflowStatus", 200, workflow("Halting"));
    AtomicReference<Object> result = new AtomicReference<>();
    Thread stopping =
        new Thread(
            () -> {
              try {
                result.set(client(port()).stopWorkflow("main", "id"));
              } catch (Exception failure) {
                result.set(failure);
              }
            });
    stopping.start();
    assertTrue(arrived.await(10, TimeUnit.SECONDS));
    stopping.interrupt();
    answer.countDown();
    stopping.join(10_000);
    assertEquals(true, result.get());
    assertTrue(requests.contains("stopped"), requests::toString);
  }

  @Test
  void repeatsTheStopOfAWorkflowUntilItHolds() throws Exception {
    // It was told before it started, and forgot it when it did.
    Iterator<String> states = List.of("Stopped", "Waiting", "Running", "Halting").iterator();
    answer("/hop/stopWorkflow", 200, "<webresult/>");
    answers("/hop/workflowStatus", () -> workflow(states.next()));
    assertTrue(client(port()).stopWorkflow("main", "id"));
    assertFalse(states.hasNext());
    assertEquals(4, requests.stream().filter(r -> r.startsWith("/hop/stopWorkflow")).count());

    http.removeContext("/hop/workflowStatus");
    answer("/hop/workflowStatus", 200, workflow("Running"));
    assertFalse(client(port(), Duration.ofMillis(400)).stopWorkflow("main", "id"));

    // Its end date tells a workflow that was stopped from one that did not start.
    HopServerWorkflowStatus ended = new HopServerWorkflowStatus("main", "id", "Stopped");
    ended.setExecutionEndDate(new Date());
    http.removeContext("/hop/workflowStatus");
    answer("/hop/workflowStatus", 200, ended.getXml());
    requests.clear();
    assertTrue(client(port()).stopWorkflow("main", "id"));
    assertEquals(2, requests.size(), requests::toString);
  }

  @Test
  void stopsWhatItTakesOffTheServer() throws Exception {
    for (String path :
        List.of("stopPipeline", "removePipeline", "stopWorkflow", "removeWorkflow")) {
      answer("/hop/" + path, 200, "<webresult/>");
    }
    client(port()).removePipeline("load", "1");
    client(port()).removeWorkflow("main", "2");
    assertEquals(
        List.of(
            "/hop/stopPipeline/?name=load&id=1&xml=Y",
            "/hop/removePipeline/?name=load&id=1&xml=Y",
            "/hop/stopWorkflow/?name=main&id=2&xml=Y",
            "/hop/removeWorkflow/?name=main&id=2&xml=Y"),
        requests.stream().map(request -> request.substring(0, request.indexOf(' '))).toList());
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

  private static String workflow(String state) throws HopException {
    return new HopServerWorkflowStatus("main", "id", state).getXml();
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private void answer(String path, int status, String body) {
    answers(path, status, () -> body);
  }

  private void answers(String path, Callable<String> body) {
    answers(path, 200, body);
  }

  private void answers(String path, int status, Callable<String> body) {
    // The JDK server matches the decoded path of a request.
    http.createContext(
        path.replace("%20", " "),
        exchange -> {
          byte[] bytes;
          try {
            bytes = body.call().getBytes(StandardCharsets.UTF_8);
          } catch (Exception failure) {
            throw new IOException(failure);
          }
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
