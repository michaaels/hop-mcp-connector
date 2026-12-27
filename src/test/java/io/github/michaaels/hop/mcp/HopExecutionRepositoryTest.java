package io.github.michaaels.hop.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modelcontextprotocol.json.schema.jackson3.JacksonJsonSchemaValidatorSupplier;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hop.core.row.RowBuffer;
import org.apache.hop.core.row.RowMeta;
import org.apache.hop.core.row.value.ValueMetaBinary;
import org.apache.hop.core.row.value.ValueMetaDate;
import org.apache.hop.core.row.value.ValueMetaInteger;
import org.apache.hop.core.row.value.ValueMetaNumber;
import org.apache.hop.core.row.value.ValueMetaString;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.execution.Execution;
import org.apache.hop.execution.ExecutionData;
import org.apache.hop.execution.ExecutionDataSetMeta;
import org.apache.hop.execution.ExecutionState;
import org.apache.hop.execution.ExecutionStateComponentMetrics;
import org.apache.hop.execution.ExecutionType;
import org.apache.hop.execution.IExecutionInfoLocation;
import org.junit.jupiter.api.Test;

class HopExecutionRepositoryTest {
  @Test
  void readsBoundedNativeHistoryDetailChildrenAndMetrics() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-execution-repository").toRealPath();
    ProjectFiles files = new ProjectFiles(root);

    Execution execution =
        execution("root", root.resolve("pipelines/orders.hpl").toString(), null, 1000L);
    Execution child =
        execution("child", root.resolve("pipelines/orders.hpl").toString(), "root", 1100L);
    ExecutionState rootState = state("root", null, false, true, 1500L);
    rootState.setStatusDescription("Finished");
    rootState.setExecutionEndDate(new Date(1500L));
    rootState.setMetrics(
        List.of(
            new ExecutionStateComponentMetrics(
                "Table output", "0", Map.of("Rows read", 42L, "Errors", 0L))));
    ExecutionState childState = state("child", "root", true, false, 1200L);
    childState.setExecutionEndDate(new Date(1200L));

    Map<String, Execution> executions = Map.of("root", execution, "child", child);
    Map<String, ExecutionState> states = Map.of("root", rootState, "child", childState);
    IExecutionInfoLocation location = fakeLocation(executions, states);
    HopExecutionRepository repository =
        new HopExecutionRepository(files, null, null, (name, action) -> action.apply(location));

    Map<String, Object> history =
        repository.history("local", "orders", "finished", 900L, 1600L, 0, 10);
    assertEquals(1, history.get("count"));
    assertSchemaConforms("hop_execution_history", history);
    assertEquals(
        "pipelines/orders.hpl",
        ((Map<?, ?>) ((List<?>) history.get("executions")).get(0)).get("path"));

    Map<String, Object> detail = repository.detail("local", "root");
    assertSchemaConforms("hop_execution_detail", detail);
    assertEquals(true, detail.get("logging_available") == Boolean.FALSE);
    assertEquals(1, ((List<?>) detail.get("metrics")).size());
    assertEquals(
        42L,
        ((Map<?, ?>) ((Map<?, ?>) ((List<?>) detail.get("metrics")).get(0)).get("metrics"))
            .get("Rows read"));

    Map<String, Object> children = repository.children("local", "root", 2, 10);
    assertSchemaConforms("hop_execution_children", children);
    assertEquals(1, children.get("returned"));
    assertEquals(
        "child", ((Map<?, ?>) ((List<?>) children.get("children")).get(0)).get("execution_id"));

    Map<String, Object> metrics = repository.metrics("local", "root");
    assertEquals(true, metrics.get("available"));
    assertTrue(((List<?>) metrics.get("components")).size() == 1);

