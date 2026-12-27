package io.github.michaaels.hop.mcp;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.apache.hop.core.Const;
import org.apache.hop.core.database.DatabaseMeta;
import org.apache.hop.core.database.DatabaseTestResults;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.core.vfs.HopVfs;
import org.apache.hop.execution.ExecutionInfoLocation;
import org.apache.hop.execution.IExecutionInfoLocation;
import org.apache.hop.execution.local.FileExecutionInfoLocation;
import org.apache.hop.execution.remote.RemoteExecutionInfoLocation;
import org.apache.hop.metadata.api.IHopMetadata;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.metadata.api.IHopMetadataSerializer;
import org.apache.hop.server.HopServerMeta;
import org.apache.hop.www.HopServerPipelineStatus;
import org.apache.hop.www.HopServerStatus;
import org.apache.hop.www.HopServerWorkflowStatus;
import org.apache.hop.www.RemoteHopServer;

/** Explicitly authorized, bounded native checks of databases, Hop servers and audit locations. */
final class HopConnectionService {
  static final String DATABASE = "rdbms";
  static final String SERVER = "server";
  static final String AUDIT = "execution-info-location";
  static final int MAX_HINT_LENGTH = 1_024;
  static final int DEFAULT_TIMEOUT_SECONDS = 30;
  static final int MAX_TIMEOUT_SECONDS = 60;
  static final int MAX_NAME_LENGTH = 512;

  private static final Pattern URI_CREDENTIALS =
      Pattern.compile("(?i)(://[^\\s/@:]+:)[^\\s/@]+(@)");
  private static final Pattern URI_SECRET_QUERY =
      Pattern.compile(
          "(?i)([?&](?:password|passwd|pwd|token|secret|api[_-]?key)=)[^&\\s]+",
          Pattern.CASE_INSENSITIVE);

  private static final Pattern STACK_FRAME =
      Pattern.compile(
          "at \\S+\\([^)]*\\)(?: ~?\\[.*])?|\\.\\.\\. \\d+ (?:more|common frames omitted)");

  @FunctionalInterface
  interface ConnectionProbe {
    DatabaseTestResults test(DatabaseMeta connection, IVariables variables) throws Exception;
  }

  @FunctionalInterface
  interface ConnectionLoader {
    DatabaseMeta load(String name) throws Exception;
  }

  /** What a check found. {@code server} describes the Hop server that answered, if any. */
  private record Check(boolean success, String message, String hint, Map<String, Object> server) {
    private static Check passed(String message) {
      return new Check(true, message, "", null);
    }

    private static Check failed(String message, String hint) {
      return new Check(false, message, hint, null);
    }
  }

  private final IHopMetadataProvider metadataProvider;
  private final IVariables variables;
  private final boolean allowDeepCheck;
  private final ConnectionProbe probe;
  private final ConnectionLoader loader;

  HopConnectionService(
      IHopMetadataProvider metadataProvider, IVariables variables, boolean allowDeepCheck) {
    this(
        metadataProvider,
        variables,
        allowDeepCheck,
        (connection, boundedVariables) -> connection.testConnectionSuccess(boundedVariables),
        null);
  }

  HopConnectionService(
      IHopMetadataProvider metadataProvider,
      IVariables variables,
      boolean allowDeepCheck,
      ConnectionProbe probe) {
    this(metadataProvider, variables, allowDeepCheck, probe, null);
  }

  HopConnectionService(
      IHopMetadataProvider metadataProvider,
      IVariables variables,
      boolean allowDeepCheck,
      ConnectionProbe probe,
      ConnectionLoader loader) {
    this.metadataProvider = metadataProvider;
    this.variables = variables;
    this.allowDeepCheck = allowDeepCheck;
    this.probe = probe;
    this.loader = loader == null ? this::loadNative : loader;
  }

  Map<String, Object> testConnection(String type, String name, int timeoutSeconds)
      throws Exception {
    String requested = type == null || type.isBlank() ? DATABASE : type;
    return switch (requested) {
      case DATABASE -> testConnection(name, timeoutSeconds);
      case SERVER -> testServer(name, timeoutSeconds);
      case AUDIT -> testAudit(name, timeoutSeconds);
      default ->
          throw new IllegalArgumentException(
              "type must be " + DATABASE + ", " + SERVER + " or " + AUDIT);
    };
  }

