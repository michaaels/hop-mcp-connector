package io.github.michaaels.hop.mcp;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.row.IRowMeta;
import org.apache.hop.core.row.RowBuffer;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.execution.Execution;
import org.apache.hop.execution.ExecutionData;
import org.apache.hop.execution.ExecutionDataBuilder;
import org.apache.hop.execution.ExecutionDataSetMeta;
import org.apache.hop.execution.ExecutionInfoLocation;
import org.apache.hop.execution.ExecutionState;
import org.apache.hop.execution.ExecutionStateComponentMetrics;
import org.apache.hop.execution.ExecutionType;
import org.apache.hop.execution.IExecutionInfoLocation;
import org.apache.hop.execution.remote.RemoteExecutionInfoLocation;
import org.apache.hop.execution.sampler.plugins.dataprof.BasicDataProfilingDataSampler.ProfilingType;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.metadata.api.IHopMetadataSerializer;
import org.apache.hop.pipeline.Pipeline;
import org.apache.hop.server.HopServerMeta;

/** Reads execution history and metrics from Hop's configured native execution information store. */
@SuppressWarnings("unchecked")
final class HopExecutionRepository {
  static final int MAX_HISTORY_SCAN = 1_000;

  // Hop records every transform and action as an execution of its own, so a list of 1,000 ids can
  // cover only a few dozen runs. Ids are cheap to list; the executions read stay bounded above.
  static final int MAX_HISTORY_IDS = 10_000;
  static final int MAX_HISTORY_RESULTS = 100;
  static final int MAX_CHILDREN_DEPTH = 32;
  static final int MAX_CHILDREN_NODES = 200;
  static final int MAX_COMPONENT_METRICS = 200;
  static final int MAX_METRIC_VALUES = 128;
  static final int MAX_CHILD_IDS = 200;
  static final int MAX_DETAILS = 128;
  static final int MAX_ERRORS = 50;
  static final int MAX_TEXT_LENGTH = 64 * 1024;
  static final int MAX_PROFILE_FIELDS = 128;
  static final int MAX_PROFILE_ROWS = 10_000;
  static final int MAX_PROFILE_SAMPLES = 20;
  static final int MAX_PROFILE_DISTINCT = 5_000;
  static final int MAX_PROFILE_TOTAL_DISTINCT = 20_000;
  static final long MAX_PROFILE_CELL_EVALUATIONS = 500_000L;
  static final int MAX_PROFILE_DATA_SETS = 200;
  static final int MAX_PROFILE_MEASURES = 60;
  static final int MAX_LOG_CHARS = 4 * 1024 * 1024;
  static final int MAX_LOG_CHUNK_BYTES = ProjectFiles.MAX_TEXT_RESPONSE_BYTES;
  static final int DEFAULT_LOG_CHUNK_BYTES = 16 * 1024;
  static final int MAX_LOCATION_LENGTH = 512;
  static final int MAX_FILTER_LENGTH = 512;
  // A run is among the newest records when it ends; each record of a remote location is a request.
  private static final int MAX_RUN_LOOKUP = 50;
  private static final long AUDIT_POLL_MS = 200L;
  private static final String EXPORTED_PACKAGE = "<exported-package>!";
  private static final Duration LISTENER_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration SERVER_READ_TIMEOUT = Duration.ofMinutes(2);

  @FunctionalInterface
  interface LocationAccess {
    Object with(String locationName, LocationAction action) throws Exception;
  }

  @FunctionalInterface
  interface LocationAction {
    Object apply(IExecutionInfoLocation location) throws Exception;
  }

  private record Child(Execution execution, int depth) {}

  private record ExecutionLink(Execution execution, String relationship) {}

  private static final class ProfileBudget {
    private int distinctValues;
    private long cells;
    private boolean cellLimitReached;

    private boolean reserveDistinct() {
      if (distinctValues >= MAX_PROFILE_TOTAL_DISTINCT) return false;
      distinctValues++;
      return true;
    }

    private boolean reserveCell() {
      if (cells >= MAX_PROFILE_CELL_EVALUATIONS) {
        cellLimitReached = true;
        return false;
      }
      cells++;
      return true;
    }
  }

  private static final class FieldStats {
    private final Set<String> distinct = new LinkedHashSet<>();
    private final List<Object> samples = new ArrayList<>();
    private final List<Map<String, Object>> measures = new ArrayList<>();
    private long observedRows;
    private long nulls;
    private boolean distinctTruncated;
    private BigDecimal numericSum;
    private BigDecimal numericMin;
    private BigDecimal numericMax;
    private String textMin;
    private String textMax;

    private FieldStats() {}

    private void accept(Object stored, ProfileBudget budget) {
      observedRows++;
      if (stored == null) {
        nulls++;
        return;
      }
      Object value = plainValue(stored);
      String distinctValue = String.valueOf(value);
      if (!distinct.contains(distinctValue)) {
        if (distinct.size() < MAX_PROFILE_DISTINCT && budget.reserveDistinct()) {
          distinct.add(distinctValue);
        } else {
          distinctTruncated = true;
        }
      }
      if (samples.size() < MAX_PROFILE_SAMPLES) samples.add(value);
      if (value instanceof Number number) {
        try {
          BigDecimal decimal = new BigDecimal(String.valueOf(number));
          numericSum = numericSum == null ? decimal : numericSum.add(decimal);
          numericMin =
              numericMin == null || decimal.compareTo(numericMin) < 0 ? decimal : numericMin;
          numericMax =
              numericMax == null || decimal.compareTo(numericMax) > 0 ? decimal : numericMax;
          return;
        } catch (NumberFormatException ignored) {
          // The native value is still safe to expose as a bounded sample.
        }
      }
      String text = safeText(String.valueOf(value), 512);
      if (textMin == null || text.compareTo(textMin) < 0) textMin = text;
      if (textMax == null || text.compareTo(textMax) > 0) textMax = text;
    }

