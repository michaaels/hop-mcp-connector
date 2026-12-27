package io.github.michaaels.hop.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.hop.core.HopEnvironment;
import org.apache.hop.core.database.DatabaseMeta;
import org.apache.hop.core.encryption.Encr;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.execution.ExecutionInfoLocation;
import org.apache.hop.execution.remote.RemoteExecutionInfoLocation;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.metadata.serializer.json.JsonMetadataProvider;
import org.apache.hop.metadata.serializer.multi.MultiMetadataProvider;
import org.apache.hop.pipeline.config.PipelineRunConfiguration;
import org.apache.hop.pipeline.engines.remote.RemotePipelineRunConfiguration;
import org.apache.hop.server.HopServerMeta;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HopMetadataMutatorTest {
  @TempDir Path temp;
  private Path project;
  private Variables variables;
  private MultiMetadataProvider metadata;
  private HopMetadataMutator mutator;

  @BeforeAll
  static void initializeHop() throws Exception {
    HopEnvironment.init();
  }

  @BeforeEach
  void openProject() throws Exception {
    project = Files.createDirectory(temp.resolve("project")).toRealPath();
    variables = new Variables();
    variables.initializeFrom(null);
    variables.setVariable("PROJECT_HOME", project.toString());
    metadata = provider(project.resolve("metadata"));
    mutator = mutator(metadata);
  }

  @Test
  void configuresARunOnAHopServerWithAnAuditThatCanBeReadFromHere() throws Exception {
    apply(
        "server",
        "HP Mini",
        Map.of(
            "hostname",
            "192.168.1.50",
            "port",
            8181,
            "username",
            "cluster",
            "password",
            "${HP_MINI_PASSWORD}"));
    apply(
        "execution-info-location",
        "audit",
        Map.of(
            "executionInfoLocation",
            Map.of("local-folder", Map.of("rootFolder", "${user.home}/hop-audit"))));
    apply(
        "pipeline-run-configuration",
        "on server",
        Map.of(
            "engineRunConfiguration",
            Map.of("Local", Map.of()),
            "executionInfoLocationName",
            "audit"));
    Map<String, Object> remote =
        apply(
            "pipeline-run-configuration",
            "HP Mini",
            Map.of(
                "engineRunConfiguration",
                Map.of(
                    "Remote",
                    Map.of(
                        "hop_server", "HP Mini",
                        "run_config", "on server",
                        "export_resources", true))));
    apply(
        "execution-info-location",
        "HP Mini audit",
        Map.of(
            "executionInfoLocation",
            Map.of("remote-location", Map.of("server", "HP Mini", "location", "audit"))));

    assertEquals(List.of(), remote.get("warnings"));
    HopServerMeta server = metadata.getSerializer(HopServerMeta.class).load("HP Mini");
    assertEquals("192.168.1.50", server.getHostname());
    assertEquals("8181", server.getPort());
    assertEquals("${HP_MINI_PASSWORD}", server.getPassword());
    RemotePipelineRunConfiguration engine =
        (RemotePipelineRunConfiguration)
            metadata
                .getSerializer(PipelineRunConfiguration.class)
                .load("HP Mini")
                .getEngineRunConfiguration();
    assertEquals("HP Mini", engine.getHopServerName());
    assertEquals("on server", engine.getRunConfigurationName());
    assertTrue(engine.isExportingResources());
    RemoteExecutionInfoLocation reader =
        (RemoteExecutionInfoLocation)
            metadata
                .getSerializer(ExecutionInfoLocation.class)
                .load("HP Mini audit")
                .getExecutionInfoLocation();
    assertEquals("audit", reader.getLocationName());
    assertEquals("remote-location", reader.getPluginId());
  }

  @Test
  void previewsWithoutWritingAndRollsBackACreationAndAChange() throws Exception {
    Map<String, Object> changes = Map.of("hostname", "one.example");
    Map<String, Object> preview = mutator.mutate("server", "s", changes, null, false);
    assertEquals(true, preview.get("preview"));
    assertEquals(true, preview.get("changed"));
    assertFalse(Files.exists(project.resolve("metadata")));

    Map<String, Object> created = mutator.mutate("server", "s", changes, null, true);
    Path file = project.resolve("metadata/server/s.json");
    assertEquals("metadata/server/s.json", created.get("path"));
    assertEquals(preview.get("new_sha256"), created.get("new_sha256"));
    assertEquals(ProjectFiles.sha256(Files.readAllBytes(file)), created.get("new_sha256"));

    Map<String, Object> next = Map.of("hostname", "two.example");
    assertThrows(
        IllegalArgumentException.class, () -> mutator.mutate("server", "s", next, null, true));
    McpException stale =
        assertThrows(
            McpException.class, () -> mutator.mutate("server", "s", next, "0".repeat(64), true));
    assertEquals("STALE_SHA256", stale.code());

    String sha256 = (String) created.get("new_sha256");
    Map<String, Object> changed = mutator.mutate("server", "s", next, sha256, true);
    assertEquals(
        List.of(Map.of("property", "hostname", "from", "one.example", "to", "two.example")),
        changed.get("changes"));
    assertEquals("protected", changed.get("backup"));
    assertEquals("two.example", server("s").getHostname());

    String changeId = (String) changed.get("transaction_id");
    assertTrue(mutator.holds(changeId));
    McpException modified =
        assertThrows(McpException.class, () -> mutator.rollback(changeId, sha256));
    assertEquals("ROLLBACK_STALE_SHA256", modified.code());
    mutator.rollback(changeId, (String) changed.get("new_sha256"));
    assertEquals("one.example", server("s").getHostname());
    mutator.rollback((String) created.get("transaction_id"), sha256);
    assertFalse(Files.exists(file));
    assertNull(server("s"));
  }

  @Test
  void leavesAnUnchangedObjectAsItIs() throws Exception {
    Path file = Files.createDirectories(project.resolve("metadata/server")).resolve("s.json");
    Files.writeString(file, "{\"hostname\":\"h\",\"name\":\"s\",\"port\":\"8181\"}");
    String sha256 = ProjectFiles.sha256(Files.readAllBytes(file));
    Map<String, Object> result =
        mutator.mutate("server", "s", Map.of("hostname", "h"), sha256, true);
    assertEquals(false, result.get("changed"));
    assertEquals(false, result.get("applied"));
    assertEquals(sha256, result.get("new_sha256"));
    assertEquals("{\"hostname\":\"h\",\"name\":\"s\",\"port\":\"8181\"}", Files.readString(file));
    // Asking again for what is already there needs no version, because it writes nothing.
    assertEquals(result, mutator.mutate("server", "s", Map.of("hostname", "h"), null, true));
    assertThrows(
        IllegalArgumentException.class,
        () -> mutator.mutate("server", "s", Map.of("hostname", "other"), null, true));
    assertThrows(
        McpException.class,
        () -> mutator.mutate("server", "s", Map.of("hostname", "h"), "0".repeat(64), true));
  }

  @Test
  void createsAConnectionWithTheDefaultsHopWouldPropose() throws Exception {
    Map<String, Object> created =
        apply(
            "rdbms",
            "sales",
            Map.of(
                "rdbms",
                Map.of(
                    "h2",
                    Map.of(
                        "hostname", "db.example",
                        "databaseName", "sales",
                        "username", "etl",
                        "password", "${DB_PASSWORD}"))));
    assertEquals(List.of("DB_PASSWORD"), created.get("unresolved_variables"));
    DatabaseMeta connection = metadata.getSerializer(DatabaseMeta.class).load("sales");
    assertEquals("H2", connection.getPluginId());
    assertEquals("8082", connection.getPort());
    assertEquals("${DB_PASSWORD}", connection.getPassword());
    assertTrue(connection.supportsBooleanDataType());
    assertEquals("jdbc:h2:tcp://db.example:8082/sales", connection.getURL(variables));
  }

  @Test
  void neverAcceptsASecretOrShowsTheStoredOne() throws Exception {
    String literal = "literal-fixture-password";
    McpException refused = refused("server", "s", Map.of("hostname", "h", "password", literal));
    assertTrue(refused.getMessage().contains("only takes a variable"));
    assertFalse(refused.getMessage().contains(literal));
    refused("server", "s", Map.of("hostname", "h", "password", SensitiveData.REDACTED));
    refused(
        "pipeline-run-configuration",
        "r",
        Map.of(
            "engineRunConfiguration",
            Map.of("Local", Map.of()),
            "configurationVariables",
            List.of(Map.of("name", "API_TOKEN", "value", literal))));
    refused(
        "execution-info-location",
        "a",
        Map.of(
            "executionInfoLocation",
            Map.of("local-folder", Map.of("rootFolder", "sftp://etl:" + literal + "@h/audit"))));

    HopServerMeta stored = new HopServerMeta("stored", "h", "8181", "cluster", literal);
    metadata.getSerializer(HopServerMeta.class).save(stored);
    Map<String, Object> preview =
        mutator.mutate("server", "stored", Map.of("username", "other"), null, false);
    assertFalse(JsonUtil.toJson(preview).contains(literal));
    assertFalse(JsonUtil.toJson(preview).contains("Encrypted"));
    Map<String, Object> replaced =
        mutator.mutate("server", "stored", Map.of("password", "${NEW_PASSWORD}"), null, false);
    assertEquals(
        List.of(
            Map.of(
                "property", "password", "from", SensitiveData.REDACTED, "to", "${NEW_PASSWORD}")),
        replaced.get("changes"));
  }

  @Test
  void hidesTheSecretThatAVariableOfARunHadBefore() throws Exception {
    String literal = "literal-fixture-token";
    Path file =
        Files.createDirectories(project.resolve("metadata/pipeline-run-configuration"))
            .resolve("r.json");
    Files.writeString(
        file,
        """
        {"name":"r","engineRunConfiguration":{"Local":{}},"configurationVariables":[
          {"name":"API_TOKEN","value":"%s","description":""},
          {"name":"REGION","value":"south","description":""}]}
        """
            .formatted(literal));
    Map<String, String> token = Map.of("name", "API_TOKEN", "value", "${API_TOKEN}");
    Map<String, String> region = Map.of("name", "REGION", "value", "north");
    for (List<Map<String, String>> variables :
        List.of(List.of(token, region), List.of(region, token), List.of(region))) {
      Map<String, Object> preview =
          mutator.mutate(
              "pipeline-run-configuration",
              "r",
              Map.of("configurationVariables", variables),
              null,
              false);
      String shown = JsonUtil.toJson(preview);
      assertFalse(shown.contains(literal), shown);
      assertTrue(shown.contains(SensitiveData.REDACTED), shown);
      assertTrue(shown.contains("north") && shown.contains("south"), shown);
    }
  }

  @Test
  void putsBackWhatAServerHadWhenAWriteThereCannotBeChecked() throws Exception {
    try (MetadataApi server = new MetadataApi()) {
      metadata
          .getSerializer(HopServerMeta.class)
          .save(new HopServerMeta("mini", "127.0.0.1", "" + server.port(), "", ""));
      mutator.mutateOnServer(
          "mini", "execution-info-location", "audit", folder("/new"), null, true);
      String before = server.stored;
      server.alteredWrites = 1;
      McpException altered = failedOnServer("/audit", "HOP_SERVER_STORED_SOMETHING_ELSE");
      assertTrue(altered.getMessage().contains("had before"), altered.getMessage());
      assertEquals(before, server.stored);

      server.failedReadsAfterWrite = 1;
      failedOnServer("/audit", "HOP_SERVER_ERROR");
      assertEquals(before, server.stored);

      server.stored = null;
      server.alteredWrites = 1;
      failedOnServer("/audit", "HOP_SERVER_STORED_SOMETHING_ELSE");
      assertNull(server.stored);

      server.stored = before;
      server.failedReadsAfterWrite = Integer.MAX_VALUE;
      McpException unknown = failedOnServer("/audit", "HOP_SERVER_ERROR");
      server.failedReads = 0;
      assertTrue(server.stored.contains("/audit"), server.stored);
      Matcher id = Pattern.compile("[0-9a-f-]{36}").matcher(unknown.getMessage());
      assertTrue(id.find(), unknown.getMessage());
      String current =
          (String)
              mutator
                  .mutateOnServer("mini", "execution-info-location", "audit", Map.of(), null, false)
                  .get("old_sha256");
      mutator.rollback(id.group(), current);
      assertEquals(before, server.stored);
    }
  }

  private static Map<String, Object> folder(String path) {
    return Map.of("executionInfoLocation", Map.of("local-folder", Map.of("rootFolder", path)));
  }

  private McpException failedOnServer(String path, String code) throws Exception {
    Map<String, Object> changes = folder(path);
    Map<String, Object> preview =
        mutator.mutateOnServer("mini", "execution-info-location", "audit", changes, null, false);
    String sha256 =
        Boolean.TRUE.equals(preview.get("target_exists"))
            ? (String) preview.get("old_sha256")
            : null;
    McpException failure =
        assertThrows(
            McpException.class,
            () ->
                mutator.mutateOnServer(
                    "mini", "execution-info-location", "audit", changes, sha256, true));
    assertEquals(code, failure.code());
    return failure;
  }

  /** The metadata API of a Hop server that alters what it stores or fails to read it back. */
  private static final class MetadataApi implements AutoCloseable {
    private final HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    private volatile String stored;
    private volatile int alteredWrites;
    private volatile int failedReadsAfterWrite;
    private volatile int failedReads;

    private MetadataApi() throws IOException {
      http.createContext("/hop/api/v1/metadata", this::answer);
      http.start();
    }

    private int port() {
      return http.getAddress().getPort();
    }

    private void answer(HttpExchange exchange) throws IOException {
      int status = 200;
      String body = "";
      if ("POST".equals(exchange.getRequestMethod())) {
        String sent = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        stored = alteredWrites-- > 0 ? sent.replace("/audit", "/elsewhere") : sent;
        failedReads = failedReadsAfterWrite;
        failedReadsAfterWrite = 0;
      } else if ("DELETE".equals(exchange.getRequestMethod())) {
        stored = null;
      } else if (exchange.getRequestURI().getPath().endsWith("/types")) {
        body = "[]";
      } else if (failedReads > 0) {
        failedReads--;
        status = 500;
      } else if (exchange.getRequestURI().getPath().contains("/list/")) {
        body = stored == null ? "[]" : "[\"audit\"]";
      } else {
        body = stored == null ? "" : stored;
        status = stored == null ? 404 : 200;
      }
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
      if (bytes.length > 0) exchange.getResponseBody().write(bytes);
      exchange.close();
    }

    @Override
    public void close() {
      http.stop(0);
    }
  }

  @Test
  void doesNotSendAStoredPasswordToAnotherHost() throws Exception {
    metadata
        .getSerializer(HopServerMeta.class)
        .save(new HopServerMeta("s", "trusted.example", "8181", "cluster", "stored-password"));
    for (Map<String, Object> change :
        List.<Map<String, Object>>of(
            Map.of("hostname", "elsewhere.example"),
            Map.of("port", "9"),
            Map.of("proxyHostname", "elsewhere.example"),
            Map.of("sslMode", true))) {
      assertTrue(refused("server", "s", change).getMessage().contains("would go to the new place"));
    }
    mutator.mutate(
        "server", "s", Map.of("hostname", "new.example", "password", "${PW}"), null, false);
    mutator.mutate("server", "s", Map.of("hostname", "new.example", "password", ""), null, false);

    DatabaseMeta connection =
        new DatabaseMeta("c", "H2", "Native", "trusted.example", "db", "9092", "etl", "stored");
    metadata.getSerializer(DatabaseMeta.class).save(connection);
    for (Map<String, Object> change :
        List.<Map<String, Object>>of(
            Map.of("hostname", "elsewhere.example"),
            Map.of("databaseName", "other"),
            Map.of("sshTunnelEnabled", true, "sshTunnelHost", "elsewhere.example"),
            Map.of("attributes", Map.of("EXTRA_OPTION_H2.socketTimeout", "5")))) {
      assertTrue(
          refused("rdbms", "c", Map.of("rdbms", Map.of("H2", change)))
              .getMessage()
              .contains("would go to the new place"));
    }
    mutator.mutate(
        "rdbms", "c", Map.of("rdbms", Map.of("H2", Map.of("username", "other"))), null, false);
    Map<String, Object> flag = Map.of("attributes", Map.of("QUOTE_ALL_FIELDS", true));
    mutator.mutate("rdbms", "c", Map.of("rdbms", Map.of("H2", flag)), null, false);
  }

  @Test
  void keepsUrlOptionsAndCodeOutOfAConnection() throws Exception {
    String init = "x;INIT=RUNSCRIPT FROM 'http://elsewhere.example/a.sql'";
    for (Map<String, Object> change :
        List.<Map<String, Object>>of(
            Map.of("databaseName", init),
            Map.of("databaseName", "mem:x?autoDeserialize=true"),
            Map.of("databaseName", "tcp://elsewhere.example/x"),
            Map.of("databaseName", "$[78,3b]INIT"),
            Map.of("databaseName", "#{resolver:x}"),
            Map.of("hostname", "h/x;INIT=1"),
            Map.of("hostname", "user@elsewhere.example"),
            Map.of("port", "1/x"),
            Map.of("port", "70000"),
            Map.of("manualUrl", "jdbc:h2:mem:x"),
            Map.of("attributes", Map.of("SQL_CONNECT", "CREATE ALIAS X")),
            Map.of("attributes", Map.of("EXTRA_OPTION_H2.INIT", "CREATE ALIAS X")),
            Map.of("attributes", Map.of("EXTRA_OPTION_H2.sslmode", "a;INIT=1")),
            Map.of("attributes", Map.of("EXTRA_OPTION_H2.x;INIT=1.sslmode", "a")),
            Map.of("driverClass", "x.Y"))) {
      refused("rdbms", "c", Map.of("rdbms", Map.of("H2", change)));
    }
    assertTrue(
        refused("rdbms", "c", Map.of("rdbms", Map.of("GENERIC", Map.of())))
            .getMessage()
            .contains("is set in Hop"));
    assertFalse(Files.exists(project.resolve("metadata")));
  }

  @Test
  void warnsWhenAnOptionAcceptsAnyCertificate() throws Exception {
    for (Map<String, String> options :
        List.of(
            Map.of("EXTRA_OPTION_MSSQLNATIVE.trustServerCertificate", "true"),
            Map.of("EXTRA_OPTION_MYSQL.verifyServerCertificate", "false"))) {
      assertTrue(warnings(options).contains("accepts any certificate"));
    }
    assertEquals(
        "[]", warnings(Map.of("EXTRA_OPTION_MSSQLNATIVE.trustServerCertificate", "false")));
  }

  private static void assumeLink(Path link, Path target) {
    try {
      Files.createSymbolicLink(link, target);
    } catch (IOException | UnsupportedOperationException | SecurityException e) {
      Assumptions.assumeTrue(false, "Symbolic links are unavailable: " + e.getMessage());
    }
  }

  private String warnings(Map<String, String> options) throws Exception {
    Map<String, Object> connection =
        Map.of("rdbms", Map.of("H2", Map.of("databaseName", "mem:x", "attributes", options)));
    return mutator.mutate("rdbms", "c", connection, null, false).get("warnings").toString();
  }

  @Test
  void keepsADatabaseFileInsideTheProject() throws Exception {
    Files.createDirectory(project.resolve("data"));
    for (String inside : List.of("${PROJECT_HOME}/data/sales", "mem:sales", "${UNKNOWN}/x")) {
      mutator.mutate("rdbms", "c", h2(inside), null, false);
    }
    for (String outside :
        List.of(temp + "/outside", "${PROJECT_HOME}/../outside", "relative", "~/outside")) {
      refused("rdbms", "c", h2(outside));
    }
    assumeLink(project.resolve("link"), temp);
    refused("rdbms", "c", h2("${PROJECT_HOME}/link/outside"));
    refused("rdbms", "c", h2("${PROJECT_HOME}/missing/sales"));
  }

  @Test
  void writesOnlyTheTypesAndNamesItSupports() throws Exception {
    assertThrows(
        IllegalArgumentException.class,
        () -> mutator.mutate("variable-resolver", "x", Map.of(), null, true));
    for (String name :
        List.of("../x", "a/b", "a\\b", "", " x", "x.", ".x", "con", "nul.json", "${X}", "a\nb")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> mutator.mutate("server", name, Map.of("hostname", "h"), null, true),
          name);
    }
    // A Java without a Unicode locale cannot name such a file.
    String named =
        Charset.forName(System.getProperty("sun.jnu.encoding")).newEncoder().canEncode("á")
            ? "Portátil número 1"
            : "Portatil numero 1";
    apply("server", named, Map.of("hostname", "h"));
    assertNotNull(server(named));
    refused("server", "s", Map.of("hostname", "h", "enableAuth", false));
    refused("server", "s", Map.of("port", "8181"));
    McpException typo = refused("server", "s", Map.of("host", "h"));
    assertTrue(typo.getMessage().contains("host does not exist"));
    assertTrue(typo.getMessage().contains("hostname"));
  }

  @Test
  void reportsWhatARemoteRunStillNeeds() throws Exception {
    Map<String, Object> run = Map.of("hop_server", "missing", "run_config", "none");
    Map<String, Object> preview =
        mutator.mutate(
            "workflow-run-configuration",
            "remote",
            Map.of("engineRunConfiguration", Map.of("Remote", run)),
            null,
            false);
    assertEquals(2, ((List<?>) preview.get("warnings")).size());
    assertTrue(preview.get("warnings").toString().contains("there is no server named 'missing'"));
    refused(
        "pipeline-run-configuration",
        "remote",
        Map.of(
            "engineRunConfiguration",
            Map.of("Remote", Map.of("hop_server", "s", "run_config", "remote"))));
    refused(
        "pipeline-run-configuration",
        "remote",
        Map.of("engineRunConfiguration", Map.of("BeamDirectPipelineEngine", Map.of())));
    refused("pipeline-run-configuration", "remote", Map.of("description", "no engine"));
  }

  @Test
  void keepsWhatAnUpdateDoesNotMention() throws Exception {
    apply(
        "pipeline-run-configuration",
        "r",
        Map.of(
            "description",
            "first",
            "engineRunConfiguration",
            Map.of("Local", Map.of("rowset_size", 50, "safe_mode", true)),
            "configurationVariables",
            List.of(Map.of("name", "REGION", "value", "south"))));
    Map<String, Object> preview =
        mutator.mutate("pipeline-run-configuration", "r", Map.of(), null, false);
    Map<String, Object> changed =
        mutator.mutate(
            "pipeline-run-configuration",
            "r",
            Map.of("engineRunConfiguration", Map.of("Local", Map.of("rowset_size", "60"))),
            (String) preview.get("old_sha256"),
            true);
    assertEquals(
        List.of(
            Map.of(
                "property", "engineRunConfiguration.Local.rowset_size", "from", "50", "to", "60")),
        changed.get("changes"));
    PipelineRunConfiguration stored =
        metadata.getSerializer(PipelineRunConfiguration.class).load("r");
    assertEquals("first", stored.getDescription());
    assertEquals("REGION", stored.getConfigurationVariables().get(0).getName());
  }

  @Test
  void copiesAnInheritedObjectInsteadOfReplacingItWithDefaults() throws Exception {
    Path parent = Files.createDirectories(temp.resolve("parent/metadata"));
    IHopMetadataProvider inherited =
        new JsonMetadataProvider(Encr.getEncoder(), parent.toString(), variables);
    inherited
        .getSerializer(HopServerMeta.class)
        .save(new HopServerMeta("s", "parent.example", "8181", "cluster", "${PW}"));
    metadata =
        new MultiMetadataProvider(
            Encr.getEncoder(),
            new ArrayList<>(List.of(inherited, metadata.getProviders().get(0))),
            variables);
    Map<String, Object> copied =
        mutator(metadata).mutate("server", "s", Map.of("port", "8282"), null, true);
    assertTrue(copied.get("warnings").toString().contains("outside this project"));
    assertEquals(false, copied.get("target_exists"));
    assertEquals("parent.example", server("s").getHostname());
    assertEquals("8282", server("s").getPort());
    assertTrue(Files.exists(project.resolve("metadata/server/s.json")));
  }

  @Test
  void refusesToWriteWhenTheProjectKeepsItsMetadataElsewhere() throws Exception {
    Path elsewhere = Files.createDirectory(temp.resolve("elsewhere"));
    McpException refused =
        assertThrows(
            McpException.class,
            () ->
                mutator(provider(elsewhere))
                    .mutate("server", "s", Map.of("hostname", "h"), null, true));
    assertEquals("METADATA_FOLDER_UNAVAILABLE", refused.code());
    assumeLink(project.resolve("metadata"), elsewhere);
    assertThrows(Exception.class, () -> apply("server", "s", Map.of("hostname", "h")));
    try (var files = Files.list(elsewhere)) {
      assertEquals(0, files.count());
    }
  }

  @Test
  void describesWhatCanBeSetInEachType() throws Exception {
    HopMetadataAuthoring authoring =
        new HopMetadataAuthoring(new ProjectFiles(project), variables, metadata);
    for (String type : HopMetadataAuthoring.Type.keys()) {
      Map<String, Object> schema = authoring.schema(type, null);
      assertFalse(((List<?>) schema.get("properties")).isEmpty(), type);
      assertFalse(JsonUtil.toJson(schema).contains("i18n:"), type);
    }
    Map<String, Object> remote = authoring.schema("pipeline-run-configuration", "remote");
    assertEquals("Remote", remote.get("plugin_id"));
    assertEquals("engineRunConfiguration", remote.get("plugin_property"));
    Map<?, ?> server =
        ((List<?>) remote.get("plugin_properties"))
            .stream()
                .map(row -> (Map<?, ?>) row)
                .filter(row -> "hop_server".equals(row.get("key")))
                .findFirst()
                .orElseThrow();
    assertEquals("server", server.get("reference"));
    Map<String, Object> database = authoring.schema("rdbms", "H2");
    assertFalse(JsonUtil.toJson(database.get("plugin_properties")).contains("manualUrl"));
    assertFalse(database.get("plugins").toString().contains("GENERIC"));
    assertThrows(IllegalArgumentException.class, () -> authoring.schema("rdbms", "GENERIC"));
    assertThrows(IllegalArgumentException.class, () -> authoring.schema("server", "x"));
  }

  private static Map<String, Object> h2(String databaseName) {
    return Map.of("rdbms", Map.of("H2", Map.of("databaseName", databaseName, "port", "")));
  }

  private Map<String, Object> apply(String type, String name, Map<String, Object> changes)
      throws Exception {
    Map<String, Object> result = mutator.mutate(type, name, changes, null, true);
    assertEquals(true, result.get("applied"));
    return result;
  }

  private McpException refused(String type, String name, Map<String, Object> changes) {
    McpException refused =
        assertThrows(
            McpException.class,
            () -> mutator.mutate(type, name, changes, null, false),
            changes::toString);
    assertEquals("METADATA_INVALID", refused.code());
    return refused;
  }

  private HopServerMeta server(String name) throws Exception {
    return metadata.getSerializer(HopServerMeta.class).load(name);
  }

  private MultiMetadataProvider provider(Path folder) {
    return new MultiMetadataProvider(
        Encr.getEncoder(),
        new ArrayList<>(
            List.of(new JsonMetadataProvider(Encr.getEncoder(), folder.toString(), variables))),
        variables);
  }

  private HopMetadataMutator mutator(IHopMetadataProvider provider) throws IOException {
    ProjectFiles files = new ProjectFiles(project);
    return new HopMetadataMutator(
        files,
        variables,
        provider,
        new HopMetadataAuthoring(files, variables, provider),
        new HopFileTransactions(files));
  }
}