  Map<String, Object> testConnection(String name, int timeoutSeconds) throws Exception {
    requireDeepCheck();
    requireName(name);
    validateTimeout(timeoutSeconds);
    DatabaseMeta connection = loader.load(name);
    if (connection != null) {
      List<String> missing = missingVariables(connection);
      if (!missing.isEmpty()) return withoutVariables(DATABASE, name, timeoutSeconds, missing);
    }

    Variables boundedVariables = new Variables();
    if (variables != null) boundedVariables.initializeFrom(variables);
    boundedVariables.setVariable(
        Const.HOP_DATABASE_CONNECTION_TIMEOUT, Integer.toString(timeoutSeconds));
    boundedVariables.setVariable(
        Const.HOP_DATABASE_SOCKET_TIMEOUT, Integer.toString(timeoutSeconds));

    Future<DatabaseTestResults> future =
        HopDeepCheckExecutor.submit(
            () -> HopJdbcGlobalStateGuard.call(() -> probe.test(connection, boundedVariables)));
    try {
      DatabaseTestResults result = future.get(timeoutSeconds, TimeUnit.SECONDS);
      boolean success = result != null && result.isSuccess();
      String message = result == null ? "No diagnostic message was returned." : result.getMessage();
      return result(
          DATABASE,
          name,
          success ? "success" : "failure",
          timeoutSeconds,
          new Check(success, message, success ? "" : HopDatabaseHints.of(message), null),
          List.of());
    } catch (TimeoutException timeout) {
      HopDeepCheckExecutor.cancel(future, true);
      return result(
          DATABASE,
          name,
          "timeout",
          timeoutSeconds,
          Check.failed(
              "The native connection test exceeded the configured timeout.",
              HopDatabaseHints.of("timeout")),
          List.of());
    } catch (InterruptedException interrupted) {
      HopDeepCheckExecutor.cancel(future, false);
      Thread.currentThread().interrupt();
      throw interrupted;
    } catch (ExecutionException execution) {
      Throwable cause = execution.getCause();
      String message = cause == null ? "The native connection test failed." : cause.getMessage();
      return result(
          DATABASE,
          name,
          "failure",
          timeoutSeconds,
          Check.failed(message, HopDatabaseHints.of(message)),
          List.of());
    }
  }

  private Map<String, Object> testServer(String name, int timeoutSeconds) throws Exception {
    requireDeepCheck();
    requireName(name);
    validateTimeout(timeoutSeconds);
    HopServerMeta server = load(HopServerMeta.class, name, "Hop server");
    List<String> missing = missingVariables(server);
    return missing.isEmpty()
        ? run(SERVER, name, timeoutSeconds, () -> checkServer(server, timeoutSeconds))
        : withoutVariables(SERVER, name, timeoutSeconds, missing);
  }

  private Map<String, Object> testAudit(String name, int timeoutSeconds) throws Exception {
    requireDeepCheck();
    requireName(name);
    validateTimeout(timeoutSeconds);
    IExecutionInfoLocation location =
        load(ExecutionInfoLocation.class, name, "audit location").getExecutionInfoLocation();
    if (location == null) {
      throw McpException.validation(
          "EXECUTION_LOCATION_INVALID", "The native execution information location is invalid.");
    }
    if (location instanceof FileExecutionInfoLocation folder) {
      List<String> missing = missingVariables(folder.getRootFolder());
      return missing.isEmpty()
          ? run(AUDIT, name, timeoutSeconds, () -> checkFolder(folder))
          : withoutVariables(AUDIT, name, timeoutSeconds, missing);
    }
    if (location instanceof RemoteExecutionInfoLocation remote) {
      HopServerMeta server =
          load(HopServerMeta.class, variables.resolve(remote.getServerName()), "Hop server");
      List<String> missing = missingVariables(server);
      return missing.isEmpty()
          ? run(AUDIT, name, timeoutSeconds, () -> checkRemote(remote, server, timeoutSeconds))
          : withoutVariables(AUDIT, name, timeoutSeconds, missing);
    }
    return run(AUDIT, name, timeoutSeconds, () -> checkReadable(location));
  }

  private Map<String, Object> run(
      String type, String name, int timeoutSeconds, Callable<Check> check) throws Exception {
    Future<Check> future = HopDeepCheckExecutor.submit(check);
    try {
      Check found = future.get(timeoutSeconds, TimeUnit.SECONDS);
      return result(
          type, name, found.success() ? "success" : "failure", timeoutSeconds, found, List.of());
    } catch (TimeoutException timeout) {
      HopDeepCheckExecutor.cancel(future, true);
      return result(
          type,
          name,
          "timeout",
          timeoutSeconds,
          Check.failed(
              "The check exceeded the configured timeout.",
              "Check that the machine is on, the network and its firewall."),
          List.of());
    } catch (InterruptedException interrupted) {
      HopDeepCheckExecutor.cancel(future, false);
      Thread.currentThread().interrupt();
      throw interrupted;
    } catch (ExecutionException execution) {
      Throwable cause = execution.getCause();
      HopServerFailure known = HopServerFailure.of(cause);
      return result(
          type,
          name,
          "failure",
          timeoutSeconds,
          known == null
              ? Check.failed(cause == null ? "The check failed." : cause.getMessage(), "")
              : Check.failed(known.message(), known.hint()),
          List.of());
    }
  }

