package io.github.michaaels.hop.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.execution.ExecutionInfoLocation;
import org.apache.hop.execution.remote.RemoteExecutionInfoLocation;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.metadata.api.IHopMetadataSerializer;
import org.apache.hop.pipeline.config.PipelineRunConfiguration;
import org.apache.hop.server.HopServerMeta;
import org.apache.hop.server.IRemoteCapableRunConfiguration;
import org.apache.hop.workflow.config.WorkflowRunConfiguration;

/**
 * What a Remote run configuration depends on, from the server to the audit of its runs. Hop sends
 * the metadata of this project with each run, so all of it has to exist here.
 *
 * @param auditReaders the locations of this project that read the audit that the server writes
 * @param blockers what keeps a run from starting
 * @param auditProblems what keeps its audit or its log from being read here
 */
record HopRemoteSetup(
    String server,
    HopServerMeta serverMeta,
    String serverRunConfiguration,
    String serverAuditLocation,
    boolean exportsResources,
    List<String> auditReaders,
    List<String> unresolvedVariables,
    List<String> blockers,
    List<String> auditProblems) {
  static final int MAX_READERS = 20;
  private static final int MAX_LOCATIONS = 200;

  static HopRemoteSetup of(
      String kind,
      IRemoteCapableRunConfiguration remote,
      IHopMetadataProvider metadataProvider,
      IVariables variables)
      throws Exception {
    List<String> blockers = new ArrayList<>();
    List<String> auditProblems = new ArrayList<>();
    Set<String> unresolved = new LinkedHashSet<>();
    String server = resolve(remote.getHopServerName(), variables, unresolved);
    String configuration = resolve(remote.getRunConfigurationName(), variables, unresolved);

    HopServerMeta serverMeta = null;
    if (server.isEmpty()) {
      blockers.add("The configuration names no Hop server: set hop_server.");
    } else {
      serverMeta = metadataProvider.getSerializer(HopServerMeta.class).load(server);
      if (serverMeta == null) {
        blockers.add("There is no server named '" + server + "' in this project.");
      } else {
        for (String value :
            new String[] {
              serverMeta.getHostname(),
              serverMeta.getPort(),
              serverMeta.getWebAppName(),
              serverMeta.getUsername(),
              serverMeta.getPassword()
            }) {
          resolve(value, variables, unresolved);
        }
      }
    }

    String audit = "";
    if (configuration.isEmpty()) {
      blockers.add("The configuration names none to use on the server: set run_config.");
    } else {
      Object engine;
      String location;
      if ("pipeline".equals(kind)) {
        PipelineRunConfiguration used =
            metadataProvider.getSerializer(PipelineRunConfiguration.class).load(configuration);
        engine = used == null ? null : used.getEngineRunConfiguration();
        location = used == null ? "" : used.getExecutionInfoLocationName();
      } else {
        WorkflowRunConfiguration used =
            metadataProvider.getSerializer(WorkflowRunConfiguration.class).load(configuration);
        engine = used == null ? null : used.getEngineRunConfiguration();
        location = used == null ? "" : used.getExecutionInfoLocationName();
      }
      if (engine == null) {
        blockers.add(
            "There is no "
                + kind
                + "-run-configuration named '"
                + configuration
                + "' in this project. The server uses it to run the "
                + kind
                + ".");
      } else if (engine instanceof IRemoteCapableRunConfiguration) {
        blockers.add(
            "'"
                + configuration
                + "' is also a Remote configuration; run_config has to name one"
                + " with the Local engine.");
      } else {
        audit = resolve(location, variables, new LinkedHashSet<>());
        if (audit.isEmpty()) {
          auditProblems.add(
              "'"
                  + configuration
                  + "' keeps no audit: set executionInfoLocationName to an"
                  + " execution-info-location.");
        }
      }
    }

    List<String> readers = new ArrayList<>();
    if (!audit.isEmpty() && !server.isEmpty()) {
      if (metadataProvider.getSerializer(ExecutionInfoLocation.class).load(audit) == null) {
        auditProblems.add(
            "There is no execution-info-location named '"
                + audit
                + "' in this project, so the server would keep no audit.");
      }
      readers = readers(server, audit, metadataProvider, variables);
      if (readers.isEmpty()) {
        auditProblems.add(
            "No execution-info-location of this project reads '"
                + audit
                + "' from '"
                + server
                + "': add one of type remote-location.");
      }
    }
    if (!unresolved.isEmpty()) {
      blockers.add("Variables without a value here: " + String.join(", ", unresolved) + ".");
    }
    return new HopRemoteSetup(
        server,
        serverMeta,
        configuration,
        audit,
        remote.isExportingResources(),
        readers,
        List.copyOf(unresolved),
        blockers,
        auditProblems);
  }

  Map<String, Object> toMap() {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("server", server);
    result.put("server_run_configuration", serverRunConfiguration);
    result.put("exports_resources", exportsResources);
    result.put("server_audit_location", serverAuditLocation);
    result.put("audit_readable_through", auditReaders);
    result.put("unresolved_variables", unresolvedVariables);
    result.put("can_run", blockers.isEmpty());
    result.put("can_read_audit", auditProblems.isEmpty());
    List<String> problems = new ArrayList<>(blockers);
    problems.addAll(auditProblems);
    result.put("problems", problems);
    return result;
  }

  private static List<String> readers(
      String server, String audit, IHopMetadataProvider metadataProvider, IVariables variables)
      throws Exception {
    List<String> readers = new ArrayList<>();
    IHopMetadataSerializer<ExecutionInfoLocation> locations =
        metadataProvider.getSerializer(ExecutionInfoLocation.class);
    for (String name :
        locations.listObjectNames().stream().sorted().limit(MAX_LOCATIONS).toList()) {
      ExecutionInfoLocation location;
      try {
        location = locations.load(name);
      } catch (Exception unreadable) {
        // Its plugin can be missing here; it is not one that reads a Hop server.
        continue;
      }
      if (location != null
          && location.getExecutionInfoLocation() instanceof RemoteExecutionInfoLocation remote
          && server.equals(variables.resolve(remote.getServerName()))
          && audit.equals(variables.resolve(remote.getLocationName()))) {
        readers.add(name);
        if (readers.size() == MAX_READERS) break;
      }
    }
    return readers;
  }

  private static String resolve(String value, IVariables variables, Set<String> unresolved) {
    if (value == null || value.isBlank()) return "";
    for (String name : HopMetadataRules.variables(value)) {
      if (variables.getVariable(name) == null) unresolved.add(name);
    }
    String resolved = variables.resolve(value);
    return resolved == null ? "" : resolved;
  }
}