    /** Adds what the data profiling sampler of Hop measured over every row of the field. */
    private void measure(String setKey, String field, String copy, RowBuffer buffer) {
      if (measures.size() >= MAX_PROFILE_MEASURES
          || buffer.getBuffer() == null
          || buffer.getBuffer().isEmpty()) return;
      for (ProfilingType type : ProfilingType.values()) {
        if (!setKey.endsWith(": " + type.name() + "-value-" + field)) continue;
        Map<String, Object> measure = new LinkedHashMap<>();
        measure.put(
            "measure", type.name().replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT));
        measure.put("copy", safeText(copy, 32));
        measure.put("value", plainValue(buffer.getBuffer().get(0)[0]));
        measures.add(measure);
        return;
      }
    }

    private Map<String, Object> toMap(boolean scanComplete) {
      Map<String, Object> result = new LinkedHashMap<>();
      result.put("available", observedRows > 0 || !measures.isEmpty());
      result.put("observed_rows", observedRows);
      result.put("nulls", nulls);
      result.put("distinct", distinct.size());
      result.put("distinct_truncated", distinctTruncated);
      result.put("complete", scanComplete && !distinctTruncated);
      result.put("samples", samples);
      result.put("measures", measures);
      if (numericMin != null) {
        result.put("min", numberValue(numericMin));
        result.put("max", numberValue(numericMax));
        result.put(
            "average",
            numberValue(
                numericSum.divide(
                    BigDecimal.valueOf(observedRows - nulls), 8, RoundingMode.HALF_UP)));
      } else if (textMin != null) {
        result.put("min", textMin);
        result.put("max", textMax);
      }
      return result;
    }