  private Check checkServer(HopServerMeta server, int timeoutSeconds) throws Exception {
    HopServerClient client = new HopServerClient(server, variables);
    client.requireListener(margin(timeoutSeconds));
    HopServerStatus status;
    try {
      status = new RemoteHopServer(server).requestServerStatus(variables);
    } catch (Exception failure) {
      HopServerFailure known = client.explained(HopServerFailure.of(failure));
      if (known != null) return Check.failed(known.message(), known.hint());
      HopServerFailure other = HopServerFailure.ofStatus(404);
      return Check.failed(other.message(), other.hint());
    }
    if (status.isShuttingDown()) {
      return Check.failed(
          "The Hop server is shutting down and takes no new runs.", "Start it again.");
    }
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("status", bounded(status.getStatusDescription()));
    details.put(
        "running_pipelines",
        status.getPipelineStatusList().stream().filter(HopServerPipelineStatus::isRunning).count());
    details.put(
        "running_workflows",
        status.getWorkflowStatusList().stream().filter(HopServerWorkflowStatus::isRunning).count());
    details.put(
        "system",
        bounded(
            status.getOsName() + " " + status.getOsVersion() + " " + status.getOsArchitecture()));
    details.put("cpu_cores", Math.max(0, status.getCpuCores()));
    details.put("memory_free_bytes", Math.max(0L, status.getMemoryFree()));
    details.put("memory_total_bytes", Math.max(0L, status.getMemoryTotal()));
    details.put("uptime_ms", Math.max(0L, status.getUptime()));
    return new Check(true, "The Hop server answers and accepts the user.", "", details);
  }

  private Check checkFolder(FileExecutionInfoLocation folder) throws Exception {
    // Opening the location would create its folder, on this machine even if it is for a server.
    if (!HopVfs.fileExists(variables.resolve(folder.getRootFolder()))) {
      return folder.isCreateParentFolder()
          ? Check.passed(
              "The folder does not exist on this machine yet. Hop creates it with the first run.")
          : Check.failed(
              "The folder does not exist on this machine.",
              "Create it, or set createParentFolder to true.");
    }
    return checkReadable(folder);
  }

  private Check checkRemote(
      RemoteExecutionInfoLocation remote, HopServerMeta server, int timeoutSeconds)
      throws Exception {
    HopServerClient client = new HopServerClient(server, variables);
    client.requireListener(margin(timeoutSeconds));
    try {
      return checkReadable(remote);
    } catch (Exception failure) {
      HopServerFailure known = client.explained(HopServerFailure.of(failure));
      if (known == null) throw failure;
      if (!"HOP_SERVER_ERROR".equals(known.code())) {
        return Check.failed(known.message(), known.hint());
      }
      String location = variables.resolve(remote.getLocationName());
      return client.readMetadata(AUDIT, location) == null
          ? Check.failed(
              "The Hop server does not have the audit location '" + bounded(location) + "'.",
              "Create it there with hop_mutate_metadata and its server parameter, or copy its file"
                  + " to the metadata folder of the server.")
          : Check.failed(
              "The Hop server has the audit location '"
                  + bounded(location)
                  + "' but cannot open it.",
              "Check on the server that its folder exists and that it can write there.");
    }
  }

  // Leaves time to answer with the reason before the whole check times out.
  private static Duration margin(int timeoutSeconds) {
    return Duration.ofMillis(timeoutSeconds * 800L);
  }

  private Check checkReadable(IExecutionInfoLocation location) throws Exception {
    location.initialize(variables, metadataProvider);
    try {
      return Check.passed(
          location.getExecutionIds(true, 1).isEmpty()
              ? "The audit location can be read. It has no runs yet."
              : "The audit location can be read.");
    } finally {
      location.close();
    }
  }

  private <T extends IHopMetadata> T load(Class<T> type, String name, String noun)
      throws Exception {
    T object = metadataProvider == null ? null : metadataProvider.getSerializer(type).load(name);
    if (object == null) {
      throw McpException.validation(
          "METADATA_NOT_FOUND", "There is no " + noun + " with that name in this project.");
    }
    return object;
  }

