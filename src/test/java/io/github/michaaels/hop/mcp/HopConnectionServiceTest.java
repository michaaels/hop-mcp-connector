package io.github.michaaels.hop.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.hop.core.HopEnvironment;
import org.apache.hop.core.database.DatabaseMeta;
import org.apache.hop.core.database.DatabaseTestResults;
import org.apache.hop.core.variables.Variables;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class HopConnectionServiceTest {
  @BeforeAll
  static void initializeHopPlugins() throws Exception {
    HopEnvironment.init();
  }

  @Test
  void usesNativeProbeWithBoundedVariablesAndRedactsDiagnostics() throws Exception {
    AtomicReference<String> configuredTimeout = new AtomicReference<>();

    HopConnectionService service =
        new HopConnectionService(
            null,
            new Variables(),
            true,
            (database, variables) -> {
              configuredTimeout.set(variables.getVariable("HOP_DATABASE_CONNECTION_TIMEOUT"));
              DatabaseTestResults result = new DatabaseTestResults();
              result.setSuccess(false);
              result.setMessage("jdbc:postgresql://user:secret@example/db?password=second-secret");
              return result;
            },
            name -> null);

    Map<String, Object> result = service.testConnection("DWH_PROD", 3);

    assertEquals("3", configuredTimeout.get());
    assertEquals("failure", result.get("status"));
    assertFalse(String.valueOf(result.get("message")).contains("secret"));
    assertFalse(String.valueOf(result.get("message")).contains("second-secret"));
    assertEquals(true, result.get("redaction_applied"));
  }

  @Test
  void keepsTheReasonOfAFailureWithoutItsStackTrace() throws Exception {
    HopConnectionService service =
        new HopConnectionService(
            null,
            new Variables(),
            true,
            (database, variables) -> {
              DatabaseTestResults result = new DatabaseTestResults();
              result.setMessage(
                  """
                  Error connecting to database [db]
                  The connection attempt failed.

                  The connection attempt failed.
                  \tat org.postgresql.Driver.connect(Driver.java:297)
                  \tat java.sql/java.sql.DriverManager.getConnection(DriverManager.java:683) ~[?:?]
                  Caused by: java.net.UnknownHostException: db.invalid
                  \t... 12 more
                  """);
              return result;
            },
            name -> null);

    Map<String, Object> result = service.testConnection("db", 3);

    assertEquals(
        """
        Error connecting to database [db]
        The connection attempt failed.
        Caused by: java.net.UnknownHostException: db.invalid""",
        result.get("message"));
    assertEquals(true, String.valueOf(result.get("hint")).contains("does not resolve"));
  }

  @Test
  void contactsNothingWhileAVariableOfTheConnectionOrItsTunnelHasNoValue() throws Exception {
    DatabaseMeta connection = new DatabaseMeta();
    connection.setDatabaseType("H2");
    connection.setHostname("db.example.com");
    connection.setUsername("${DB_USER}");
    connection.setPassword("${DB_PASSWORD}");
    connection.setSshTunnelEnabled(true);
    connection.setSshTunnelHost("${JUMP_HOST}");
    connection.setSshTunnelPassword("${JUMP_PASSWORD}");
    Variables variables = new Variables();
    variables.setVariable("DB_USER", "etl");
    HopConnectionService service =
        new HopConnectionService(
            null,
            variables,
            true,
            (database, bounded) -> {
              throw new AssertionError("probe must not run");
            },
            name -> connection);

    Map<String, Object> result = service.testConnection("db", 3);

    assertEquals("failure", result.get("status"));
    assertEquals(
        List.of("DB_PASSWORD", "JUMP_HOST", "JUMP_PASSWORD"), result.get("unresolved_variables"));
  }

  @Test
  void deniesConnectionTestingWithoutDeepCheckAuthorization() {
    HopConnectionService service = new HopConnectionService(null, new Variables(), false);

    assertThrows(
        SecurityException.class,
        () -> service.testConnection("DWH_PROD", HopConnectionService.DEFAULT_TIMEOUT_SECONDS));
  }

  @Test
  void validatesTimeoutBoundsBeforeContactingMetadata() {
    HopConnectionService service = new HopConnectionService(null, new Variables(), true);

    assertThrows(IllegalArgumentException.class, () -> service.testConnection("DWH_PROD", 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> service.testConnection("DWH_PROD", HopConnectionService.MAX_TIMEOUT_SECONDS + 1));
  }

  @Test
  void degradedWorkerPropagatesTypedRetryableErrorWithoutRunningProbe() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Future<?> stuck =
        HopDeepCheckExecutor.submit(
            () -> {
              started.countDown();
              while (release.getCount() > 0) {
                try {
                  release.await();
                } catch (InterruptedException ignored) {
                  /* simulate JDBC */
                }
              }
              return null;
            });
    try {
      assertEquals(true, started.await(5, TimeUnit.SECONDS));
      HopDeepCheckExecutor.cancel(stuck, true);
      HopConnectionService service =
          new HopConnectionService(
              null,
              new Variables(),
              true,
              (database, variables) -> {
                throw new AssertionError("probe must not run");
              },
              name -> null);
      McpException error =
          assertThrows(McpException.class, () -> service.testConnection("DWH_PROD", 1));
      assertEquals("DEEP_CHECK_WORKER_UNHEALTHY", error.code());
      assertEquals("PRECONDITION_FAILED", error.category());
      assertEquals(true, error.retryable());
    } finally {
      release.countDown();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while ("DEGRADED".equals(HopDeepCheckExecutor.metrics().get("health"))
          && System.nanoTime() < deadline) Thread.sleep(10);
    }
  }
}
