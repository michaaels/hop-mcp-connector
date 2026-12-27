package io.github.michaaels.hop.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.net.ssl.SSLContext;
import org.apache.hop.core.HopEnvironment;
import org.apache.hop.core.variables.Variables;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Everything that needs a Hop server, against a real one in this process. */
class HopServerIntegrationTest {
  private static final HopMcpPermissions ALL =
      new HopMcpPermissions(true, true, true, false, true, true);

  @TempDir static Path serverHome;
  private static HopServerFixture server;

  @TempDir Path project;
  private HopMcpService service;

  @BeforeAll
  static void startServer() throws Exception {
    HopEnvironment.init();
    server = new HopServerFixture(serverHome);
  }

  @AfterAll
  static void stopServer() throws Exception {
    server.close();
  }

  @BeforeEach
  void configureEverythingThroughTheTools() throws Exception {
    project = project.toRealPath();
    service = service(ALL);
    metadata("server", "mini", server.asMetadata("${SERVER_PASSWORD}"));
    metadata("execution-info-location", "audit", server.folder("audit"));
    Map<String, Object> onServer =
        Map.of(
            "engineRunConfiguration",
            Map.of("Local", Map.of()),
            "executionInfoLocationName",
            "audit");
    metadata("pipeline-run-configuration", "on server", onServer);
    metadata("workflow-run-configuration", "on server", onServer);
    metadata("pipeline-run-configuration", "remote", remote("mini"));
    metadata("workflow-run-configuration", "remote", remote("mini"));
    metadata(
        "execution-info-location",
        "remote audit",
        Map.of(
            "executionInfoLocation",
            Map.of("remote-location", Map.of("server", "mini", "location", "audit"))));
    if (server.auditFolder("audit") == null) {
      onServer("audit", server.folder("audit"), null, true);
    }
    metadata(
        "rdbms",
        "db",
        Map.of(
            "rdbms", Map.of("H2", Map.of("databaseName", "mem:x", "port", "", "username", "sa"))));
  }

  @AfterEach
  void close() {
    service.close();
  }

  @Test
  void runsOnTheServerAndReadsItsAuditAndItsLog() throws Exception {
    query("query.hpl", "SELECT 7 AS TOTAL");
    Map<?, ?> setup =
        (Map<?, ?>) service.resolveConfiguration("query.hpl", "remote", null).get("remote");
    assertEquals(List.of(), setup.get("problems"));
    assertEquals(List.of("remote audit"), setup.get("audit_readable_through"));

    String local = channel(service.execute("query.hpl", "on server", Map.of(), 60));
    Map<String, Object> result = service.execute("query.hpl", "remote", Map.of(), 60, "detailed");
    assertEquals(true, result.get("ok"), result::toString);
    assertNotEquals(local, channel(result));
    assertTrue(logOf(local).contains("Read - "), "The log of an earlier run is kept");
    Map<?, ?> remote = (Map<?, ?>) result.get("remote");
    assertEquals(List.of(), remote.get("problems"));
    String execution = (String) remote.get("audit_execution_id");
    assertFalse(execution.isEmpty());

    Map<String, Object> detail = service.executionDetail("remote audit", execution);
    assertEquals(true, detail.get("logging_available"));
    assertEquals("Detailed", detail.get("log_level"));
    assertEquals(
        remote.get("server_object_id"),
        ((Map<?, ?>) detail.get("execution")).get("server_object_id"));
    Map<String, Object> log = service.executionLog("remote audit", execution, null, 1024);
    assertEquals(true, log.get("eof"));
    assertTrue(((String) log.get("text")).contains("Finished processing"));
    String copied = logOf(channel(result));
    assertTrue(copied.contains("Read.0"), copied);
  }

  @Test
  void readsTheRowsThatTheServerKeptInItsAudit() throws Exception {
    metadata(
        "execution-data-profile",
        "rows",
        Map.of(
            "sampler",
            List.of(
                Map.of("FirstRowsExecutionDataSampler", Map.of("sampleSize", "2")),
                Map.of("BasicDataProfilingRowsExecutionDataSampler", Map.of()))));
    metadata(
        "pipeline-run-configuration",
        "on server with rows",
        Map.of(
            "engineRunConfiguration",
            Map.of("Local", Map.of()),
            "executionInfoLocationName",
            "audit",
            "dataProfile",
            "rows"));
    metadata("pipeline-run-configuration", "remote rows", remote("mini", "on server with rows"));
    query("rows.hpl", "SELECT X + 0 AS TOTAL FROM SYSTEM_RANGE(1, 5)");
    Map<String, Object> result = service.execute("rows.hpl", "remote rows", Map.of(), 60);
    assertEquals(true, result.get("ok"), result::toString);
    String execution = (String) ((Map<?, ?>) result.get("remote")).get("audit_execution_id");

    // The server stores the rows right after the last state of the run.
    await(() -> Boolean.TRUE.equals(profile(execution, "End").get("complete")));
    Map<?, ?> read = profile(execution, "Read");
    assertEquals(List.of(1L, 2L), read.get("samples"));
    assertEquals(List.of(), read.get("measures"));
    Map<?, ?> end = profile(execution, "End");
    assertEquals(2L, end.get("observed_rows"));
    assertTrue(
        ((List<?>) end.get("measures"))
            .contains(Map.of("measure", "nr_non_nulls", "copy", "0", "value", 5L)),
        end::toString);
  }