    private static Object numberValue(BigDecimal value) {
      try {
        return value.stripTrailingZeros().scale() <= 0
            ? value.longValueExact()
            : value.doubleValue();
      } catch (ArithmeticException ignored) {
        return value.doubleValue();
      }
    }
  }

  private final ProjectFiles files;
  private final LocationAccess locationAccess;

  HopExecutionRepository(
      ProjectFiles files, IVariables variables, IHopMetadataProvider metadataProvider) {
    this(
        files,
        variables,
        metadataProvider,
        (locationName, action) ->
            withNativeLocation(locationName, variables, metadataProvider, action));
  }

  HopExecutionRepository(
      ProjectFiles files,
      IVariables variables,
      IHopMetadataProvider metadataProvider,
      LocationAccess locationAccess) {
    this.files = Objects.requireNonNull(files, "files");
    this.locationAccess = Objects.requireNonNull(locationAccess, "locationAccess");
  }

  Map<String, Object> history(
      String locationName,
      String path,
      String status,
      Long fromEpochMs,
      Long toEpochMs,
      int offset,
      int limit)
      throws Exception {
    validateLocation(locationName);
    validateFilter(path, "path");
    String normalizedStatus = normalizeStatus(status);
    validateEpochRange(fromEpochMs, toEpochMs);
    validatePage(offset, limit);

    return (Map<String, Object>)
        locationAccess.with(
            locationName,
            location ->
                historyAtLocation(
                    location,
                    locationName,
                    path,
                    normalizedStatus,
                    fromEpochMs,
                    toEpochMs,
                    offset,
                    limit));
  }

  Map<String, Object> detail(String locationName, String executionId) throws Exception {
    validateLocation(locationName);
    validateExecutionId(executionId);
    return (Map<String, Object>)
        locationAccess.with(
            locationName, location -> detailAtLocation(location, locationName, executionId));
  }

  /** The log stored with an execution: from an offset, or its end when there is none. */
  Map<String, Object> log(String locationName, String executionId, Long offset, int maxBytes)
      throws Exception {
    validateLocation(locationName);
    validateExecutionId(executionId);
    ProjectFiles.validateTextChunk(offset == null ? 0 : offset, maxBytes);
    String stored = storedLog(locationName, executionId);
    boolean complete = stored.length() <= MAX_LOG_CHARS;
    // Redact the whole text first, so that a secret is never split between two chunks.
    String log =
        SensitiveData.redactSensitiveText(complete ? stored : stored.substring(0, MAX_LOG_CHARS));
    Map<String, Object> chunk =
        files.textChunk("", log, offset == null ? lastLines(log, maxBytes) : offset, maxBytes);
    chunk.remove("path");
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("location", locationName);
    result.put("execution_id", executionId);
    result.put("available", !stored.isEmpty());
    result.put("complete", complete);
    result.putAll(chunk);
    return result;
  }

  /** The error lines of the log stored with an execution, up to a number of them. */
  List<String> logErrors(String locationName, String executionId, int max) throws Exception {
    return storedLog(locationName, executionId)
        .lines()
        .filter(HopRemoteRun::isError)
        .limit(max)
        .map(line -> safeText(line, 1024))
        .toList();
  }

  private String storedLog(String locationName, String executionId) throws Exception {
    return (String)
        locationAccess.with(
            locationName,
            location -> {
              if (location.getExecution(executionId) == null) {
                throw McpException.validation(
                    "EXECUTION_NOT_FOUND", "The native execution was not found.");
              }
              String log = location.getExecutionStateLoggingText(executionId, MAX_LOG_CHARS + 1);
              return log == null ? "" : log;
            });
  }

  /** Where the last lines that fit in a chunk start, as an offset in UTF-8 bytes. */
  private static long lastLines(String log, int maxBytes) {
    byte[] bytes = log.getBytes(StandardCharsets.UTF_8);
    if (bytes.length <= maxBytes) return 0;
    int start = bytes.length - maxBytes;
    for (int i = start; i < bytes.length - 1; i++) if (bytes[i] == '\n') return i + 1L;
    while ((bytes[start] & 0xc0) == 0x80) start++;
    return start;
  }

  /**
   * The execution that a Hop server registered for a run, by the id that it gave to the run. A
   * server closes the audit a moment after the run ends, so this can wait for its last state.
   */
  String findByServerObjectId(String locationName, String serverObjectId, Duration wait)
      throws Exception {
    validateLocation(locationName);
    long deadline = System.nanoTime() + wait.toNanos();
    return (String)
        locationAccess.with(
            locationName,
            location -> {
              String run = "";
              while (true) {
                if (run.isEmpty()) run = findRun(location, serverObjectId);
                if (!run.isEmpty()) {
                  ExecutionState state = location.getExecutionState(run, false);
                  if (state != null && state.getExecutionEndDate() != null) return run;
                }
                if (System.nanoTime() >= deadline) return run;
                Thread.sleep(AUDIT_POLL_MS);
              }
            });
  }

  private static String findRun(IExecutionInfoLocation location, String serverObjectId)
      throws HopException {
    Set<String> read = new LinkedHashSet<>();
    for (String id : location.getExecutionIds(true, MAX_RUN_LOOKUP)) {
      // What a run starts keeps its id too, so the run is the highest record with it.
      String run = "";
      for (String candidate = id; candidate != null && read.add(candidate); ) {
        Execution execution = location.getExecution(candidate);
        if (execution == null) break;
        boolean found = serverObjectId.equals(environment(execution, "ContainerId"));
        if (found) run = candidate;
        ExecutionType type = execution.getExecutionType();
        boolean component = type == ExecutionType.Transform || type == ExecutionType.Action;
        candidate = found || component ? execution.getParentId() : null;
      }
      if (!run.isEmpty()) return run;
    }
    return "";
  }

  Map<String, Object> children(String locationName, String executionId, int maxDepth, int maxNodes)
      throws Exception {
    validateLocation(locationName);
    validateExecutionId(executionId);
    if (maxDepth < 1 || maxDepth > MAX_CHILDREN_DEPTH) {
      throw new IllegalArgumentException("max_depth must be between 1 and " + MAX_CHILDREN_DEPTH);
    }
    if (maxNodes < 1 || maxNodes > MAX_CHILDREN_NODES) {
      throw new IllegalArgumentException("max_nodes must be between 1 and " + MAX_CHILDREN_NODES);
    }

    return (Map<String, Object>)
        locationAccess.with(
            locationName,
            location -> {
              Execution root = location.getExecution(executionId);
              if (root == null) {
                throw McpException.validation(
                    "EXECUTION_NOT_FOUND", "The native execution was not found.");
              }
              // findExecutions/listExecutions may scan or load an entire native location per
              // node. Build one bounded index instead; state is read only for returned children.
              List<String> ids = location.getExecutionIds(true, MAX_HISTORY_SCAN + 1);
              boolean scanTruncated = ids.size() > MAX_HISTORY_SCAN;
              Map<String, Map<String, ExecutionLink>> links = new LinkedHashMap<>();
              Set<String> scannedIds = new LinkedHashSet<>();
              scannedIds.add(executionId);
              indexExecution(links, root);
              for (int i = 0; i < Math.min(ids.size(), MAX_HISTORY_SCAN); i++) {
                String id = ids.get(i);
                if (id == null || !scannedIds.add(id)) continue;
                Execution candidate = location.getExecution(id);
                if (candidate != null) indexExecution(links, candidate);
              }
              Deque<Child> queue = new ArrayDeque<>();
              List<Map<String, Object>> rows = new ArrayList<>();
              java.util.Set<String> visited = new java.util.HashSet<>();
              visited.add(executionId);
              queue.add(new Child(root, 0));
              boolean truncated = scanTruncated;
              while (!queue.isEmpty()) {
                Child current = queue.removeFirst();
                Map<String, ExecutionLink> children =
                    links.getOrDefault(current.execution().getId(), Map.of());
                if (current.depth() >= maxDepth) {
                  if (children.keySet().stream().anyMatch(id -> !visited.contains(id)))
                    truncated = true;
                  continue;
                }
                boolean nodeLimitReached = false;
                for (ExecutionLink link : children.values()) {
                  Execution child = link.execution();
                  if (visited.contains(child.getId())) continue;
                  if (rows.size() >= maxNodes) {
                    truncated = true;
                    nodeLimitReached = true;
                    break;
                  }
                  visited.add(child.getId());
                  ExecutionState state = location.getExecutionState(child.getId(), false);
                  Map<String, Object> row = summary(child, state);
                  row.put("depth", current.depth() + 1);
                  row.put("via_execution_id", safeText(current.execution().getId(), 256));
                  row.put("relationship", link.relationship());
                  rows.add(row);
                  queue.addLast(new Child(child, current.depth() + 1));
                }
                if (nodeLimitReached) break;
              }
              if (!queue.isEmpty()) truncated = true;
              Map<String, Object> result = new LinkedHashMap<>();
              result.put("location", locationName);
              result.put("root_execution_id", executionId);
              result.put("max_depth", maxDepth);
              result.put("max_nodes", maxNodes);
              result.put("visited", visited.size());
              result.put("scanned", scannedIds.size());
              result.put("scan_truncated", scanTruncated);
              result.put("returned", rows.size());
              result.put("truncated", truncated);
              result.put("children", rows);
              return result;
            });
  }

  private static void indexExecution(
      Map<String, Map<String, ExecutionLink>> links, Execution execution) throws McpException {
    if (execution.getId() == null) return;
    HopExecutionRelationships.Relationship relation = HopExecutionRelationships.read(execution);
    addExecutionLink(links, relation.parentId(), execution, "parent");
    addExecutionLink(links, relation.launcherId(), execution, "launcher");
  }

  private static void addExecutionLink(
      Map<String, Map<String, ExecutionLink>> links, String parent, Execution child, String kind) {
    if (!parent.isEmpty()) {
      links
          .computeIfAbsent(parent, ignored -> new LinkedHashMap<>())
          .putIfAbsent(child.getId(), new ExecutionLink(child, kind));
    }
  }

  Map<String, Object> metrics(String locationName, String executionId) throws Exception {
    validateLocation(locationName);
    validateExecutionId(executionId);
    return (Map<String, Object>)
        locationAccess.with(
            locationName, location -> metricsAtLocation(location, locationName, executionId));
  }

  Map<String, Object> diagnosticSnapshot(String locationName, String executionId, int previousLimit)
      throws Exception {
    validateLocation(locationName);
    validateExecutionId(executionId);
    if (previousLimit < 1 || previousLimit > MAX_HISTORY_RESULTS) {
      throw new IllegalArgumentException(
          "previous_limit must be between 1 and " + MAX_HISTORY_RESULTS);
    }
    return (Map<String, Object>)
        locationAccess.with(
            locationName,
            location -> {
              Map<String, Object> detail = detailAtLocation(location, locationName, executionId);
              Map<String, Object> execution =
                  detail.get("execution") instanceof Map<?, ?> raw ? castObjectMap(raw) : Map.of();
              String path = String.valueOf(execution.getOrDefault("path", ""));
              Map<String, Object> metrics = metricsAtLocation(location, locationName, executionId);
              Map<String, Object> history =
                  historyAtLocation(
                      location, locationName, path, "", null, null, 0, previousLimit + 1);
              Map<String, Object> result = new LinkedHashMap<>();
              result.put("detail", detail);
              result.put("metrics", metrics);
              result.put("history", history);
              return result;
            });
  }

  Map<String, Object> profile(
      String locationName, String executionId, String transform, List<String> fields)
      throws Exception {
    validateLocation(locationName);
    validateExecutionId(executionId);
    if (transform != null && transform.length() > MAX_FILTER_LENGTH) {
      throw new IllegalArgumentException("transform exceeds " + MAX_FILTER_LENGTH + " characters");
    }
    if (fields == null || fields.isEmpty())
      throw new IllegalArgumentException("fields are required");
    if (fields.size() > MAX_PROFILE_FIELDS) {
      throw new IllegalArgumentException("fields cannot exceed " + MAX_PROFILE_FIELDS + " entries");
    }
    Map<String, FieldStats> stats = new LinkedHashMap<>();
    ProfileBudget profileBudget = new ProfileBudget();
    for (String field : fields) {
      if (field == null || field.isBlank() || field.length() > 512) {
        throw new IllegalArgumentException("field names must be non-empty and bounded");
      }
      if (stats.size() < MAX_PROFILE_FIELDS) stats.putIfAbsent(field, new FieldStats());
    }

    return (Map<String, Object>)
        locationAccess.with(
            locationName,
            location -> {
              if (location.getExecution(executionId) == null) {
                throw McpException.validation(
                    "EXECUTION_NOT_FOUND", "The native execution was not found.");
              }
              ExecutionData data = storedRows(location, executionId);
              Set<String> storedFields = new LinkedHashSet<>();
              long rowsScanned = 0L;
              int dataSetsScanned = 0;
              boolean rowsTruncated = false;
              if (data != null && data.getDataSets() != null) {
                for (Map.Entry<String, RowBuffer> entry : data.getDataSets().entrySet()) {
                  ExecutionDataSetMeta meta =
                      data.getSetMetaData() == null
                          ? null
                          : data.getSetMetaData().get(entry.getKey());
                  if (!matchesTransform(meta, transform)) continue;
                  String profiled = meta == null ? null : meta.getFieldName();
                  boolean measured = profiled != null && !profiled.isEmpty();
                  FieldStats fieldStats = measured ? statsOf(stats, profiled) : null;
                  if (measured && fieldStats == null) continue;
                  if (dataSetsScanned >= MAX_PROFILE_DATA_SETS) {
                    rowsTruncated = true;
                    break;
                  }
                  dataSetsScanned++;
                  RowBuffer buffer = entry.getValue();
                  if (buffer == null || buffer.getRowMeta() == null) continue;
                  if (measured) {
                    // Hop's own profile of a field: a measure, or rows that repeat the sample.
                    fieldStats.measure(entry.getKey(), profiled, meta.getCopyNr(), buffer);
                    continue;
                  }
                  IRowMeta rowMeta = buffer.getRowMeta();
                  for (String name : rowMeta.getFieldNames()) {
                    if (storedFields.size() < MAX_PROFILE_FIELDS)
                      storedFields.add(safeText(name, 512));
                  }
                  List<Object[]> rows = buffer.getBuffer() == null ? List.of() : buffer.getBuffer();
                  Map<String, Integer> fieldIndexes = new LinkedHashMap<>();
                  for (String field : stats.keySet()) {
                    int index = rowMeta.indexOfValue(field);
                    if (index >= 0) fieldIndexes.put(field, index);
                  }
                  if (fieldIndexes.isEmpty()) continue;
                  for (Object[] row : rows) {
                    if (rowsScanned >= MAX_PROFILE_ROWS) {
                      rowsTruncated = true;
                      break;
                    }
                    rowsScanned++;
                    if (row == null) continue;
                    for (Map.Entry<String, Integer> fieldIndex : fieldIndexes.entrySet()) {
                      if (!profileBudget.reserveCell()) {
                        rowsTruncated = true;
                        break;
                      }
                      int index = fieldIndex.getValue();
                      if (index < row.length) {
                        stats.get(fieldIndex.getKey()).accept(row[index], profileBudget);
                      }
                    }
                    if (profileBudget.cellLimitReached) break;
                  }
                  if (rowsScanned >= MAX_PROFILE_ROWS || profileBudget.cellLimitReached) {
                    rowsTruncated = true;
                    break;
                  }
                }
              }
              Map<String, Object> fieldOutput = new LinkedHashMap<>();
              boolean profileAvailable = false;
              for (Map.Entry<String, FieldStats> field : stats.entrySet()) {
                Map<String, Object> value =
                    field.getValue().toMap(!rowsTruncated && data != null && data.isFinished());
                profileAvailable |= Boolean.TRUE.equals(value.get("available"));
                if (SensitiveData.isSensitiveKey(field.getKey())) {
                  value.remove("min");
                  value.remove("max");
                  value.remove("average");
                  value.put("samples", List.of());
                  value.put("measures", List.of());
                } else {
                  value.put("samples", SensitiveData.redactValue(value.get("samples")));
                  value.put("measures", SensitiveData.redactValue(value.get("measures")));
                }
                fieldOutput.put(safeText(field.getKey(), 512), value);
              }
              Map<String, Object> result = new LinkedHashMap<>();
              result.put("location", locationName);
              result.put("execution_id", executionId);
              result.put("transform", safeText(transform, MAX_FILTER_LENGTH));
              result.put("available", data != null && profileAvailable);
              result.put("source", "stored_execution_data");
              result.put("data_sets_scanned", dataSetsScanned);
              result.put("rows_scanned", rowsScanned);
              result.put("rows_truncated", rowsTruncated);
              result.put("stored_fields", List.copyOf(storedFields));
              result.put("fields", fieldOutput);
              return result;
            });
  }

  private Map<String, Object> detailAtLocation(
      IExecutionInfoLocation location, String locationName, String executionId) throws Exception {
    Execution execution = location.getExecution(executionId);
    if (execution == null) {
      throw McpException.validation("EXECUTION_NOT_FOUND", "The native execution was not found.");
    }
    ExecutionState state = location.getExecutionState(executionId, false);
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("location", locationName);
    result.put("execution", summary(execution, state));
    result.put("state", state == null ? stateRow(executionId) : stateRow(state));
    result.put(
        "children_count",
        state == null || state.getChildIds() == null
            ? 0
            : Math.min(MAX_CHILD_IDS, state.getChildIds().size()));
    result.put("metrics", state == null ? List.of() : metricRows(state.getMetrics()));
    result.put("details", state == null ? Map.of() : boundedDetails(state.getDetails()));
    result.put("errors", state == null ? List.of() : errorDetails(state));
    result.put(
        "log_level", execution.getLogLevel() == null ? "" : execution.getLogLevel().getCode());
    result.put(
        "logging_available",
        state != null && state.getLoggingText() != null && !state.getLoggingText().isBlank());
    return result;
  }

  private Map<String, Object> metricsAtLocation(
      IExecutionInfoLocation location, String locationName, String executionId) throws Exception {
    Execution execution = location.getExecution(executionId);
    if (execution == null) {
      throw McpException.validation("EXECUTION_NOT_FOUND", "The native execution was not found.");
    }
    ExecutionState state = location.getExecutionState(executionId, false);
    List<Map<String, Object>> rows = state == null ? List.of() : metricRows(state.getMetrics());
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("location", locationName);
    result.put("execution_id", executionId);
    result.put(
        "available", state != null && state.getMetrics() != null && !state.getMetrics().isEmpty());
    result.put("component_count", rows.size());
    result.put(
        "truncated",
        state != null && state.getMetrics() != null && state.getMetrics().size() > rows.size());
    result.put("components", rows);
    return result;
  }

  private static Map<String, Object> castObjectMap(Map<?, ?> input) {
    Map<String, Object> result = new LinkedHashMap<>();
    for (Map.Entry<?, ?> entry : input.entrySet()) {
      if (entry.getKey() != null) result.put(String.valueOf(entry.getKey()), entry.getValue());
    }
    return result;
  }

  private Map<String, Object> historyAtLocation(
      IExecutionInfoLocation location,
      String locationName,
      String path,
      String normalizedStatus,
      Long fromEpochMs,
      Long toEpochMs,
      int offset,
      int limit)
      throws Exception {
    HopTopLevelRuns runs = new HopTopLevelRuns(location);
    List<Map<String, Object>> page = new ArrayList<>();
    int examined = 0;
    int matched = 0;
    boolean pageLimitReached = false;
    boolean runLimitReached = false;
    for (String id : runs.ids()) {
      Execution execution = runs.read(id);
      if (execution == null) continue;
      if (++examined > MAX_HISTORY_SCAN) {
        runLimitReached = true;
        break;
      }
      if (!matchesExecution(execution, path, fromEpochMs, toEpochMs)) continue;

      ExecutionState state = location.getExecutionState(id, false);
      runs.learnChildren(state);
      if (!normalizedStatus.isBlank() && !normalizedStatus.equals(statusOf(state))) continue;

      matched++;
      if (matched <= offset) continue;
      if (page.size() < limit) {
        page.add(summary(execution, state));
      } else {
        pageLimitReached = true;
        break;
      }
    }

    boolean hasMore = pageLimitReached || runLimitReached;
    boolean scanTruncated = runLimitReached || runs.mayMissOlderRuns();
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("location", locationName);
    result.put("path", path == null ? "" : path);
    result.put("status", normalizedStatus);
    result.put("from_epoch_ms", fromEpochMs == null ? 0L : fromEpochMs);
    result.put("to_epoch_ms", toEpochMs == null ? 0L : toEpochMs);
    result.put("offset", offset);
    result.put("limit", limit);
    result.put("count", matched);
    result.put("count_complete", !hasMore && !scanTruncated);
    result.put("returned", page.size());
    result.put("has_more", hasMore);
    result.put("scan_truncated", scanTruncated);
    result.put("executions", page);
    return result;
  }

  private boolean matchesExecution(
      Execution execution, String path, Long fromEpochMs, Long toEpochMs) {
    String query = path == null ? "" : path.trim().toLowerCase(Locale.ROOT);
    if (!query.isBlank()) {
      String filename = safePath(execution.getFilename()).toLowerCase(Locale.ROOT);
      String name = safeText(execution.getName(), 512).toLowerCase(Locale.ROOT);
      if (!filename.contains(query) && !name.contains(query)) return false;
    }
    long start = epoch(execution.getExecutionStartDate());
    if (fromEpochMs != null && start < fromEpochMs) return false;
    return toEpochMs == null || start <= toEpochMs;
  }

  /** A local run keeps the rows of its transforms together; other engines, a set for each one. */
  private static ExecutionData storedRows(IExecutionInfoLocation location, String executionId)
      throws HopException {
    ExecutionData together =
        location.getExecutionData(executionId, ExecutionDataBuilder.ALL_TRANSFORMS);
    return together == null ? location.getExecutionData(executionId, null) : together;
  }

  private static FieldStats statsOf(Map<String, FieldStats> stats, String field) {
    for (Map.Entry<String, FieldStats> entry : stats.entrySet()) {
      if (entry.getKey().equalsIgnoreCase(field)) return entry.getValue();
    }
    return null;
  }

  /** A bounded value that JSON can hold; dates in ISO format, so that they also sort as text. */
  private static Object plainValue(Object value) {
    if (value == null || value instanceof Number || value instanceof Boolean) return value;
    if (value instanceof Date date) return Instant.ofEpochMilli(date.getTime()).toString();
    if (value instanceof byte[] bytes) return "<" + bytes.length + " bytes>";
    return safeText(String.valueOf(value), 512);
  }

  private static boolean matchesTransform(ExecutionDataSetMeta metadata, String transform) {
    if (transform == null || transform.isBlank()) return true;
    return metadata != null
        && metadata.getName() != null
        && metadata.getName().equalsIgnoreCase(transform.trim());
  }

  private static Object withNativeLocation(
      String locationName,
      IVariables variables,
      IHopMetadataProvider metadataProvider,
      LocationAction action)
      throws Exception {
    IHopMetadataSerializer<ExecutionInfoLocation> serializer =
        metadataProvider.getSerializer(ExecutionInfoLocation.class);
    ExecutionInfoLocation metadata = serializer.load(locationName);
    if (metadata == null) {
      throw McpException.validation(
          "EXECUTION_LOCATION_NOT_FOUND",
          "The native execution information location was not found.");
    }
    IExecutionInfoLocation location = metadata.getExecutionInfoLocation();
    if (location == null) {
      throw McpException.validation(
          "EXECUTION_LOCATION_INVALID", "The native execution information location is invalid.");
    }
    if (!(location instanceof RemoteExecutionInfoLocation remote)) {
      return use(location, variables, metadataProvider, action);
    }
    try {
      requireServer(remote, variables, metadataProvider);
      return HopServerClient.within(
          SERVER_READ_TIMEOUT, () -> use(location, variables, metadataProvider, action));
    } catch (Exception failure) {
      throw explained(failure);
    }
  }

  private static Object use(
      IExecutionInfoLocation location,
      IVariables variables,
      IHopMetadataProvider metadataProvider,
      LocationAction action)
      throws Exception {
    Exception failure = null;
    try {
      location.initialize(variables, metadataProvider);
      return action.apply(location);
    } catch (Exception exception) {
      failure = exception;
      throw exception;
    } finally {
      try {
        location.close();
      } catch (Exception closeException) {
        if (failure == null) throw closeException;
      }
    }
  }

  /** Checks that the server is there, because Hop's client waits minutes for one that is off. */
  private static void requireServer(
      RemoteExecutionInfoLocation location,
      IVariables variables,
      IHopMetadataProvider metadataProvider)
      throws Exception {
    HopServerMeta server =
        metadataProvider
            .getSerializer(HopServerMeta.class)
            .load(variables.resolve(location.getServerName()));
    if (server == null) {
      throw McpException.validation(
          "HOP_SERVER_NOT_DEFINED",
          "The audit location names a Hop server that is not defined in this project.");
    }
    new HopServerClient(server, variables).requireListener(LISTENER_TIMEOUT);
  }

  private static Exception explained(Exception exception) {
    if (exception instanceof McpException) return exception;
    HopServerFailure known = HopServerFailure.of(exception);
    if (known == null) return exception;
    if (!"HOP_SERVER_ERROR".equals(known.code())) return known.exception();
    return McpException.precondition(
        "HOP_SERVER_AUDIT_UNAVAILABLE",
        "The Hop server cannot read that audit location. It needs the location in its own metadata;"
            + " hop_test_connection with type execution-info-location tells what is missing.",
        true);
  }

  private static String environment(Execution execution, String detail) {
    Map<String, String> details = execution.getEnvironmentDetails();
    return details == null ? "" : safeText(details.get(detail), 256);
  }

  private Map<String, Object> summary(Execution execution, ExecutionState state)
      throws McpException {
    Map<String, Object> row = new LinkedHashMap<>();
    long start = epoch(execution.getExecutionStartDate());
    long end = state == null ? 0L : epoch(state.getExecutionEndDate());
    row.put("execution_id", safeText(execution.getId(), 256));
    row.put("path", safePath(execution.getFilename()));
    row.put("name", safeText(execution.getName(), 512));
    row.put("type", typeOf(execution.getExecutionType()));
    row.put("parent_id", safeText(execution.getParentId(), 256));
    HopExecutionRelationships.Relationship relationship = HopExecutionRelationships.read(execution);
    row.put("owner_execution_id", safeText(relationship.ownerId(), 256));
    row.put("launched_by_id", safeText(relationship.launcherId(), 256));
    row.put("parent_relationship", relationship.source());
    row.put("run_configuration", safeText(execution.getRunConfigurationName(), 256));
    row.put("host", environment(execution, "HostName"));
    row.put("server_object_id", environment(execution, "ContainerId"));
    row.put("registration_epoch_ms", epoch(execution.getRegistrationDate()));
    row.put("start_epoch_ms", start);
    row.put("end_epoch_ms", end);
    row.put("duration_ms", end > 0L && start > 0L ? Math.max(0L, end - start) : 0L);
    row.put("status", statusOf(state));
    row.put("failed", state != null && state.isFailed());
    row.put("active", state != null && state.isRunning());
    return row;
  }

  private static Map<String, Object> stateRow(String executionId) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("execution_id", executionId);
    row.put("type", "");
    row.put("parent_id", "");
    row.put("name", "");
    row.put("status", "unavailable");
    row.put("status_description", "");
    row.put("failed", false);
    row.put("running", false);
    row.put("finished", false);
    row.put("end_epoch_ms", 0L);
    row.put("child_ids", List.of());
    return row;
  }

  private static Map<String, Object> stateRow(ExecutionState state) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("execution_id", safeText(state.getId(), 256));
    row.put("type", typeOf(state.getExecutionType()));
    row.put("parent_id", safeText(state.getParentId(), 256));
    row.put("name", safeText(state.getName(), 512));
    row.put("status", statusOf(state));
    row.put("status_description", safeText(state.getStatusDescription(), 512));
    row.put("failed", state.isFailed());
    row.put("running", state.isRunning());
    row.put("finished", state.isFinished());
    row.put("end_epoch_ms", epoch(state.getExecutionEndDate()));
    row.put("child_ids", boundedStrings(state.getChildIds(), MAX_CHILD_IDS));
    return row;
  }

  private static List<Map<String, Object>> metricRows(
      List<ExecutionStateComponentMetrics> metrics) {
    if (metrics == null || metrics.isEmpty()) return List.of();
    List<Map<String, Object>> rows = new ArrayList<>();
    int count = 0;
    for (ExecutionStateComponentMetrics metric : metrics) {
      if (count++ >= MAX_COMPONENT_METRICS) break;
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("component", safeText(metric == null ? null : metric.getComponentName(), 512));
      row.put("copy", safeText(metric == null ? null : metric.getComponentCopy(), 128));
      row.put("metrics", boundedMetrics(metric == null ? null : metric.getMetrics()));
      rows.add(row);
    }
    return rows;
  }

  private static Map<String, Object> boundedMetrics(Map<String, Long> metrics) {
    if (metrics == null || metrics.isEmpty()) return Map.of();
    Map<String, Object> result = new LinkedHashMap<>();
    metrics.keySet().stream()
        .filter(Objects::nonNull)
        .sorted()
        .limit(MAX_METRIC_VALUES)
        .forEach(key -> result.put(safeText(key, 256), metrics.get(key)));
    return result;
  }

  private static Map<String, Object> boundedDetails(Map<String, String> details) {
    if (details == null || details.isEmpty()) return Map.of();
    Map<String, Object> result = new LinkedHashMap<>();
    details.keySet().stream()
        .filter(Objects::nonNull)
        .sorted()
        .limit(MAX_DETAILS)
        .forEach(key -> result.put(safeText(key, 256), SensitiveData.redactText(details.get(key))));
    return result;
  }

  private static List<String> errorDetails(ExecutionState state) {
    if (state.getDetails() == null || state.getDetails().isEmpty()) return List.of();
    List<String> errors = new ArrayList<>();
    for (Map.Entry<String, String> entry : state.getDetails().entrySet()) {
      String key = entry.getKey() == null ? "" : entry.getKey().toLowerCase(Locale.ROOT);
      if (!key.contains("error") && !key.contains("exception") && !key.contains("failure")) {
        continue;
      }
      if (errors.size() >= MAX_ERRORS) break;
      errors.add(safeText(entry.getValue(), 1024));
    }
    return errors;
  }

  /** The definition of a path that a remote run read from an exported package. */
  static String projectPath(String path) {
    return path.startsWith(EXPORTED_PACKAGE) ? path.substring(EXPORTED_PACKAGE.length()) : path;
  }

  private String safePath(String filename) {
    if (filename == null || filename.isBlank()) return "";
    // A remote run reads its definition from an exported package on the server, such as
    // zip:file:///tmp/export_<id>.zip!flows/load.hpl. Keep the definition, not the server's path.
    int entry = filename.startsWith("zip:") ? filename.lastIndexOf('!') : -1;
    if (entry >= 0) {
      String definition = filename.substring(entry + 1).replace('\\', '/').replaceFirst("^/+", "");
      return EXPORTED_PACKAGE + safeText(definition, 4096);
    }
    try {
      Path path = Path.of(filename);
      if (!path.isAbsolute()) {
        Path normalizedRelative = path.normalize();
        if (normalizedRelative.startsWith(Path.of(".."))) return "<outside-project>";
        return safeText(normalizedRelative.toString().replace('\\', '/'), 4096);
      }
      Path normalized = path.toAbsolutePath().normalize();
      if (normalized.startsWith(files.root())) return files.relative(normalized);
    } catch (RuntimeException ignored) {
      // Fall through to the protected marker.
    }
    return "<outside-project>";
  }

  private static String statusOf(ExecutionState state) {
    if (state == null) return "unavailable";
    if (state.isFailed()) return "failed";
    if (state.isRunning()) return "running";
    // What was stopped also counts as finished; only its description tells.
    if (Pipeline.STRING_STOPPED.equalsIgnoreCase(state.getStatusDescription())) return "stopped";
    if (state.isFinished()) return "finished";
    String description = state.getStatusDescription();
    return description == null || description.isBlank()
        ? "unknown"
        : safeText(description, 256).toLowerCase(Locale.ROOT);
  }

  private static String typeOf(ExecutionType type) {
    return type == null ? "" : type.name().toLowerCase(Locale.ROOT);
  }

  private static long epoch(Date date) {
    return date == null ? 0L : Math.max(0L, date.getTime());
  }

  private static List<String> boundedStrings(List<String> values, int max) {
    if (values == null || values.isEmpty()) return List.of();
    List<String> result = new ArrayList<>();
    for (String value : values) {
      if (result.size() >= max) break;
      result.add(safeText(value, 256));
    }
    return result;
  }

  private static String safeText(String value, int max) {
    if (value == null) return "";
    String redacted = SensitiveData.redactText(value);
    if (redacted == null) return "";
    return redacted.length() <= max ? redacted : redacted.substring(0, max);
  }

  private static String normalizeStatus(String status) {
    String value = status == null ? "" : status.trim().toLowerCase(Locale.ROOT);
    if (!value.isBlank()
        && !List.of("running", "finished", "failed", "stopped", "unknown", "unavailable")
            .contains(value)) {
      throw new IllegalArgumentException(
          "status must be running, finished, failed, stopped, or unknown");
    }
    return value;
  }

  private static void validateLocation(String locationName) {
    if (locationName == null || locationName.isBlank()) {
      throw new IllegalArgumentException("location is required");
    }
    if (locationName.length() > MAX_LOCATION_LENGTH) {
      throw new IllegalArgumentException("location exceeds " + MAX_LOCATION_LENGTH + " characters");
    }
  }

  private static void validateExecutionId(String executionId) {
    if (executionId == null || executionId.isBlank()) {
      throw new IllegalArgumentException("execution_id is required");
    }
    if (executionId.length() > 256) throw new IllegalArgumentException("execution_id is too long");
  }

  private static void validateFilter(String filter, String name) {
    if (filter != null && filter.length() > MAX_FILTER_LENGTH) {
      throw new IllegalArgumentException(name + " exceeds " + MAX_FILTER_LENGTH + " characters");
    }
  }

  private static void validateEpochRange(Long fromEpochMs, Long toEpochMs) {
    if (fromEpochMs != null && fromEpochMs < 0L)
      throw new IllegalArgumentException("from_epoch_ms must be non-negative");
    if (toEpochMs != null && toEpochMs < 0L)
      throw new IllegalArgumentException("to_epoch_ms must be non-negative");
    if (fromEpochMs != null && toEpochMs != null && fromEpochMs > toEpochMs) {
      throw new IllegalArgumentException("from_epoch_ms must not exceed to_epoch_ms");
    }
  }

  private static void validatePage(int offset, int limit) {
    if (offset < 0 || offset > MAX_HISTORY_SCAN) {
      throw new IllegalArgumentException("offset must be between 0 and " + MAX_HISTORY_SCAN);
    }
    if (limit < 1 || limit > MAX_HISTORY_RESULTS) {
      throw new IllegalArgumentException("limit must be between 1 and " + MAX_HISTORY_RESULTS);
    }
  }
}