  private List<String> missingVariables(DatabaseMeta connection) {
    List<String> values = new ArrayList<>();
    values.add(connection.getHostname());
    values.add(connection.getPort());
    values.add(connection.getDatabaseName());
    values.add(connection.getUsername());
    values.add(connection.getPassword());
    values.add(connection.getManualUrl());
    if (connection.isSshTunnelEnabled()) {
      values.add(connection.getSshTunnelHost());
      values.add(connection.getSshTunnelPort());
      values.add(connection.getSshTunnelUsername());
      if (connection.isSshTunnelUsePrivateKey()) {
        values.add(connection.getSshTunnelPrivateKeyFile());
        values.add(connection.getSshTunnelPassphrase());
      } else {
        values.add(connection.getSshTunnelPassword());
      }
    }
    return missingVariables(values.toArray(String[]::new));
  }

  private List<String> missingVariables(HopServerMeta server) {
    return missingVariables(
        server.getHostname(),
        server.getPort(),
        server.getWebAppName(),
        server.getUsername(),
        server.getPassword(),
        server.getProxyHostname(),
        server.getProxyPort());
  }

  private List<String> missingVariables(String... values) {
    Set<String> missing = new LinkedHashSet<>();
    for (String value : values) {
      for (String name : HopMetadataRules.variables(value)) {
        if (variables == null || variables.getVariable(name) == null) missing.add(name);
      }
    }
    return List.copyOf(missing);
  }

  /** Not even tried: a wrong password can lock an account. */
  private Map<String, Object> withoutVariables(
      String type, String name, int timeoutSeconds, List<String> missing) {
    return result(
        type,
        name,
        "failure",
        timeoutSeconds,
        Check.failed(
            "Nothing was contacted, because these variables have no value: "
                + String.join(", ", missing)
                + ".",
            "Define them where hop mcp starts, such as in an environment of the project (option -e)."
                + " Do not send their values here."),
        missing);
  }

  private static String bounded(String text) {
    String safe = SensitiveData.redactText(text == null ? "" : text.strip());
    return safe.length() <= 256 ? safe : safe.substring(0, 256);
  }

  private DatabaseMeta loadNative(String name) throws Exception {
    if (metadataProvider == null) {
      throw McpException.validation("METADATA_NOT_FOUND", "The metadata provider is unavailable.");
    }
    IHopMetadataSerializer<DatabaseMeta> serializer =
        metadataProvider.getSerializer(DatabaseMeta.class);
    if (serializer == null) {
      throw McpException.validation("METADATA_NOT_FOUND", "RDBMS metadata is unavailable.");
    }
    DatabaseMeta connection = serializer.load(name);
    if (connection == null) {
      throw McpException.validation(
          "METADATA_NOT_FOUND", "The RDBMS metadata object was not found.");
    }
    return connection;
  }

  private Map<String, Object> result(
      String type,
      String name,
      String status,
      int timeoutSeconds,
      Check check,
      List<String> missingVariables) {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("type", type);
    result.put("name", name);
    result.put("status", status);
    result.put("success", check.success());
    result.put("timeout_seconds", timeoutSeconds);
    result.put("message", sanitizeReport(check.message()));
    result.put("hint", check.hint());
    result.put("unresolved_variables", missingVariables);
    if (check.server() != null) result.put("server", check.server());
    result.put("redaction_applied", true);
    return result;
  }

  // Hop repeats each error and adds its stack trace, which would bury the reason.
  private static String withoutStackTrace(String report) {
    Set<String> lines = new LinkedHashSet<>();
    for (String line : report.split("\\R")) {
      String text = line.strip();
      if (!text.isEmpty() && !STACK_FRAME.matcher(text).matches()) lines.add(text);
    }
    return String.join("\n", lines);
  }

  private static String sanitizeReport(String message) {
    String safe = SensitiveData.redactText(message == null ? "" : withoutStackTrace(message));
    if (safe == null || safe.isBlank()) safe = "No diagnostic message was returned.";
    safe = URI_CREDENTIALS.matcher(safe).replaceAll("$1" + SensitiveData.REDACTED + "$2");
    return URI_SECRET_QUERY.matcher(safe).replaceAll("$1" + SensitiveData.REDACTED);
  }

  private void requireDeepCheck() {
    if (!allowDeepCheck) {
      throw new SecurityException(
          "Connection testing disabled. Restart with --allow-deep-check; it contacts external systems.");
    }
  }

  private static void requireName(String name) {
    if (name == null || name.isBlank()) throw new IllegalArgumentException("name is required");
    if (name.length() > MAX_NAME_LENGTH)
      throw new IllegalArgumentException("name exceeds " + MAX_NAME_LENGTH + " characters");
  }

  private static void validateTimeout(int timeoutSeconds) {
    if (timeoutSeconds < 1 || timeoutSeconds > MAX_TIMEOUT_SECONDS) {
      throw new IllegalArgumentException(
          "timeout_seconds must be between 1 and " + MAX_TIMEOUT_SECONDS);
    }
  }
}