    RowMeta rowMeta = new RowMeta();
    rowMeta.addValueMeta(new ValueMetaInteger("CUSTOMER_ID"));
    rowMeta.addValueMeta(new ValueMetaNumber("TRAFFIC_MB"));
    ExecutionData data = new ExecutionData();
    data.setFinished(true);
    data.setDataSets(
        Map.of(
            "rows",
            new RowBuffer(rowMeta, List.of(new Object[] {1L, 10.0}, new Object[] {null, 20.0}))));
    data.setSetMetaData(
        Map.of("rows", new ExecutionDataSetMeta("rows", "root", "Table Input", "0", "Rows")));
    Map<String, Object> profile =
        new HopExecutionRepository(
                files,
                null,
                null,
                (name, action) ->
                    action.apply(fakeLocation(executions, states, Map.of("root", data))))
            .profile("local", "root", "Table Input", List.of("CUSTOMER_ID", "TRAFFIC_MB"));
    Map<?, ?> profileFields = (Map<?, ?>) profile.get("fields");
    assertEquals(2L, profile.get("rows_scanned"));
    assertEquals(true, ((Map<?, ?>) profileFields.get("CUSTOMER_ID")).get("available"));
    assertEquals(true, ((Map<?, ?>) profileFields.get("CUSTOMER_ID")).get("complete"));
    assertEquals(1L, ((Map<?, ?>) profileFields.get("CUSTOMER_ID")).get("nulls"));
    assertEquals(
        15.0,
        ((Number) ((Map<?, ?>) profileFields.get("TRAFFIC_MB")).get("average")).doubleValue());
  }

  @Test
  void profilesTheSampledRowsApartFromWhatHopMeasured() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-profile").toRealPath();
    RowMeta sampled = new RowMeta();
    sampled.addValueMeta(new ValueMetaDate("DAY"));
    sampled.addValueMeta(new ValueMetaString("NOTE"));
    sampled.addValueMeta(new ValueMetaBinary("FILE"));
    sampled.addValueMeta(new ValueMetaString("PASSWORD"));
    Date friday = Date.from(Instant.parse("2026-01-02T03:04:05Z"));
    Date monday = Date.from(Instant.parse("2026-01-05T03:04:05Z"));
    RowMeta nulls = new RowMeta();
    nulls.addValueMeta(new ValueMetaInteger("DAY"));
    RowMeta length = new RowMeta();
    length.addValueMeta(new ValueMetaInteger("PASSWORD"));
    ExecutionData data = new ExecutionData();
    data.setOwnerId("all-transforms");
    data.setDataSets(
        Map.of(
            "FirstOutput/End.0",
            new RowBuffer(
                sampled,
                List.of(
                    new Object[] {monday, "x".repeat(9_000), new byte[3], "hunter2"},
                    new Object[] {friday, null, null, "hunter3"})),
            "End.0: NrNulls-value-DAY",
            new RowBuffer(nulls, List.<Object[]>of(new Object[] {40L})),
            "End.0: NrNonNulls-samples-DAY",
            new RowBuffer(sampled, List.<Object[]>of(new Object[] {friday, null, null, null})),
            "End.0: MaxLength-value-PASSWORD",
            new RowBuffer(length, List.<Object[]>of(new Object[] {7L}))));
    data.setSetMetaData(
        Map.of(
            "FirstOutput/End.0",
            new ExecutionDataSetMeta("FirstOutput/End.0", "x", "End", "0", "First rows"),
            "End.0: NrNulls-value-DAY",
            measured("End.0: NrNulls-value-DAY", "DAY"),
            "End.0: NrNonNulls-samples-DAY",
            measured("End.0: NrNonNulls-samples-DAY", "DAY"),
            "End.0: MaxLength-value-PASSWORD",
            measured("End.0: MaxLength-value-PASSWORD", "PASSWORD")));
    IExecutionInfoLocation location =
        fakeLocation(
            Map.of("run", execution("run", root.resolve("a.hpl").toString(), null, 1L)),
            Map.of(),
            Map.of("run", data));
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root), null, null, (name, action) -> action.apply(location));

    Map<String, Object> profile =
        repository.profile("audit", "run", "end", List.of("day", "NOTE", "FILE", "PASSWORD"));
    assertSchemaConforms("hop_data_profile", profile);
    assertEquals(true, profile.get("available"));
    assertEquals(2L, profile.get("rows_scanned"));
    assertEquals(List.of("DAY", "NOTE", "FILE", "PASSWORD"), profile.get("stored_fields"));
    Map<?, ?> fields = (Map<?, ?>) profile.get("fields");
    Map<?, ?> day = (Map<?, ?>) fields.get("day");
    assertEquals(false, day.get("complete"));
    assertEquals(2L, day.get("observed_rows"));
    assertEquals("2026-01-02T03:04:05Z", day.get("min"));
    assertEquals("2026-01-05T03:04:05Z", day.get("max"));
    assertEquals(
        List.of(Map.of("measure", "nr_nulls", "copy", "0", "value", 40L)), day.get("measures"));
    assertEquals(
        512,
        ((String) ((List<?>) ((Map<?, ?>) fields.get("NOTE")).get("samples")).get(0)).length());
    assertEquals(List.of("<3 bytes>"), ((Map<?, ?>) fields.get("FILE")).get("samples"));
    Map<?, ?> secret = (Map<?, ?>) fields.get("PASSWORD");
    assertEquals(List.of(), secret.get("samples"));
    assertEquals(List.of(), secret.get("measures"));
    assertFalse(profile.toString().contains("hunter"));
  }

  private static ExecutionDataSetMeta measured(String setKey, String field) {
    return new ExecutionDataSetMeta(
        setKey, "x", "End", "0", field, "Measure", "Measure of a field");
  }

  @Test
  void readsTheStoredLogFromItsEndInRedactedChunks() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-execution-log").toRealPath();
    StringBuilder text = new StringBuilder("connecting with password=hunter2-in-the-log\n");
    for (int line = 0; line < 500; line++) text.append("line ").append(line).append(" ñ\n");
    text.append("Read.0 - ERROR: Unknown column\n");
    ExecutionState state = state("root", null, true, false, 1500L);
    state.setLoggingText(text.toString());
    Map<String, ExecutionState> states =
        Map.of("root", state, "quiet", state("quiet", null, false, false, 1L));
    IExecutionInfoLocation location =
        fakeLocation(
            Map.of(
                "root", execution("root", root.resolve("a.hpl").toString(), null, 1L),
                "quiet", execution("quiet", root.resolve("a.hpl").toString(), null, 1L)),
            states);
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root), null, null, (name, action) -> action.apply(location));

    Map<String, Object> end = repository.log("audit", "root", null, 256);
    assertSchemaConforms("hop_execution_log", end);
    assertEquals(true, end.get("eof"));
    assertTrue(((String) end.get("text")).startsWith("line "), end::toString);
    assertTrue(((String) end.get("text")).endsWith("ERROR: Unknown column\n"));

    StringBuilder read = new StringBuilder();
    Map<String, Object> chunk = Map.of("next_offset", 0L);
    do {
      chunk =
          repository.log("audit", "root", ((Number) chunk.get("next_offset")).longValue(), 1_000);
      assertSchemaConforms("hop_execution_log", chunk);
      read.append(chunk.get("text"));
    } while (!Boolean.TRUE.equals(chunk.get("eof")));
    assertFalse(read.toString().contains("hunter2"));
    assertEquals(text.toString().lines().count(), read.toString().lines().count());
    assertTrue(read.toString().contains("line 499 ñ"));

    assertEquals(
        1,
        ((List<?>) repository.diagnosticSnapshot("audit", "root", 1, 10).get("log_errors")).size());
    assertNull(repository.diagnosticSnapshot("audit", "root", 1, 0).get("log_errors"));
    assertEquals(true, repository.detail("audit", "root").get("logging_available"));
    Map<String, Object> quiet = repository.log("audit", "quiet", null, 256);
    assertEquals(false, quiet.get("available"));
    assertEquals("", quiet.get("text"));
    McpException missing =
        assertThrows(McpException.class, () -> repository.log("audit", "none", null, 256));
    assertEquals("EXECUTION_NOT_FOUND", missing.code());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            repository.log("audit", "root", null, HopExecutionRepository.MAX_LOG_CHUNK_BYTES + 1));
  }

  @Test
  void findsTheRunOfAServerAndNotWhatItStarted() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-server-run").toRealPath();
    Execution workflow = execution("workflow", root.resolve("a.hwf").toString(), "client", 1L);
    workflow.setExecutionType(ExecutionType.Workflow);
    workflow.setEnvironmentDetails(Map.of("ContainerId", "run-1"));
    Execution action = execution("action", null, "workflow", 2L);
    action.setExecutionType(ExecutionType.Action);
    Execution child = execution("child", root.resolve("a.hpl").toString(), "workflow", 3L);
    child.setEnvironmentDetails(Map.of("ContainerId", "run-1"));
    Execution transform = execution("transform", null, "child", 4L);
    transform.setExecutionType(ExecutionType.Transform);
    Execution other = execution("other", root.resolve("a.hpl").toString(), null, 5L);
    other.setEnvironmentDetails(Map.of("ContainerId", "run-2"));
    Map<String, Execution> newestFirst = new LinkedHashMap<>();
    for (Execution execution : List.of(other, transform, child, action, workflow)) {
      newestFirst.put(execution.getId(), execution);
    }
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root),
            null,
            null,
            (name, action1) -> action1.apply(fakeLocation(newestFirst, Map.of())));

    assertEquals("workflow", repository.findByServerObjectId("audit", "run-1", Duration.ZERO));
    assertEquals("other", repository.findByServerObjectId("audit", "run-2", Duration.ZERO));
    assertEquals("", repository.findByServerObjectId("audit", "run-3", Duration.ZERO));
  }

  @Test
  void waitsUntilTheServerClosesTheAuditOfARun() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-server-close").toRealPath();
    Execution run = execution("run", root.resolve("a.hpl").toString(), null, 1L);
    run.setEnvironmentDetails(Map.of("ContainerId", "run-1"));
    AtomicInteger reads = new AtomicInteger();
    Map<String, ExecutionState> closing =
        new HashMap<>() {
          @Override
          public ExecutionState get(Object id) {
            ExecutionState state = state("run", null, false, false, 1L);
            if (reads.incrementAndGet() >= 3) state.setExecutionEndDate(new Date(2L));
            return state;
          }
        };
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root),
            null,
            null,
            (name, action) -> action.apply(fakeLocation(Map.of("run", run), closing)));

    assertEquals("run", repository.findByServerObjectId("audit", "run-1", Duration.ZERO));
    assertEquals(1, reads.get());
    assertEquals("run", repository.findByServerObjectId("audit", "run-1", Duration.ofSeconds(20)));
    assertEquals(3, reads.get());
  }

  @Test
  void tellsAStoppedRunFromAFinishedOne() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-stopped").toRealPath();
    ExecutionState stopped = state("root", null, false, false, 1500L);
    stopped.setStatusDescription("Stopped");
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root),
            null,
            null,
            (name, action) ->
                action.apply(
                    fakeLocation(
                        Map.of(
                            "root", execution("root", root.resolve("a.hpl").toString(), null, 1L)),
                        Map.of("root", stopped))));
    assertEquals(
        1, repository.history("audit", null, "stopped", null, null, 0, 10).get("returned"));
    assertEquals(
        0, repository.history("audit", null, "finished", null, null, 0, 10).get("returned"));
  }

  @Test
  void stopsHistoryScanAfterTheRequestedPageAndDefersStateReads() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-execution-page").toRealPath();
    Map<String, Execution> executions = new LinkedHashMap<>();
    Map<String, ExecutionState> states = new LinkedHashMap<>();
    for (int i = 0; i < 100; i++) {
      String id = "e" + i;
      String file =
          i < 2
              ? root.resolve("pipelines/target.hpl").toString()
              : root.resolve("pipelines/other.hpl").toString();
      executions.put(id, execution(id, file, null, 10_000L - i));
      states.put(id, state(id, null, false, false, 11_000L - i));
    }

    AtomicInteger executionReads = new AtomicInteger();
    AtomicInteger stateReads = new AtomicInteger();
    IExecutionInfoLocation location =
        (IExecutionInfoLocation)
            Proxy.newProxyInstance(
                IExecutionInfoLocation.class.getClassLoader(),
                new Class<?>[] {IExecutionInfoLocation.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("getExecutionIds")) {
                    return List.copyOf(executions.keySet());
                  }
                  if (method.getName().equals("getExecution")) {
                    executionReads.incrementAndGet();
                    return executions.get(String.valueOf(args[0]));
                  }
                  if (method.getName().equals("getExecutionState")) {
                    stateReads.incrementAndGet();
                    return states.get(String.valueOf(args[0]));
                  }
                  if (method.getReturnType() == boolean.class) return false;
                  if (method.getReturnType() == int.class) return 0;
                  if (method.getReturnType() == long.class) return 0L;
                  return null;
                });

    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root), null, null, (name, action) -> action.apply(location));

    Map<String, Object> result = repository.history("local", "target.hpl", null, null, null, 0, 1);

    assertEquals(1, result.get("returned"));
    assertEquals(true, result.get("has_more"));
    assertEquals(2, executionReads.get());
    assertEquals(2, stateReads.get());
  }

  @Test
  void listsRunsLaunchedFromAnotherHopWhoseLauncherIsNotRecordedHere() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-remote-run").toRealPath();
    // Newest first, as Hop lists them: a remote run, then a local workflow with a nested pipeline.
    Map<String, Execution> executions = new LinkedHashMap<>();
    Execution remote =
        execution(
            "remote",
            "zip:file:///tmp/export_3f2a.zip!flows/orders.hpl",
            "launcher-on-the-client",
            3000L);
    Execution remoteTransform = execution("remote-t", null, "remote", 3001L);
    remoteTransform.setExecutionType(ExecutionType.Transform);
    Execution nested =
        execution("nested", root.resolve("flows/orders.hpl").toString(), "local", 2001L);
    Execution local = execution("local", root.resolve("flows/main.hwf").toString(), null, 2000L);
    local.setExecutionType(ExecutionType.Workflow);
    Execution lostTransform = execution("lost-t", null, "deleted-pipeline", 1000L);
    lostTransform.setExecutionType(ExecutionType.Transform);
    for (Execution item : List.of(remote, remoteTransform, nested, local, lostTransform))
      executions.put(item.getId(), item);
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root),
            null,
            null,
            (name, action) -> action.apply(fakeLocation(executions, Map.of())));

    Map<String, Object> history = repository.history("server", null, null, null, null, 0, 10);
    assertSchemaConforms("hop_execution_history", history);
    assertEquals(List.of("remote", "local"), executionIds(history));
    assertEquals(2, history.get("count"));
    assertEquals(true, history.get("count_complete"));
    Map<?, ?> row = (Map<?, ?>) ((List<?>) history.get("executions")).getFirst();
    assertEquals("launcher-on-the-client", row.get("parent_id"));
    assertEquals("unresolved", row.get("parent_relationship"));
    assertEquals("<exported-package>!flows/orders.hpl", row.get("path"));

    assertEquals(
        List.of("remote"),
        executionIds(repository.history("server", "flows/orders.hpl", null, null, null, 0, 10)));
  }

  @Test
  void findsTheDefinitionThatAServerRanUnderAnotherName() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-exported").toRealPath();
    for (String file : List.of("sales/daily-load v2.hpl", "a/same.hpl", "b/same.hpl", "main.hwf")) {
      Files.createDirectories(root.resolve(file).getParent());
      Files.writeString(root.resolve(file), "<x/>");
    }
    Map<String, Execution> executions = new LinkedHashMap<>();
    for (String name : List.of("daily_load v2.hpl", "same.hpl", "deleted.hpl", "main.hwf")) {
      Execution run = execution(name, "zip:file:///tmp/export_1.zip!" + name, "client", 1L);
      run.setProjectId("sales");
      run.setName("a name");
      executions.put(name, run);
    }
    Execution another = execution("another", "zip:file:///tmp/export_2.zip!main.hwf", "client", 1L);
    another.setProjectId("another project");
    executions.put("another", another);
    Variables variables = new Variables();
    variables.setVariable("HOP_PROJECT_ID", "sales");
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root),
            variables,
            null,
            (name, action) -> action.apply(fakeLocation(executions, Map.of())));

    Map<String, Object> history = repository.history("server", null, null, null, null, 0, 10);
    assertEquals(
        List.of(
            "sales/daily-load v2.hpl",
            "<exported-package>!same.hpl",
            "<exported-package>!deleted.hpl",
            "main.hwf",
            "<exported-package>!main.hwf"),
        ((List<?>) history.get("executions"))
            .stream().map(row -> ((Map<?, ?>) row).get("path")).toList());
    for (String filter : List.of("sales/daily-load", "daily_load", "<exported-package>!daily")) {
      assertEquals(
          List.of("daily_load v2.hpl"),
          executionIds(repository.history("server", filter, null, null, null, 0, 10)),
          filter);
    }
  }

  @Test
  void tellsWhatAnActionReturnedAndWhyThereIsNoState() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-actions").toRealPath();
    Map<String, Execution> executions = new LinkedHashMap<>();
    executions.put("flow", execution("flow", root.resolve("a.hwf").toString(), null, 1_000L));
    Map<String, ExecutionData> data = new HashMap<>();
    for (String action : List.of("failed", "false", "stopped", "running", "unknown")) {
      Execution item = execution(action, null, "flow", 2_000L);
      item.setExecutionType(ExecutionType.Action);
      executions.put(action, item);
      if (!action.equals("unknown")) data.put(action, actionData(action));
    }
    IExecutionInfoLocation location =
        fakeLocation(executions, Map.of("flow", state("flow", null, false, true, 3_000L)), data);
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root), null, null, (name, action) -> action.apply(location));

    Map<String, Object> tree = repository.children("audit", "flow", 1, 10);
    assertSchemaConforms("hop_execution_children", tree);
    Map<Object, Map<?, ?>> rows = new HashMap<>();
    ((List<?>) tree.get("children"))
        .forEach(row -> rows.put(((Map<?, ?>) row).get("execution_id"), (Map<?, ?>) row));
    assertEquals("failed", rows.get("failed").get("status"));
    assertEquals(true, rows.get("failed").get("failed"));
    assertEquals(500L, rows.get("failed").get("duration_ms"));
    assertEquals("finished", rows.get("false").get("status"));
    assertEquals(false, rows.get("false").get("action_result"));
    assertEquals("stopped", rows.get("stopped").get("status"));
    assertEquals("running", rows.get("running").get("status"));
    assertEquals(true, rows.get("running").get("active"));
    assertEquals("unavailable", rows.get("unknown").get("status"));
    assertFalse(rows.get("unknown").containsKey("action_result"));

    executions.put("lost", execution("lost", root.resolve("a.hpl").toString(), null, 1L));
    Map<String, Object> lost = repository.detail("audit", "lost");
    assertSchemaConforms("hop_execution_detail", lost);
    assertEquals("unavailable", ((Map<?, ?>) lost.get("execution")).get("status"));
    String why = (String) ((Map<?, ?>) lost.get("state")).get("status_description");
    assertTrue(why.contains("stopped before it started"), why);
  }

  private static ExecutionData actionData(String action) {
    ExecutionData data = new ExecutionData();
    data.setOwnerId(action);
    data.setFinished(!action.equals("running"));
    data.setCollectionDate(new Date(2_500L));
    RowMeta meta = new RowMeta();
    meta.addValueMeta(new ValueMetaString("key"));
    meta.addValueMeta(new ValueMetaString("value"));
    data.setDataSets(
        Map.of(
            "result",
            new RowBuffer(
                meta,
                List.of(
                    new Object[] {"result?", "false"},
                    new Object[] {"errors", action.equals("failed") ? "1" : "0"},
                    new Object[] {"stopped?", String.valueOf(action.equals("stopped"))}))));
    return data;
  }

  @Test
  void endsTheSearchForChildrenAtTheRecordsThatAreOlder() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-older").toRealPath();
    long now = Duration.ofDays(2).toMillis();
    long before = now - Duration.ofHours(1).toMillis();
    Map<String, Execution> executions = new LinkedHashMap<>();
    Map<String, ExecutionState> states = new HashMap<>();
    executions.put("later", execution("later", null, null, now + 60_000));
    for (int i = 0; i < 5; i++) executions.put("t" + i, execution("t" + i, null, "run", now));
    // It started long ago and goes on, so Hop lists it here with what it runs.
    executions.put("long", execution("long", null, null, before));
    states.put("long", state("long", null, false, true, now));
    executions.put("run", execution("run", root.resolve("a.hpl").toString(), null, now));
    for (int i = 0; i < 500; i++) {
      executions.put("old" + i, execution("old" + i, null, null, before - i));
      states.put("old" + i, state("old" + i, null, false, false, before - i));
    }
    AtomicInteger reads = new AtomicInteger();
    IExecutionInfoLocation location = countingReads(fakeLocation(executions, states), reads);
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root), null, null, (name, action) -> action.apply(location));

    Map<String, Object> tree = repository.children("audit", "run", 5, 50);
    assertEquals(5, tree.get("returned"));
    assertEquals(false, tree.get("scan_truncated"));
    assertEquals(false, tree.get("truncated"));
    assertTrue(reads.get() < 40, "reads: " + reads.get() + " of " + executions.size());
  }

  @Test
  @SuppressWarnings("unchecked")
  void aDiagnosisLooksAtEarlierRunsOfTheSameDefinition() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-earlier").toRealPath();
    Map<String, Execution> executions = new LinkedHashMap<>();
    executions.put("later", execution("later", root.resolve("load.hpl").toString(), null, 40L));
    executions.put("run", execution("run", root.resolve("load.hpl").toString(), null, 30L));
    executions.put("other", execution("other", root.resolve("unload.hpl").toString(), null, 20L));
    executions.put("first", execution("first", root.resolve("load.hpl").toString(), null, 10L));
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root),
            null,
            null,
            (name, action) -> action.apply(fakeLocation(executions, Map.of())));
    Map<String, Object> read = repository.diagnosticSnapshot("audit", "run", 5, 5);
    assertEquals(List.of("first"), executionIds((Map<String, Object>) read.get("history")));
    assertEquals(List.of(), read.get("log_errors"));
  }

  @Test
  void skipsRecordedChildrenWithoutReadingEachOne() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-history-children").toRealPath();
    int runs = 30;
    int transforms = 20;
    Map<String, Execution> executions = new LinkedHashMap<>();
    Map<String, ExecutionState> states = new LinkedHashMap<>();
    for (int run = 0; run < runs; run++) {
      String id = "run-" + run;
      List<String> children = new java.util.ArrayList<>();
      for (int transform = 0; transform < transforms; transform++) {
        String child = id + "-t" + transform;
        children.add(child);
        Execution item = execution(child, null, id, 10_000L - run);
        item.setExecutionType(ExecutionType.Transform);
        executions.put(child, item);
      }
      executions.put(id, execution(id, root.resolve("orders.hpl").toString(), null, 10_000L - run));
      ExecutionState state = state(id, null, false, false, 10_000L - run);
      state.setChildIds(children);
      states.put(id, state);
    }
    AtomicInteger reads = new AtomicInteger();
    IExecutionInfoLocation location = countingReads(fakeLocation(executions, states), reads);
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root), null, null, (name, action) -> action.apply(location));

    Map<String, Object> history =
        repository.history("local", "no-such-definition", null, null, null, 0, 10);
    assertEquals(0, history.get("count"));
    assertEquals(true, history.get("count_complete"));
    assertTrue(reads.get() <= runs * 3, "reads: " + reads.get() + " of " + executions.size());
  }

  @Test
  void aCutListingNeverReportsAnOlderParentAsMissingAndKeepsOlderRuns() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-history-window").toRealPath();
    Map<String, Execution> executions = new LinkedHashMap<>();
    // The newest records fill the listing. Their pipeline and its workflow started before them, so
    // neither is in the listing.
    for (int i = 0; i <= HopExecutionRepository.MAX_HISTORY_IDS; i++) {
      Execution child = execution("child-" + i, null, "old-nested", 5000L);
      executions.put(child.getId(), child);
    }
    ExecutionState nestedState = state("old-nested", "old-run", false, false, 1100L);
    nestedState.setChildIds(List.copyOf(executions.keySet()));
    executions.put("old-nested", execution("old-nested", null, "old-run", 1100L));
    executions.put(
        "old-run", execution("old-run", root.resolve("orders.hpl").toString(), null, 1000L));
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root),
            null,
            null,
            (name, action) ->
                action.apply(fakeLocation(executions, Map.of("old-nested", nestedState))));

    Map<String, Object> history = repository.history("local", null, null, null, null, 0, 10);
    assertEquals(List.of("old-run"), executionIds(history));
    assertEquals(true, history.get("scan_truncated"));
    assertEquals(false, history.get("count_complete"));
    assertEquals(false, history.get("has_more"), "There is no further page to ask for");
  }

  @Test
  void boundsTheSearchForRunsWithAMissingLauncher() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-history-bound").toRealPath();
    Map<String, Execution> executions = new LinkedHashMap<>();
    // Without child ids in the parent's state every transform has to be read on its own.
    executions.put("run", execution("run", root.resolve("orders.hpl").toString(), null, 9000L));
    for (int i = 0; i < HopExecutionRepository.MAX_HISTORY_SCAN + 50; i++) {
      Execution child = execution("child-" + i, null, "run", 8000L);
      child.setExecutionType(ExecutionType.Transform);
      executions.put(child.getId(), child);
    }
    AtomicInteger reads = new AtomicInteger();
    IExecutionInfoLocation location = countingReads(fakeLocation(executions, Map.of()), reads);
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root), null, null, (name, action) -> action.apply(location));

    Map<String, Object> history = repository.history("local", null, null, null, null, 0, 10);
    assertEquals(List.of("run"), executionIds(history));
    assertEquals(true, history.get("scan_truncated"));
    assertEquals(false, history.get("count_complete"));
    assertTrue(reads.get() <= HopExecutionRepository.MAX_HISTORY_SCAN + 5, "reads: " + reads.get());
  }

  @Test
  void enforcesNativeExecutionBounds() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-execution-bounds").toRealPath();
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root),
            null,
            null,
            (name, action) -> action.apply(fakeLocation(Map.of(), Map.of())));

    assertThrows(
        IllegalArgumentException.class,
        () -> repository.history("local", null, null, 2L, 1L, 0, 10));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            repository.children("local", "id", HopExecutionRepository.MAX_CHILDREN_DEPTH + 1, 10));
    assertThrows(
        IllegalArgumentException.class,
        () -> repository.history("", null, null, null, null, 0, 10));
  }

  @Test
  void preservesAmbiguousLegacyParentsEvenOnANewRuntime() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-legacy-parent").toRealPath();
    Execution legacy = execution("run", root.resolve("run.hpl").toString(), "old-launcher", 1000);
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root),
            null,
            null,
            (name, action) -> action.apply(fakeLocation(Map.of("run", legacy), Map.of())));
    Map<?, ?> row = (Map<?, ?>) repository.detail("local", "run").get("execution");
    assertEquals("old-launcher", row.get("parent_id"));
    assertEquals("", row.get("owner_execution_id"));
    assertEquals("", row.get("launched_by_id"));
    assertEquals("unresolved", row.get("parent_relationship"));
  }

  @Test
  void distinguishesOwnerAndLauncherAndTraversesCyclesOnce() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-owner-launcher").toRealPath();
    Execution owner = execution("owner", root.resolve("run.hwf").toString(), "grandchild", 1000);
    Execution launcher = execution("launcher", root.resolve("run.hwf").toString(), "owner", 1100);
    launcher.setExecutionType(ExecutionType.Action);
    Execution child = modernExecution("child", "owner", "launcher");
    Execution grandchild = modernExecution("grandchild", "child", "missing-launcher");
    Map<String, Execution> executions = new LinkedHashMap<>();
    for (Execution item : List.of(owner, launcher, child, grandchild))
      executions.put(item.getId(), item);
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root),
            null,
            null,
            (name, action) -> action.apply(fakeLocation(executions, Map.of())));

    Map<?, ?> detail = (Map<?, ?>) repository.detail("local", "child").get("execution");
    assertEquals("owner", detail.get("parent_id"));
    assertEquals("owner", detail.get("owner_execution_id"));
    assertEquals("launcher", detail.get("launched_by_id"));
    assertEquals("owner_and_launcher", detail.get("parent_relationship"));

    Map<String, Object> tree = repository.children("local", "owner", 2, 10);
    assertSchemaConforms("hop_execution_children", tree);
    assertEquals(3, tree.get("returned"));
    assertEquals(false, tree.get("truncated"));
    List<?> rows = (List<?>) tree.get("children");
    Map<?, ?> childRow =
        rows.stream()
            .map(Map.class::cast)
            .filter(row -> "child".equals(row.get("execution_id")))
            .findFirst()
            .orElseThrow();
    assertEquals(1, childRow.get("depth"));
    assertEquals("owner", childRow.get("via_execution_id"));
    assertEquals("parent", childRow.get("relationship"));

    Map<String, Object> launched = repository.children("local", "launcher", 1, 10);
    Map<?, ?> launchedRow = (Map<?, ?>) ((List<?>) launched.get("children")).getFirst();
    assertEquals("child", launchedRow.get("execution_id"));
    assertEquals("launcher", launchedRow.get("via_execution_id"));
    assertEquals("launcher", launchedRow.get("relationship"));
    assertEquals(true, launched.get("truncated"));
    assertEquals(true, repository.children("local", "owner", 1, 10).get("truncated"));
    assertEquals(true, repository.children("local", "owner", 5, 1).get("truncated"));
  }

  @Test
  void boundsChildDiscoveryAndReadsStateOnlyForReturnedRows() throws Exception {
    Path root = Files.createTempDirectory("hop-mcp-child-scan").toRealPath();
    AtomicInteger reads = new AtomicInteger();
    AtomicInteger stateReads = new AtomicInteger();
    List<String> ids =
        java.util.stream.IntStream.rangeClosed(0, HopExecutionRepository.MAX_HISTORY_SCAN)
            .mapToObj(i -> "child-" + i)
            .toList();
    IExecutionInfoLocation location =
        (IExecutionInfoLocation)
            Proxy.newProxyInstance(
                IExecutionInfoLocation.class.getClassLoader(),
                new Class<?>[] {IExecutionInfoLocation.class},
                (proxy, method, args) -> {
                  switch (method.getName()) {
                    case "getExecutionIds":
                      assertEquals(true, args[0]);
                      assertEquals(HopExecutionRepository.MAX_HISTORY_SCAN + 1, args[1]);
                      return ids;
                    case "getExecution":
                      reads.incrementAndGet();
                      String id = (String) args[0];
                      return execution(
                          id,
                          root.resolve("run.hpl").toString(),
                          id.equals("root") ? null : "root",
                          1000);
                    case "getExecutionState":
                      stateReads.incrementAndGet();
                      return null;
                    default:
                      throw new AssertionError(
                          "Unbounded or unexpected location call: " + method.getName());
                  }
                });
    HopExecutionRepository repository =
        new HopExecutionRepository(
            new ProjectFiles(root), null, null, (name, action) -> action.apply(location));
    Map<String, Object> result = repository.children("local", "root", 3, 1);
    assertEquals(1, result.get("returned"));
    assertEquals(true, result.get("truncated"));
    assertEquals(true, result.get("scan_truncated"));
    assertEquals(HopExecutionRepository.MAX_HISTORY_SCAN + 1, reads.get());
    assertEquals(1, stateReads.get());
  }

  @Test
  void aFailingLauncherApiDoesNotReturnAFalseLegacyRelationship() throws Exception {
    Execution broken = new BrokenLauncherExecution();
    broken.setId("broken");
    broken.setParentId("parent");
    McpException failure =
        assertThrows(McpException.class, () -> HopExecutionRelationships.read(broken));
    assertEquals("EXECUTION_RELATIONSHIP_UNAVAILABLE", failure.code());
    assertFalse(failure.getMessage().contains("native-secret"));
  }

  private static Execution modernExecution(String id, String owner, String launcher) {
    Execution execution = new Execution();
    execution.setLaunchedById(launcher);
    execution.setId(id);
    execution.setParentId(owner);
    execution.setExecutionType(ExecutionType.Pipeline);
    return execution;
  }

  public static class BrokenLauncherExecution extends Execution {
    @Override
    public String getLaunchedById() {
      throw new IllegalStateException("native-secret");
    }
  }

  private static void assertSchemaConforms(String tool, Map<String, Object> result) {
    var validation =
        new JacksonJsonSchemaValidatorSupplier()
            .get()
            .validate(HopMcpServer.outputSchemaFor(tool), result);
    assertTrue(validation.valid(), tool + ": " + validation.errorMessage());
  }

  private static List<Object> executionIds(Map<String, Object> history) {
    return ((List<?>) history.get("executions"))
        .stream().<Object>map(row -> ((Map<?, ?>) row).get("execution_id")).toList();
  }

  private static IExecutionInfoLocation countingReads(
      IExecutionInfoLocation location, AtomicInteger reads) {
    return (IExecutionInfoLocation)
        Proxy.newProxyInstance(
            IExecutionInfoLocation.class.getClassLoader(),
            new Class<?>[] {IExecutionInfoLocation.class},
            (proxy, method, args) -> {
              if (method.getName().equals("getExecution")
                  || method.getName().equals("getExecutionState")) reads.incrementAndGet();
              return method.invoke(location, args);
            });
  }

  private static Execution execution(String id, String filename, String parentId, long start) {
    Execution execution = new Execution();
    execution.setId(id);
    execution.setFilename(filename);
    execution.setName("orders");
    execution.setParentId(parentId);
    execution.setExecutionType(ExecutionType.Pipeline);
    execution.setRunConfigurationName("local");
    execution.setRegistrationDate(new Date(start - 10L));
    execution.setExecutionStartDate(new Date(start));
    return execution;
  }

  private static ExecutionState state(
      String id, String parentId, boolean failed, boolean running, long updateTime) {
    ExecutionState state = new ExecutionState();
    state.setId(id);
    state.setParentId(parentId);
    state.setName("orders");
    state.setExecutionType(ExecutionType.Pipeline);
    state.setFailed(failed);
    state.setStatusDescription(running ? "Running" : "Finished");
    state.setUpdateTime(new Date(updateTime));
    return state;
  }

  private static IExecutionInfoLocation fakeLocation(
      Map<String, Execution> executions, Map<String, ExecutionState> states) {
    return fakeLocation(executions, states, Map.of());
  }

  private static IExecutionInfoLocation fakeLocation(
      Map<String, Execution> executions,
      Map<String, ExecutionState> states,
      Map<String, ExecutionData> data) {
    return (IExecutionInfoLocation)
        Proxy.newProxyInstance(
            IExecutionInfoLocation.class.getClassLoader(),
            new Class<?>[] {IExecutionInfoLocation.class},
            (proxy, method, args) -> {
              String name = method.getName();
              if (name.equals("getExecutionIds")) {
                boolean includeChildren = (boolean) args[0];
                return executions.values().stream()
                    .filter(execution -> includeChildren || execution.getParentId() == null)
                    .map(Execution::getId)
                    .limit((int) args[1])
                    .toList();
              }
              if (name.equals("getExecution")) return executions.get(String.valueOf(args[0]));
              if (name.equals("getExecutionState")) return states.get(String.valueOf(args[0]));
              if (name.equals("getExecutionData")) {
                ExecutionData action = data.get(String.valueOf(args[1]));
                if (action != null) return action;
                ExecutionData stored = data.get(String.valueOf(args[0]));
                return stored != null && Objects.equals(stored.getOwnerId(), args[1])
                    ? stored
                    : null;
              }
              if (name.equals("getExecutionStateLoggingText")) {
                ExecutionState state = states.get(String.valueOf(args[0]));
                String log = state == null ? null : state.getLoggingText();
                return log == null ? null : log.substring(0, Math.min(log.length(), (int) args[1]));
              }
              if (name.equals("findExecutions")) {
                String parent = String.valueOf(args[0]);
                return executions.values().stream()
                    .filter(execution -> parent.equals(execution.getParentId()))
                    .toList();
              }
              if (name.equals("getPluginId")) return "fake";
              if (name.equals("getPluginName")) return "fake";
              if (name.equals("clone")) return proxy;
              if (method.getReturnType() == boolean.class) return false;
              if (method.getReturnType() == int.class) return 0;
              if (method.getReturnType() == long.class) return 0L;
              return null;
            });
  }
}