  private Map<?, ?> profile(String execution, String transform) {
    try {
      Map<String, Object> profile =
          service.dataProfile("remote audit", execution, transform, List.of("TOTAL"));
      return (Map<?, ?>) ((Map<?, ?>) profile.get("fields")).get("TOTAL");
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  @Test
  void findsAndFixesAWorkflowThatFailsOnTheServer() throws Exception {
    String sha256 = query("child.hpl", "SELEC 7 AS TOTAL");
    service.mutateDefinition(
        "parent.hwf",
        null,
        List.of(
            component("SPECIAL", "Start", Map.of()),
            component(
                "PIPELINE",
                "Load",
                Map.of("filename", "${PROJECT_HOME}/child.hpl", "run_configuration", "on server")),
            Map.of("operation", "add_hop", "from", "Start", "to", "Load", "unconditional", true)),
        null,
        true);
    Map<String, Object> failed = service.execute("parent.hwf", "remote", Map.of(), 60);
    assertEquals(false, failed.get("ok"));
    String local = channel(service.execute("child.hpl", "on server", Map.of(), 60));
    assertTrue(logOf(local).contains("level=Error, message=Read - "), "It says why it failed");
    String execution = (String) ((Map<?, ?>) failed.get("remote")).get("audit_execution_id");
    Map<?, ?> audited =
        (Map<?, ?>) service.executionDetail("remote audit", execution).get("execution");
    assertEquals("parent", audited.get("name"));
    Map<String, Object> diagnosis =
        service.diagnoseExecution("remote audit", execution, null, false, -1, 0, 5);
    Map<?, ?> evidence = (Map<?, ?>) diagnosis.get("evidence");
    assertTrue(((Map<?, ?>) evidence.get("logs")).get("errors").toString().contains("Read.0"));
    assertEquals(true, ((Map<?, ?>) evidence.get("metadata")).get("available"));

    service.mutateDefinition(
        "child.hpl",
        null,
        List.of(
            Map.of(
                "operation",
                "update_component",
                "component",
                "Read",
                "properties",
                Map.of("SQL", "SELECT 7 AS TOTAL"))),
        sha256,
        true);
    Map<String, Object> fixed = service.execute("parent.hwf", "remote", Map.of(), 60);
    assertEquals(true, fixed.get("ok"), fixed::toString);
    assertTrue(logOf(channel(failed)).contains("Read.0 - ERROR"));
    assertFalse(logOf(channel(fixed)).contains("ERROR"), "Each run has a log of its own");
  }

  private static String channel(Map<String, Object> result) {
    return (String) result.get("log_channel_id");
  }

  private String logOf(String channel) {
    return service.logs(channel, false, -1, 0).toString();
  }

  @Test
  void tellsTheServerToStopARunThatTakesTooLong() throws Exception {
    endless("endless.hpl");
    Map<String, Object> result = service.execute("endless.hpl", "remote", Map.of(), 3);
    assertEquals(true, result.get("timed_out"));
    assertEquals(false, result.get("ok"));
    await(() -> server.running() == 0);
    // The server writes the end of a run to its audit a moment later, and Hop calls it finished.
    await(() -> runs("endless", "finished") == 1);
    assertEquals(0, runs("endless", "running"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"endless.hpl", "endless.hwf"})
  void leavesNothingRunningOnTheServerWhenTheSessionEnds(String path) throws Exception {
    endless("endless.hpl");
    endlessWorkflow("endless.hwf");
    // Started, and with a caller that waits for its end
    for (boolean callerWaits : new boolean[] {false, true}) {
      if (callerWaits) {
        new Thread(
                () ->
                    assertThrows(
                        InterruptedException.class,
                        () -> service.execute(path, "remote", Map.of(), 60)))
            .start();
      } else {
        service.startExecution(path, "remote", Map.of(), 60);
      }
      await(() -> server.running() == 1);
      service.close();
      await(() -> server.running() == 0);
      service = service(ALL);
    }
  }

  @Test
  void leavesNothingRunningWhenTheSessionEndsWhileARunStarts() throws Exception {
    endless("endless.hpl");
    endlessWorkflow("endless.hwf");
    for (int i = 0; i < 12; i++) {
      service.startExecution(i % 2 == 0 ? "endless.hwf" : "endless.hpl", "remote", Map.of(), 60);
      Thread.sleep(i * 12L);
      service.close();
      // The process would end here, so nothing that this session does later counts.
      await(() -> server.running() == 0);
      Thread.sleep(100);
      assertEquals(0, server.running(), "Run " + i + " started after it was stopped");
      service = service(ALL);
    }
  }

  @Test
  void usesAHopServerOnlyWithItsPermission() throws Exception {
    query("query.hpl", "SELECT 1 AS N");
    try (HopMcpService local =
        service(new HopMcpPermissions(true, true, true, false, true, false))) {
      McpException run =
          assertThrows(
              McpException.class, () -> local.execute("query.hpl", "remote", Map.of(), 10));
      assertEquals("REMOTE_EXECUTION_DISABLED", run.code());
      McpException write =
          assertThrows(
              McpException.class,
              () ->
                  local.mutateMetadata(
                      "execution-info-location", "x", server.folder("x"), null, true, "mini"));
      assertEquals("REMOTE_EXECUTION_DISABLED", write.code());
    }
    assertNull(server.auditFolder("x"));
  }

  @Test
  void undoesAnAuditLocationThatItWroteOnTheServer() throws Exception {
    Map<String, Object> created = onServer("undo", server.folder("a"), null, true);
    String first = (String) created.get("new_sha256");
    assertEquals(serverHome.resolve("a").toString(), server.auditFolder("undo"));
    assertThrows(
        IllegalArgumentException.class, () -> onServer("undo", server.folder("b"), null, true));
    assertEquals(false, onServer("undo", server.folder("a"), null, true).get("changed"));
    Map<String, Object> changed = onServer("undo", server.folder("b"), first, true);
    assertEquals(serverHome.resolve("b").toString(), server.auditFolder("undo"));

    String change = (String) changed.get("transaction_id");
    assertThrows(McpException.class, () -> service.rollbackMutation(change, first));
    service.rollbackMutation(change, (String) changed.get("new_sha256"));
    assertEquals(serverHome.resolve("a").toString(), server.auditFolder("undo"));
    service.rollbackMutation((String) created.get("transaction_id"), first);
    assertNull(server.auditFolder("undo"));
    assertThrows(
        IllegalArgumentException.class,
        () -> service.mutateMetadata("server", "x", Map.of("hostname", "h"), null, true, "mini"));
  }

  @Test
  void saysWhatToFixWhenTheServerOrItsAuditCannotBeUsed() throws Exception {
    assertEquals("success", test("server", "mini").get("status"));
    assertNotNull(test("server", "mini").get("server"));
    assertEquals("success", test("execution-info-location", "remote audit").get("status"));

    metadata("server", "wrong password", server.asMetadata("${WRONG_PASSWORD}"));
    metadata(
        "server",
        "nothing there",
        HopServerFixture.serverMetadata(HopServerFixture.freePort(), "${SERVER_PASSWORD}"));
    metadata("server", "no variable", server.asMetadata("${NOT_DEFINED}"));
    metadata(
        "execution-info-location",
        "unknown there",
        Map.of(
            "executionInfoLocation",
            Map.of("remote-location", Map.of("server", "mini", "location", "none"))));
    assertHint("server", "wrong password", "rejected the user or the password", "pwd/hop.pwd");
    assertHint("server", "nothing there", "Nothing accepts connections", "Start hop-server");
    assertHint("server", "no variable", "NOT_DEFINED", "Define them");
    assertHint(
        "execution-info-location",
        "unknown there",
        "does not have the audit location",
        "hop_mutate_metadata");

    query("query.hpl", "SELECT 1 AS N");
    metadata("pipeline-run-configuration", "wrong", remote("wrong password"));
    McpException rejected =
        assertThrows(McpException.class, () -> service.execute("query.hpl", "wrong", Map.of(), 10));
    assertEquals("HOP_SERVER_UNAUTHORIZED", rejected.code());
    metadata("pipeline-run-configuration", "incomplete", remote("no variable"));
    McpException incomplete =
        assertThrows(
            McpException.class, () -> service.execute("query.hpl", "incomplete", Map.of(), 10));
    assertEquals("REMOTE_RUN_NOT_READY", incomplete.code());
    assertTrue(incomplete.getMessage().contains("NOT_DEFINED"));
    McpException history =
        assertThrows(
            McpException.class,
            () -> service.executionHistory("unknown there", null, null, null, null, 0, 1));
    assertEquals("HOP_SERVER_AUDIT_UNAVAILABLE", history.code());
  }

  @Test
  void keepsVerifyingCertificatesAfterTalkingToAServer() throws Exception {
    SSLContext before = SSLContext.getDefault();
    test("server", "mini");
    query("query.hpl", "SELECT 1 AS N");
    service.execute("query.hpl", "remote", Map.of(), 60);
    assertSame(before, SSLContext.getDefault());
  }

  private void assertHint(String type, String name, String message, String hint) throws Exception {
    Map<String, Object> result = test(type, name);
    assertEquals("failure", result.get("status"));
    assertTrue(((String) result.get("message")).contains(message), result::toString);
    assertTrue(((String) result.get("hint")).contains(hint), result::toString);
    assertFalse(JsonUtil.toJson(result).contains(HopServerFixture.PASSWORD));
  }

  private Map<String, Object> test(String type, String name) throws Exception {
    return service.testConnection(type, name, 20);
  }

  private void metadata(String type, String name, Map<String, Object> object) throws Exception {
    Map<String, Object> result = service.mutateMetadata(type, name, object, null, true, null);
    assertEquals(true, result.get("applied"));
  }

  private Map<String, Object> onServer(
      String name, Map<String, Object> object, String sha256, boolean apply) throws Exception {
    return service.mutateMetadata("execution-info-location", name, object, sha256, apply, "mini");
  }

  private String query(String path, String sql) throws Exception {
    return (String)
        service
            .mutateDefinition(
                path,
                null,
                List.of(
                    component("TableInput", "Read", Map.of("CONNECTIONNAME", "db", "SQL", sql)),
                    component("Dummy", "End", Map.of()),
                    Map.of("operation", "add_hop", "from", "Read", "to", "End")),
                null,
                true)
            .get("new_sha256");
  }

  private void endless(String path) throws Exception {
    service.mutateDefinition(
        path,
        null,
        List.of(
            component(
                "RowGenerator", "Rows", Map.of("never_ending", true, "interval_in_ms", "200"))),
        null,
        true);
  }

  private void endlessWorkflow(String path) throws Exception {
    service.mutateDefinition(
        path,
        null,
        List.of(
            component("SPECIAL", "Start", Map.of()),
            component(
                "PIPELINE",
                "Go",
                Map.of(
                    "filename", "${PROJECT_HOME}/endless.hpl", "run_configuration", "on server")),
            Map.of("operation", "add_hop", "from", "Start", "to", "Go", "unconditional", true)),
        null,
        true);
  }

  private static Map<String, Object> component(
      String plugin, String name, Map<String, Object> properties) {
    Map<String, Object> operation = new LinkedHashMap<>();
    operation.put("operation", "add_component");
    operation.put("plugin_id", plugin);
    operation.put("name", name);
    if (!properties.isEmpty()) operation.put("properties", properties);
    return operation;
  }

  private int runs(String name, String status) {
    try {
      return (int)
          service.executionHistory("remote audit", name, status, null, null, 0, 10).get("returned");
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (!condition.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, "The server did not reach the expected state");
      Thread.sleep(50);
    }
  }

  private static Map<String, Object> remote(String server) {
    return remote(server, "on server");
  }

  private static Map<String, Object> remote(String server, String configuration) {
    return Map.of(
        "engineRunConfiguration",
        Map.of(
            "Remote",
            Map.of(
                "hop_server",
                server,
                "run_config",
                configuration,
                "export_resources",
                true,
                "server_poll_delay",
                500,
                "server_poll_interval",
                500)));
  }

  private HopMcpService service(HopMcpPermissions permissions) throws Exception {
    Variables variables = new Variables();
    variables.initializeFrom(null);
    variables.setVariable("PROJECT_HOME", project.toString());
    variables.setVariable("SERVER_PASSWORD", HopServerFixture.PASSWORD);
    variables.setVariable("WRONG_PASSWORD", "not-" + HopServerFixture.PASSWORD);
    Files.createDirectories(project.resolve("metadata"));
    return new HopMcpService(
        new ProjectFiles(project),
        variables,
        HopServerFixture.provider(project.resolve("metadata"), variables),
        permissions,
        null,
        HopSemanticEventSink.NONE);
  }
}
