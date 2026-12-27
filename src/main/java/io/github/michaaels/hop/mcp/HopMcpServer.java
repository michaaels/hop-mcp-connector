package io.github.michaaels.hop.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.json.schema.jackson3.JacksonJsonSchemaValidatorSupplier;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpStatelessServerFeatures;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpStatelessServerTransport;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

final class HopMcpServer implements AutoCloseable {
  private static final String SERVER_INSTRUCTIONS =
      "Apache Hop project analysis with explicitly authorized local execution and native semantic mutation. Mutations use preview, SHA-256 preconditions, protected backups, atomic filesystem replacement when supported (with a safe replace fallback), native reload validation and rollback."
          + HopAuthoringGuidance.INSTRUCTIONS;

  private static final String METADATA_INSTRUCTIONS =
      " To run on a Hop server, define with hop_mutate_metadata: the server; an audit location that the server writes; a Local run configuration that uses that location; a Remote run configuration that names the server and the Local one; and a remote-location audit that reads the server's location from here. Write that audit location on the server too, with the server parameter. hop_resolve_configuration shows what is missing and hop_test_connection checks each piece. Give passwords only as variables such as ${DB_PASSWORD}, and tell the user which variables to define.";

  @FunctionalInterface
  interface SpecificationFactory {
    McpServer.SyncSpecification<?> create(
        McpJsonMapper mapper, InputStream input, OutputStream protocolOut);
  }

  @FunctionalInterface
  interface Handler {
    Map<String, Object> call(Map<String, Object> args) throws Exception;
  }

  private final TrackingInputStream input;
  private final McpSyncServer server;
  private final McpStatelessSyncServer httpServer;
  private final String transportName;
  private final HopMcpService service;
  private final java.util.function.BiFunction<McpTransportContext, String, AutoCloseable>
      toolActivity;
  private final List<McpServerFeatures.SyncToolSpecification> toolSpecifications =
      new java.util.ArrayList<>();

  HopMcpServer(HopMcpService service, InputStream in, OutputStream protocolOut) {
    this(
        service,
        in,
        protocolOut,
        (mapper, stdioIn, stdioOut) ->
            McpServer.sync(new StdioServerTransportProvider(mapper, stdioIn, stdioOut)));
  }

  static HopMcpServer withSpecificationFactory(
      HopMcpService service, SpecificationFactory specificationFactory) {
    return new HopMcpServer(service, null, null, specificationFactory);
  }

  static HopMcpServer withHttpTransport(
      HopMcpService service, McpStatelessServerTransport transport) {
    return new HopMcpServer(service, null, null, null, transport);
  }

  static HopMcpServer withHttpTransport(
      HopMcpService service,
      McpStatelessServerTransport transport,
      java.util.function.BiFunction<McpTransportContext, String, AutoCloseable> activity) {
    return new HopMcpServer(service, null, null, null, transport, activity);
  }

  private HopMcpServer(
      HopMcpService service,
      InputStream in,
      OutputStream protocolOut,
      SpecificationFactory specificationFactory) {
    this(service, in, protocolOut, specificationFactory, null);
  }

  private HopMcpServer(
      HopMcpService service,
      InputStream in,
      OutputStream protocolOut,
      SpecificationFactory specificationFactory,
      McpStatelessServerTransport httpTransport) {
    this(
        service, in, protocolOut, specificationFactory, httpTransport, (context, name) -> () -> {});
  }

  private HopMcpServer(
      HopMcpService service,
      InputStream in,
      OutputStream protocolOut,
      SpecificationFactory specificationFactory,
      McpStatelessServerTransport httpTransport,
      java.util.function.BiFunction<McpTransportContext, String, AutoCloseable> activity) {
    this.service = service;
    toolActivity = activity;
    input = in == null ? null : new TrackingInputStream(in);
    transportName = httpTransport == null ? "stdio" : "streamable_http";
    var mapper = new JacksonMcpJsonMapperSupplier().get();
    registerTools();
    var validator = new JacksonJsonSchemaValidatorSupplier().get();
    var capabilities = McpSchema.ServerCapabilities.builder().tools(false).build();
    if (httpTransport == null) {
      httpServer = null;
      server =
          specificationFactory
              .create(mapper, input, protocolOut)
              .jsonMapper(mapper)
              .jsonSchemaValidator(validator)
              .serverInfo("hop-mcp-connector", HopMcpVersion.current())
              .capabilities(capabilities)
              .instructions(instructions())
              .tools(toolSpecifications)
              .build();
    } else {
      server = null;
      // Project tools never use the stateful client exchange; retain their exact handlers/schemas.
      var httpTools =
          toolSpecifications.stream()
              .map(
                  tool ->
                      new McpStatelessServerFeatures.SyncToolSpecification(
                          tool.tool(), (context, request) -> callHttp(tool, context, request)))
              .toList();
      httpServer =
          McpServer.sync(httpTransport)
              .jsonMapper(mapper)
              .jsonSchemaValidator(validator)
              .serverInfo("hop-mcp-connector", HopMcpVersion.current())
              .capabilities(capabilities)
              .instructions(instructions())
              .immediateExecution(true)
              .tools(httpTools)
              .build();
    }
  }

  private String instructions() {
    return service.isToolEnabled("hop_mutate_metadata")
        ? SERVER_INSTRUCTIONS + METADATA_INSTRUCTIONS
        : SERVER_INSTRUCTIONS;
  }

  private void registerTools() {
    add(
        "hop_config",
        "Show MCP project root, limits and security mode.",
        schema(Map.of(), List.of()),
        a -> service.config(transportName));
    add(
        "hop_runtime_metrics",
        "Show bounded aggregate project-index and deep-check worker metrics without project content or secrets.",
        schema(Map.of(), List.of()),
        a -> service.runtimeMetrics());
    add(
        "hop_capabilities",
        "Describe the native semantic operation contract, safety guarantees, Hop compatibility and live-UI availability.",
        schema(Map.of(), List.of()),
        a -> service.capabilities());
    add(
        "hop_live_ui_status",
        "Show live-UI delivery and other MCP sessions' confirmed work on the same Web project. Check it before authoring.",
        schema(
            Map.of(
                "transaction_id",
                boundedString(
                    36, "Optional mutation transaction ID used to filter acknowledgements")),
            List.of()),
        a -> service.liveUiStatus(sDefault(a, "transaction_id", null)));
    add(
        "hop_plugins",
        "Inspect the Apache Hop plugin registry with optional filtering and pagination.",
        schema(
            Map.of(
                "type",
                boundedString(512, "Optional plugin type short name or fully qualified class name"),
                "query",
                boundedString(
                    256,
                    "Optional case-insensitive text in plugin IDs, name, description or category"),
                "offset",
                boundedInteger(0, 100_000, "Number of matching plugins to skip"),
                "limit",
                boundedInteger(1, 50, "Maximum plugins to return")),
            List.of()),
        a ->
            service.plugins(
                sDefault(a, "type", null),
                sDefault(a, "query", null),
                iDefault(a, "offset", 0),
                iDefault(a, "limit", 50)));
    add(
        "hop_metadata_types",
        "List native Apache Hop metadata types from the metadata plugin registry with pagination.",
        schema(
            Map.of(
                "offset",
                    boundedInteger(
                        0, ProjectFiles.MAX_SCAN_FILES, "Number of metadata types to skip"),
                "limit",
                    boundedInteger(
                        1,
                        HopMetadataService.MAX_METADATA_TYPES,
                        "Maximum metadata types to return")),
            List.of()),
        a -> service.metadataTypes(iDefault(a, "offset", 0), iDefault(a, "limit", 50)));
    add(
        "hop_metadata_list",
        "List named native Apache Hop metadata objects without loading sensitive values.",
        schema(
            Map.of(
                "type",
                    boundedString(HopMetadataService.MAX_METADATA_NAME_LENGTH, "Metadata type key"),
                "query",
                    boundedString(
                        HopMetadataService.MAX_METADATA_QUERY_LENGTH,
                        "Optional case-insensitive name filter"),
                "offset",
                    boundedInteger(
                        0, ProjectFiles.MAX_SCAN_FILES, "Number of metadata objects to skip"),
                "limit",
                    boundedInteger(
                        1,
                        HopMetadataService.MAX_METADATA_RESULTS,
                        "Maximum metadata objects to return")),
            List.of("type")),
        a ->
            service.metadataList(
                s(a, "type"),
                sDefault(a, "query", null),
                iDefault(a, "offset", 0),
                iDefault(a, "limit", 50)));
    add(
        "hop_metadata_get",
        "Read one native Apache Hop metadata object through a bounded, secret-redacted projection.",
        schema(
            Map.of(
                "type",
                    boundedString(HopMetadataService.MAX_METADATA_NAME_LENGTH, "Metadata type key"),
                "name",
                    boundedString(
                        HopMetadataService.MAX_METADATA_NAME_LENGTH, "Metadata object name")),
            List.of("type", "name")),
        a -> service.metadataGet(s(a, "type"), s(a, "name")));
    add(
        "hop_metadata_dependencies",
        "Find bounded project definitions and components that reference one native Apache Hop metadata object.",
        schema(
            Map.of(
                "type",
                    boundedString(HopMetadataService.MAX_METADATA_NAME_LENGTH, "Metadata type key"),
                "name",
                    boundedString(
                        HopMetadataService.MAX_METADATA_NAME_LENGTH, "Metadata object name"),
                "offset",
                    boundedInteger(
                        0, ProjectFiles.MAX_SCAN_FILES, "Number of dependent definitions to skip"),
                "limit",
                    boundedInteger(
                        1,
                        HopMetadataService.MAX_DEPENDENCY_RESULTS,
                        "Maximum dependencies to return")),
            List.of("type", "name")),
        a ->
            service.metadataDependencies(
                s(a, "type"), s(a, "name"), iDefault(a, "offset", 0), iDefault(a, "limit", 50)));
    add(
        "hop_metadata_schema",
        "Describe what can be set in a server, run configuration, audit location, data profile or database connection (rdbms), with the plugins to choose from and an example. Give plugin_id, such as Remote, remote-location or POSTGRESQL, to see its properties.",
        schema(
            Map.of(
                "type",
                enumStr(HopMetadataAuthoring.Type.keys().toArray(String[]::new)),
                "plugin_id",
                boundedString(
                    HopComponentAuthoring.MAX_PLUGIN_ID_LENGTH,
                    "Optional engine, location, sampler or database type")),
            List.of("type")),
        a -> service.metadataSchema(s(a, "type"), sDefault(a, "plugin_id", null)));
    add(
        "hop_mutate_metadata",
        "Preview, create or change one of the metadata objects that hop_metadata_schema describes. object holds only what changes, in the shape Hop stores. A password only takes a variable such as ${DB_PASSWORD}. To change an existing object, apply=true needs expected_sha256; undo with hop_rollback_mutation.",
        metadataMutationInputSchema(),
        a ->
            service.mutateMetadata(
                s(a, "type"),
                s(a, "name"),
                object(a.get("object"), "object"),
                sDefault(a, "expected_sha256", null),
                boolValue(a.get("apply")),
                sDefault(a, "server", null)));
    add(
        "hop_test_connection",
        "Test a database connection (rdbms), a Hop server or an audit location (execution-info-location) with a bounded timeout. A failure comes with a hint that says what to change. Requires --allow-deep-check and may contact an external system.",
        schema(
            Map.of(
                "type",
                enumStr(
                    HopConnectionService.DATABASE,
                    HopConnectionService.SERVER,
                    HopConnectionService.AUDIT),
                "name",
                boundedString(HopConnectionService.MAX_NAME_LENGTH, "Metadata object name"),
                "timeout_seconds",
                boundedInteger(
                    1,
                    HopConnectionService.MAX_TIMEOUT_SECONDS,
                    "Maximum native connection-test duration")),
            List.of("name")),
        a ->
            service.testConnection(
                sDefault(a, "type", "rdbms"),
                s(a, "name"),
                iDefault(a, "timeout_seconds", HopConnectionService.DEFAULT_TIMEOUT_SECONDS)));
    add(
        "hop_schema_compare",
        "Compare an expected schema with native metadata from an Apache Hop RDBMS table. Requires --allow-deep-check, may contact an external system, and never emits DDL.",
        schema(
            Map.of(
                "connection",
                boundedString(
                    HopSchemaCompareService.MAX_NAME_LENGTH, "RDBMS metadata object name"),
                "schema",
                boundedString(
                    HopSchemaCompareService.MAX_NAME_LENGTH, "Optional database schema name"),
                "table",
                boundedString(HopSchemaCompareService.MAX_NAME_LENGTH, "Database table name"),
                "expected",
                expectedSchema(),
                "timeout_seconds",
                boundedInteger(
                    1,
                    HopSchemaCompareService.MAX_TIMEOUT_SECONDS,
                    "Maximum native schema-inspection duration")),
            List.of("connection", "table", "expected")),
        a ->
            service.schemaCompare(
                s(a, "connection"),
                sDefault(a, "schema", ""),
                s(a, "table"),
                expectedFields(a.get("expected")),
                iDefault(a, "timeout_seconds", HopSchemaCompareService.DEFAULT_TIMEOUT_SECONDS)));
    add(
        "hop_definition_diff",
        "Compare two project-relative Apache Hop pipeline or workflow definitions semantically through native Hop objects; never performs a line-by-line XML diff or writes files.",
        schema(
            Map.of(
                "path_a",
                boundedString(
                    HopDefinitionDiffService.MAX_PATH_LENGTH,
                    "First project-relative .hpl or .hwf definition path"),
                "path_b",
                boundedString(
                    HopDefinitionDiffService.MAX_PATH_LENGTH,
                    "Second project-relative .hpl or .hwf definition path")),
            List.of("path_a", "path_b")),
        a -> service.definitionDiff(s(a, "path_a"), s(a, "path_b")));
    add(
        "hop_impact_analysis",
        "Build a bounded project-local impact graph from a table, metadata reference or definition path, combining dependencies, references, pipeline/workflow links and structural lineage.",
        schema(
            Map.of(
                "table",
                boundedString(
                    HopImpactAnalysisService.MAX_SELECTOR_LENGTH,
                    "Optional table or schema.table selector"),
                "metadata",
                boundedString(
                    HopImpactAnalysisService.MAX_SELECTOR_LENGTH,
                    "Optional metadata object reference selector"),
                "definition",
                boundedString(
                    HopImpactAnalysisService.MAX_PATH_LENGTH,
                    "Optional project-relative .hpl or .hwf definition selector"),
                "max_depth",
                boundedInteger(
                    1, HopImpactAnalysisService.MAX_DEPTH, "Maximum dependency traversal depth"),
                "max_edges",
                boundedInteger(
                    1, HopImpactAnalysisService.MAX_EDGES, "Maximum dependency and lineage edges"),
                "max_results",
                boundedInteger(
                    1, HopImpactAnalysisService.MAX_RESULTS, "Maximum impacted definitions")),
            List.of()),
        a ->
            service.impactAnalysis(
                sDefault(a, "table", null),
                sDefault(a, "metadata", null),
                sDefault(a, "definition", null),
                iDefault(a, "max_depth", 10),
                iDefault(a, "max_edges", 200),
                iDefault(a, "max_results", 100)));
    add(
        "hop_environment_diff",
        "Compare two project-relative Apache Hop definitions and their native run configurations, returning only bounded non-sensitive environment changes and unresolved variable names.",
        schema(
            Map.of(
                "path_a",
                boundedString(
                    HopEnvironmentDiffService.MAX_PATH_LENGTH,
                    "First project-relative .hpl or .hwf definition path"),
                "path_b",
                boundedString(
                    HopEnvironmentDiffService.MAX_PATH_LENGTH,
                    "Second project-relative .hpl or .hwf definition path"),
                "run_configuration_a",
                boundedString(
                    HopEnvironmentDiffService.MAX_NAME_LENGTH,
                    "Native run configuration for path_a, default local"),
                "run_configuration_b",
                boundedString(
                    HopEnvironmentDiffService.MAX_NAME_LENGTH,
                    "Native run configuration for path_b, default local"),
                "parameters_a",
                stringMapSchema(
                    "Optional bounded parameter values for path_a; sensitive values are redacted"),
                "parameters_b",
                stringMapSchema(
                    "Optional bounded parameter values for path_b; sensitive values are redacted")),
            List.of("path_a", "path_b")),
        a ->
            service.environmentDiff(
                s(a, "path_a"),
                s(a, "path_b"),
                sDefault(a, "run_configuration_a", "local"),
                sDefault(a, "run_configuration_b", "local"),
                stringMap(a.get("parameters_a"), "parameters_a"),
                stringMap(a.get("parameters_b"), "parameters_b")));
    add(
        "hop_resolve_configuration",
        "Resolve one native Apache Hop pipeline or workflow run configuration for a project-relative definition, expanding bounded parameters and variables without exposing secrets.",
        schema(
            Map.of(
                "path",
                    boundedString(
                        HopRunConfigurationService.MAX_PATH_LENGTH,
                        "Project-relative .hpl/.hwf definition path"),
                "run_configuration",
                    boundedString(
                        HopRunConfigurationService.MAX_NAME_LENGTH,
                        "Native run configuration name, default local"),
                "parameters",
                    stringMapSchema(
                        "Optional bounded parameter values; sensitive values are redacted")),
            List.of("path")),
        a ->
            service.resolveConfiguration(
                s(a, "path"),
                sDefault(a, "run_configuration", "local"),
                stringMap(a.get("parameters"), "parameters")));
    add(
        "hop_component_types",
        "List native Hop transforms or workflow actions available for semantic authoring.",
        schema(
            Map.of(
                "kind",
                enumStr("pipeline", "workflow"),
                "query",
                boundedString(
                    1024,
                    "Optional case-insensitive text in plugin IDs, name, description or category"),
                "offset",
                boundedInteger(0, 100_000, "Number of matching components to skip"),
                "limit",
                integer("Maximum components to return")),
            List.of("kind")),
        a ->
            service.componentTypes(
                s(a, "kind"),
                sDefault(a, "query", null),
                iDefault(a, "offset", 0),
                iDefault(a, "limit", 50)));
    add(
        "hop_component_schema",
        "Describe safe scalar properties that Hop can inject into a transform or workflow action.",
        schema(
            Map.of(
                "kind", enumStr("pipeline", "workflow"),
                "plugin_id",
                    boundedString(
                        HopComponentAuthoring.MAX_PLUGIN_ID_LENGTH,
                        "Native Hop transform/action plugin ID")),
            List.of("kind", "plugin_id")),
        a -> service.componentSchema(s(a, "kind"), s(a, "plugin_id")));
    add(
        "hop_catalog",
        "Catalog bounded project files with paths, kinds, sizes and SHA-256 fingerprints, without returning contents.",
        schema(
            Map.of(
                "glob",
                boundedString(
                    256,
                    "Optional case-insensitive glob, default **; at most 16 wildcard operators"),
                "offset",
                boundedInteger(0, ProjectFiles.MAX_SCAN_FILES, "Number of matching files to skip"),
                "limit",
                catalogLimit("Maximum files to return")),
            List.of()),
        a ->
            service.catalog(
                sDefault(a, "glob", "**"), iDefault(a, "offset", 0), iDefault(a, "limit", 100)));
    add(
        "hop_list_definitions",
        "List a bounded page of .hpl pipelines and .hwf workflows under the project root.",
        schema(
            Map.of(
                "offset",
                    boundedInteger(0, ProjectFiles.MAX_SCAN_FILES, "Number of definitions to skip"),
                "limit",
                    boundedInteger(
                        1, ProjectFiles.MAX_STRUCTURED_RESULTS, "Maximum definitions to return")),
            List.of()),
        a -> service.listDefinitions(iDefault(a, "offset", 0), iDefault(a, "limit", 50)));
    add(
        "hop_inspect",
        "Inspect a Hop pipeline/workflow structure, SQL tables and references.",
        schema(
            Map.of("path", boundedString(4096, "Project-relative .hpl/.hwf path")),
            List.of("path")),
        a -> service.inspect(s(a, "path")));
    add(
        "hop_context",
        "Build a consolidated safe context containing structure, validation and project-local dependencies.",
        schema(
            Map.of("path", boundedString(4096, "Project-relative .hpl/.hwf path")),
            List.of("path")),
        a -> service.context(s(a, "path")));
    add(
        "hop_component",
        "Inspect one transform/action; secret-looking fields are redacted.",
        schema(
            Map.of(
                "path", boundedString(4096, "Project-relative definition path"),
                "component", boundedString(1024, "Transform or action name")),
            List.of("path", "component")),
        a -> service.component(s(a, "path"), s(a, "component")));
    add(
        "hop_component_lineage",
        "Traverse Hop edges upstream or downstream.",
        schema(
            Map.of(
                "path",
                boundedString(4096, "Project-relative definition path"),
                "component",
                boundedString(1024, "Start component"),
                "direction",
                enumStr("upstream", "downstream"),
                "max_depth",
                boundedInteger(1, 50, "Maximum traversal depth, default 10"),
                "max_edges",
                boundedInteger(1, 500, "Maximum lineage edges to return, default 200")),
            List.of("path", "component")),
        a ->
            service.lineage(
                s(a, "path"),
                s(a, "component"),
                sDefault(a, "direction", "downstream"),
                iDefault(a, "max_depth", 10),
                iDefault(a, "max_edges", 200)));
    add(
        "hop_validate",
        service.isToolEnabled("hop_deep_check")
            ? "Run safe structural validation without field/database resolution. hop_deep_check finds a field that does not exist."
            : "Run safe structural validation without field/database resolution.",
        schema(
            Map.of("path", boundedString(4096, "Project-relative definition path")),
            List.of("path")),
        a -> service.validate(s(a, "path")));
    add(
        "hop_deep_check",
        "Run Apache Hop's native checker. It can run scripts and Java code in the definition or its nested pipelines and access external systems, so it requires both --allow-deep-check and --allow-execution. Use hop_validate for a check that runs nothing.",
        schema(
            Map.of("path", boundedString(4096, "Project-relative definition path")),
            List.of("path")),
        a -> service.deepCheck(s(a, "path")));
    add(
        "hop_test_definition",
        "Run a gated validate/check/execute cycle and return normalized diagnostics plus advisory semantic correction candidates. Never applies changes.",
        schema(
            Map.of(
                "path",
                boundedString(4096, "Project-relative .hpl/.hwf path"),
                "deep_check",
                bool("Run the opt-in native Hop checker, default false"),
                "execute",
                bool("Execute only after requested validation phases pass, default false"),
                "run_configuration",
                boundedString(256, runConfigurationHelp()),
                "parameters",
                stringMapSchema("Optional named parameter values"),
                "timeout_seconds",
                executionTimeout("Maximum execution time in seconds, default 120")),
            List.of("path")),
        a ->
            service.testDefinition(
                s(a, "path"),
                boolDefault(a, "deep_check", false),
                boolDefault(a, "execute", false),
                sDefault(a, "run_configuration", "local"),
                stringMap(a.get("parameters"), "parameters"),
                iDefault(a, "timeout_seconds", 120)));
    add(
        "hop_read_text",
        "Read one bounded UTF-8 chunk of a project file, confined to the project root.",
        schema(
            Map.of(
                "path", boundedString(4096, "Project-relative path"),
                "offset",
                    boundedInteger(
                        0,
                        ProjectFiles.MAX_REDACTED_FILE_BYTES,
                        "UTF-8 byte offset into the redacted view, default 0"),
                "max_bytes",
                    boundedInteger(
                        4,
                        ProjectFiles.MAX_TEXT_RESPONSE_BYTES,
                        "Maximum chunk bytes, default 65536")),
            List.of("path")),
        a ->
            service.readText(
                s(a, "path"),
                iDefault(a, "offset", 0),
                iDefault(a, "max_bytes", ProjectFiles.DEFAULT_TEXT_RESPONSE_BYTES)));
    add(
        "hop_search",
        "Search text within the project with bounded scans and paginated results.",
        schema(
            Map.of(
                "query", boundedString(256, "Case-insensitive text"),
                "glob",
                    boundedString(256, "Optional glob, default **; at most 16 wildcard operators"),
                "offset",
                    boundedInteger(
                        0, ProjectFiles.MAX_SCAN_FILES, "Number of matching lines to skip"),
                "limit",
                    boundedInteger(
                        1, ProjectFiles.MAX_STRUCTURED_RESULTS, "Maximum matches to return")),
            List.of("query")),
        a ->
            service.search(
                s(a, "query"),
                sDefault(a, "glob", "**"),
                iDefault(a, "offset", 0),
                iDefault(a, "limit", 50)));
    add(
        "hop_find_table",
        "Find SQL table references across Hop definitions with bounded pagination.",
        schema(
            Map.of(
                "table", boundedString(512, "Table name or substring"),
                "offset",
                    boundedInteger(0, ProjectFiles.MAX_SCAN_FILES, "Number of matches to skip"),
                "limit",
                    boundedInteger(
                        1, ProjectFiles.MAX_STRUCTURED_RESULTS, "Maximum matches to return")),
            List.of("table")),
        a -> service.findTable(s(a, "table"), iDefault(a, "offset", 0), iDefault(a, "limit", 50)));
    add(
        "hop_dependencies",
        "Extract referenced .hpl/.hwf definitions and resolve those inside project root.",
        schema(
            Map.of("path", boundedString(4096, "Project-relative definition path")),
            List.of("path")),
        a -> service.dependencies(s(a, "path")));
    add(
        "hop_execute",
        service.usesHopServers()
            ? "Execute one pipeline/workflow with a bounded timeout, here or, with a Remote run configuration, on its Hop server. A remote result names its audit record; read the complete log with hop_execution_log. When the server stops answering for a minute, the result has an operation_id: the run goes on, and hop_execution_status follows it."
            : "Execute one local pipeline/workflow with a bounded timeout. Disabled unless started with --allow-execution.",
        schema(
            Map.of(
                "path",
                boundedString(4096, "Project-relative .hpl/.hwf path"),
                "run_configuration",
                boundedString(256, runConfigurationHelp()),
                "parameters",
                stringMapSchema("Optional named parameter values"),
                "timeout_seconds",
                executionTimeout("Maximum execution time in seconds, default 120"),
                "log_level",
                enumStr(HopMcpService.LOG_LEVELS.toArray(String[]::new))),
            List.of("path")),
        a ->
            service.execute(
                s(a, "path"),
                sDefault(a, "run_configuration", "local"),
                stringMap(a.get("parameters"), "parameters"),
                iDefault(a, "timeout_seconds", 120),
                sDefault(a, "log_level", null)));
    add(
        "hop_start_execution",
        service.usesHopServers()
            ? "Start a bounded pipeline/workflow execution asynchronously, here or on the Hop server of a Remote run configuration. It ends with this session."
            : "Start a bounded local pipeline/workflow execution asynchronously.",
        schema(
            Map.of(
                "path",
                boundedString(4096, "Project-relative .hpl/.hwf path"),
                "run_configuration",
                boundedString(256, runConfigurationHelp()),
                "parameters",
                stringMapSchema("Optional named parameter values"),
                "timeout_seconds",
                executionTimeout("Maximum execution time in seconds, default 120"),
                "log_level",
                enumStr(HopMcpService.LOG_LEVELS.toArray(String[]::new))),
            List.of("path")),
        a ->
            service.startExecution(
                s(a, "path"),
                sDefault(a, "run_configuration", "local"),
                stringMap(a.get("parameters"), "parameters"),
                iDefault(a, "timeout_seconds", 120),
                sDefault(a, "log_level", null)));
    add(
        "hop_execution_status",
        "Get the state and result of an asynchronous execution. server_silent_seconds says for how"
            + " long the Hop server of a run does not answer; the run is followed until it does.",
        schema(
            Map.of("operation_id", boundedString(64, "Execution operation ID")),
            List.of("operation_id")),
        a -> service.executionStatus(s(a, "operation_id")));
    add(
        "hop_execution_history",
        "Read bounded execution history from a configured native Apache Hop Execution Information Location: top-level runs, newest first. A run launched from another Hop, for example with a remote run configuration, has the parent_id of a launcher that this location did not record. Requires --allow-execution because the location may be external.",
        schema(
            Map.of(
                "location",
                boundedString(
                    HopExecutionRepository.MAX_LOCATION_LENGTH,
                    "Native Execution Information Location metadata name"),
                "path",
                boundedString(
                    HopExecutionRepository.MAX_FILTER_LENGTH,
                    "Optional case-insensitive definition path or name filter"),
                "status",
                enumStr(
                    "running",
                    "finished",
                    "failed",
                    "stopped",
                    "unknown",
                    "unavailable",
                    "RUNNING",
                    "FINISHED",
                    "FAILED",
                    "STOPPED",
                    "UNKNOWN",
                    "UNAVAILABLE"),
                "from_epoch_ms",
                boundedInteger(0, Long.MAX_VALUE, "Optional inclusive execution start lower bound"),
                "to_epoch_ms",
                boundedInteger(0, Long.MAX_VALUE, "Optional inclusive execution start upper bound"),
                "offset",
                boundedInteger(
                    0, HopExecutionRepository.MAX_HISTORY_SCAN, "Number of executions to skip"),
                "limit",
                boundedInteger(
                    1, HopExecutionRepository.MAX_HISTORY_RESULTS, "Maximum executions to return")),
            List.of("location")),
        a ->
            service.executionHistory(
                s(a, "location"),
                sDefault(a, "path", null),
                sDefault(a, "status", null),
                longDefault(a, "from_epoch_ms"),
                longDefault(a, "to_epoch_ms"),
                iDefault(a, "offset", 0),
                iDefault(a, "limit", 50)));
    add(
        "hop_execution_detail",
        "Read one execution and its bounded native state. Read its log with hop_execution_log when logging_available is true.",
        schema(
            Map.of(
                "location",
                boundedString(
                    HopExecutionRepository.MAX_LOCATION_LENGTH,
                    "Native Execution Information Location metadata name"),
                "execution_id",
                boundedString(256, "Native Hop execution ID")),
            List.of("location", "execution_id")),
        a -> service.executionDetail(s(a, "location"), s(a, "execution_id")));
    add(
        "hop_execution_log",
        "Read the log stored with one execution, redacted, also when it ran on a Hop server. Without offset it returns the end of the log; follow next_offset to read on.",
        schema(
            Map.of(
                "location",
                boundedString(
                    HopExecutionRepository.MAX_LOCATION_LENGTH,
                    "Native Execution Information Location metadata name"),
                "execution_id",
                boundedString(256, "Native Hop execution ID"),
                "offset",
                boundedInteger(
                    0,
                    ProjectFiles.MAX_REDACTED_FILE_BYTES,
                    "UTF-8 byte offset into the redacted log; 0 is its start"),
                "max_bytes",
                boundedInteger(
                    4,
                    HopExecutionRepository.MAX_LOG_CHUNK_BYTES,
                    "Maximum chunk bytes, default 16384")),
            List.of("location", "execution_id")),
        a ->
            service.executionLog(
                s(a, "location"),
                s(a, "execution_id"),
                longDefault(a, "offset"),
                iDefault(a, "max_bytes", HopExecutionRepository.DEFAULT_LOG_CHUNK_BYTES)));
    add(
        "hop_execution_children",
        "Traverse a bounded native Hop execution tree by parent-child execution IDs.",
        schema(
            Map.of(
                "location",
                boundedString(
                    HopExecutionRepository.MAX_LOCATION_LENGTH,
                    "Native Execution Information Location metadata name"),
                "execution_id",
                boundedString(256, "Root native Hop execution ID"),
                "max_depth",
                boundedInteger(
                    1, HopExecutionRepository.MAX_CHILDREN_DEPTH, "Maximum child traversal depth"),
                "max_nodes",
                boundedInteger(
                    1,
                    HopExecutionRepository.MAX_CHILDREN_NODES,
                    "Maximum child executions to return")),
            List.of("location", "execution_id")),
        a ->
            service.executionChildren(
                s(a, "location"),
                s(a, "execution_id"),
                iDefault(a, "max_depth", 10),
                iDefault(a, "max_nodes", 100)));
    add(
        "hop_execution_metrics",
        "Read component metrics persisted by a native Hop Execution Information Location. No synthetic CPU/RAM metrics are added.",
        schema(
            Map.of(
                "location",
                boundedString(
                    HopExecutionRepository.MAX_LOCATION_LENGTH,
                    "Native Execution Information Location metadata name"),
                "execution_id",
                boundedString(256, "Native Hop execution ID")),
            List.of("location", "execution_id")),
        a -> service.executionMetrics(s(a, "location"), s(a, "execution_id")));
    add(
        "hop_diagnose_execution",
        "Aggregate bounded execution status, redacted logs, native component metrics, definition metadata, connections, parameters, run configuration and previous executions into facts, explicitly unverified possible causes and non-mutating recommendations. Requires --allow-execution.",
        schema(
            Map.of(
                "location",
                boundedString(
                    HopDiagnosisService.MAX_LOCATION_LENGTH,
                    "Native Execution Information Location metadata name"),
                "execution_id",
                boundedString(
                    HopDiagnosisService.MAX_EXECUTION_ID_LENGTH, "Native Hop execution ID"),
                "channel_id",
                boundedString(
                    HopDiagnosisService.MAX_CHANNEL_ID_LENGTH, "Optional execution log channel ID"),
                "include_general",
                bool("Include general log messages, default true"),
                "from",
                logCursor("First log cursor; without it, the page ends at to"),
                "to",
                logCursor(
                    "Last log cursor, default the latest; the from of a page reads the one before"),
                "max_previous",
                boundedInteger(
                    1,
                    HopDiagnosisService.MAX_PREVIOUS_EXECUTIONS,
                    "Maximum previous executions to compare")),
            List.of("location", "execution_id")),
        a ->
            service.diagnoseExecution(
                s(a, "location"),
                s(a, "execution_id"),
                sDefault(a, "channel_id", null),
                boolDefault(a, "include_general", true),
                iDefault(a, "from", -1),
                iDefault(a, "to", 0),
                iDefault(a, "max_previous", 10)));
    add(
        "hop_data_profile",
        "Read the sample rows of a transform already stored by a native Hop Execution Information Location: statistics of those rows and, in measures, what Hop's data profiling sampler measured over every row. stored_fields names the fields that the transform has; without them, the run needed a data profile in its run configuration. This tool never executes a pipeline or scans an arbitrary source.",
        schema(
            Map.of(
                "location",
                boundedString(
                    HopExecutionRepository.MAX_LOCATION_LENGTH,
                    "Native Execution Information Location metadata name"),
                "execution_id",
                boundedString(256, "Native Hop execution ID"),
                "transform",
                boundedString(HopExecutionRepository.MAX_FILTER_LENGTH, "Native transform name"),
                "fields",
                stringArray(HopExecutionRepository.MAX_PROFILE_FIELDS)),
            List.of("location", "execution_id", "transform", "fields")),
        a ->
            service.dataProfile(
                s(a, "location"),
                s(a, "execution_id"),
                s(a, "transform"),
                strings(a.get("fields"), "fields")));
    add(
        "hop_stop_execution",
        "Request cancellation of an asynchronous execution. A run on a Hop server stays in stopping"
            + " until the server gets the stop, also when the network to it is cut.",
        schema(
            Map.of("operation_id", boundedString(64, "Execution operation ID")),
            List.of("operation_id")),
        a -> service.stopExecution(s(a, "operation_id")));
    add(
        "hop_logs",
        "Read a bounded page of redacted events from the logging buffer of this process: the last ones, or from a cursor on. channel_id selects an execution with everything it started. For the log of a finished or remote execution use hop_execution_log.",
        schema(
            Map.of(
                "channel_id",
                boundedString(256, "Optional execution log channel ID"),
                "include_general",
                bool("Include general log messages, default true"),
                "from",
                logCursor("First log cursor; without it, the page ends at to"),
                "to",
                logCursor(
                    "Last log cursor, default the latest; the from of a page reads the one before")),
            List.of()),
        a ->
            service.logs(
                sDefault(a, "channel_id", null),
                boolDefault(a, "include_general", true),
                iDefault(a, "from", -1),
                iDefault(a, "to", 0)));
    add(
        "hop_prepare_correction_plan",
        "Preview an immutable correction plan. presentation=guided queues an asynchronous read-only draft in Desktop; instant skips animation. previous_plan_id appends a block without writing the definition.",
        schema(
            Map.of(
                "path",
                boundedString(4096, "Project-relative .hpl/.hwf path"),
                "kind",
                enumStr("pipeline", "workflow"),
                "operations",
                operationsSchema(),
                "presentation",
                enumStr("guided", "instant", "result_only"),
                "previous_plan_id",
                boundedString(
                    36,
                    "Previous prepared plan ID; append operations to a new immutable revision")),
            List.of("path", "operations")),
        a ->
            service.prepareCorrectionPlan(
                s(a, "path"),
                sDefault(a, "kind", null),
                operations(a.get("operations")),
                sDefault(a, "presentation", null),
                sDefault(a, "previous_plan_id", null)));
    add(
        "hop_apply_correction_plan",
        "Apply one prepared correction plan through the transactional native mutator. Requires --allow-mutation and the plan SHA-256.",
        schema(
            Map.of(
                "plan_id",
                boundedString(36, "Session correction plan ID"),
                "plan_sha256",
                boundedString(64, "SHA-256 returned when the plan was prepared"),
                "presentation",
                enumStr("guided", "instant", "result_only"),
                "show_result",
                bool("In Result Only, set false for auxiliary flows and true for the main flow")),
            List.of("plan_id", "plan_sha256")),
        a ->
            service.applyCorrectionPlan(
                s(a, "plan_id"),
                s(a, "plan_sha256"),
                sDefault(a, "presentation", null),
                !Boolean.FALSE.equals(a.get("show_result"))));
    add(
        "hop_correction_plan_status",
        "Inspect a retained correction plan; cancel=true cancels an unapplied draft and prevents its application.",
        schema(
            Map.of(
                "plan_id",
                boundedString(36, "Session correction plan ID"),
                "cancel",
                bool("Cancel a prepared draft; default false")),
            List.of("plan_id")),
        a -> service.correctionPlanStatus(s(a, "plan_id"), boolDefault(a, "cancel", false)));
    add(
        "hop_mutate_definition",
        "Preview or apply transactional native semantic changes to a pipeline/workflow. Call hop_capabilities for the supported operation contract. Existing files require expected_sha256 when apply=true.",
        schema(
            Map.of(
                "path",
                boundedString(4096, "Project-relative .hpl/.hwf path"),
                "kind",
                enumStr("pipeline", "workflow"),
                "operations",
                operationsSchema(),
                "expected_sha256",
                boundedString(
                    64, "Current SHA-256; required to apply changes to an existing definition"),
                "apply",
                bool("Apply the mutation; default false")),
            List.of("path", "operations")),
        a ->
            service.mutateDefinition(
                s(a, "path"),
                sDefault(a, "kind", null),
                operations(a.get("operations")),
                sDefault(a, "expected_sha256", null),
                boolValue(a.get("apply"))));
    add(
        "hop_rollback_mutation",
        "Rollback an applied native mutation of a definition or metadata object in this MCP session. The current SHA-256 of its file is required.",
        schema(
            Map.of(
                "transaction_id",
                boundedString(36, "Mutation transaction ID"),
                "expected_sha256",
                boundedString(64, "Current SHA-256 of the file: new_sha256 of the mutation")),
            List.of("transaction_id", "expected_sha256")),
        a -> service.rollbackMutation(s(a, "transaction_id"), s(a, "expected_sha256")));
    add(
        "hop_web_request",
        "Read a configured Hop status, pipelineStatus or workflowStatus endpoint with GET or HEAD. Disabled unless started with --allow-web-api; other endpoints are denied, paths remain inside the configured base URL and sensitive response data is redacted.",
        schema(
            Map.of(
                "method",
                enumStr("GET", "HEAD"),
                "path",
                boundedString(2048, "Relative REST path, optionally including a query string"),
                "headers",
                headersSchema()),
            List.of("path")),
        a ->
            service.webRequest(
                sDefault(a, "method", "GET"), s(a, "path"), headers(a.get("headers"))));
  }

  private McpSchema.CallToolResult callHttp(
      McpServerFeatures.SyncToolSpecification tool,
      McpTransportContext context,
      McpSchema.CallToolRequest request) {
    try (var activity = toolActivity.apply(context, request.name())) {
      return tool.callHandler().apply(null, request);
    } catch (Exception failure) {
      return toolFailure(failure);
    }
  }

  private McpSchema.CallToolResult toolFailure(Exception failure) {
    var error = service.errorPayload(failure);
    return McpSchema.CallToolResult.builder()
        .content(List.of(new McpSchema.TextContent(JsonUtil.toJson(error))))
        .structuredContent(error)
        .isError(true)
        .build();
  }

  void awaitEof() throws InterruptedException {
    input.awaitEof();
  }

  private void add(String name, String description, Map<String, Object> schema, Handler handler) {
    if (!service.isToolEnabled(name)) return;
    var toolBuilder =
        McpSchema.Tool.builder(name, schema)
            .description(description)
            .annotations(annotations(name));
    Map<String, Object> outputSchema = outputSchemaFor(name);
    if (outputSchema != null) toolBuilder.outputSchema(outputSchema);
    var tool = toolBuilder.build();
    var spec =
        McpServerFeatures.SyncToolSpecification.builder()
            .tool(tool)
            .callHandler(
                (exchange, request) -> {
                  try {
                    Map<String, Object> args =
                        request.arguments() == null ? Map.of() : request.arguments();
                    Map<String, Object> data = handler.call(args);
                    // These redact their own content; the metadata schema holds no project data.
                    if (!name.equals("hop_read_text")
                        && !name.equals("hop_web_request")
                        && !name.equals("hop_execution_log")
                        && !name.equals("hop_metadata_schema")) {
                      data = SensitiveData.redactMap(data);
                    }
                    boolean responseTooLarge = false;
                    String json = JsonUtil.toJson(data);
                    String responseJson =
                        JsonUtil.toJson(
                            Map.of(
                                "content",
                                List.of(Map.of("type", "text", "text", json)),
                                "structuredContent",
                                data));
                    if (responseJson.getBytes(StandardCharsets.UTF_8).length + 128
                        > ProjectFiles.MAX_RESPONSE_BYTES) {
                      data =
                          Map.of(
                              "code",
                              "RESPONSE_TOO_LARGE",
                              "category",
                              "VALIDATION",
                              "message",
                              "Tool response exceeded the server response budget. Request a smaller page or narrower result set.",
                              "retryable",
                              true);
                      json = JsonUtil.toJson(data);
                      responseTooLarge = true;
                    }
                    return McpSchema.CallToolResult.builder()
                        .content(List.of(new McpSchema.TextContent(json)))
                        .structuredContent(data)
                        .isError(responseTooLarge)
                        .build();
                  } catch (Exception e) {
                    return toolFailure(e);
                  }
                })
            .build();
    toolSpecifications.add(spec);
  }

  private String runConfigurationHelp() {
    return service.usesHopServers()
        ? "Run configuration name with the Local or Remote engine, default local"
        : "Local run configuration name, default local";
  }

  private McpSchema.ToolAnnotations annotations(String name) {
    boolean readOnly = true;
    boolean destructive = false;
    boolean idempotent = true;
    boolean openWorld = false;
    switch (name) {
      case "hop_test_connection", "hop_schema_compare" -> openWorld = true;
      case "hop_deep_check", "hop_execute", "hop_start_execution", "hop_test_definition" -> {
        readOnly = false;
        destructive = true;
        idempotent = false;
        openWorld = true;
      }
      case "hop_stop_execution" -> {
        readOnly = false;
        destructive = true;
        openWorld = true;
      }
      case "hop_prepare_correction_plan", "hop_correction_plan_status" -> {
        readOnly = false;
        idempotent = false;
      }
      case "hop_apply_correction_plan",
          "hop_mutate_definition",
          "hop_mutate_metadata",
          "hop_rollback_mutation" -> {
        readOnly = false;
        destructive = true;
        idempotent = false;
      }
      case "hop_web_request" -> openWorld = true;
      default -> {
        // Local inspection tools do not change project state or contact external systems.
      }
    }
    // With Hop servers allowed, these can change one of them, and not only the project.
    if (name.equals("hop_mutate_metadata") || name.equals("hop_rollback_mutation")) {
      openWorld = service.usesHopServers();
    }
    return McpSchema.ToolAnnotations.builder()
        .readOnlyHint(readOnly)
        .destructiveHint(destructive)
        .idempotentHint(idempotent)
        .openWorldHint(openWorld)
        .build();
  }

  static Map<String, Object> outputSchemaFor(String name) {
    Map<String, Object> result =
        switch (name) {
          case "hop_config" -> configOutputSchema();
          case "hop_runtime_metrics" -> runtimeMetricsOutputSchema();
          case "hop_capabilities" -> capabilitiesOutputSchema();
          case "hop_live_ui_status" -> liveUiStatusOutputSchema();
          case "hop_context" -> contextOutputSchema();
          case "hop_validate" -> validationOutputSchema();
          case "hop_inspect" -> inspectOutputSchema();
          case "hop_catalog" -> catalogOutputSchema();
          case "hop_list_definitions" -> definitionsOutputSchema();
          case "hop_read_text" -> readTextOutputSchema();
          case "hop_search" -> searchOutputSchema();
          case "hop_find_table" -> findTableOutputSchema();
          case "hop_dependencies" -> dependenciesOutputSchema();
          case "hop_component" -> componentOutputSchema();
          case "hop_component_lineage" -> lineageOutputSchema();
          case "hop_plugins" -> pluginsOutputSchema();
          case "hop_metadata_types" -> metadataTypesOutputSchema();
          case "hop_metadata_list" -> metadataListOutputSchema();
          case "hop_metadata_get" -> metadataGetOutputSchema();
          case "hop_metadata_dependencies" -> metadataDependenciesOutputSchema();
          case "hop_metadata_schema" -> metadataSchemaOutputSchema();
          case "hop_mutate_metadata" -> metadataMutationOutputSchema();
          case "hop_test_connection" -> connectionTestOutputSchema();
          case "hop_schema_compare" -> schemaCompareOutputSchema();
          case "hop_definition_diff" -> definitionDiffOutputSchema();
          case "hop_impact_analysis" -> impactAnalysisOutputSchema();
          case "hop_environment_diff" -> environmentDiffOutputSchema();
          case "hop_resolve_configuration" -> runConfigurationOutputSchema();
          case "hop_component_types" -> componentTypesOutputSchema();
          case "hop_component_schema" -> componentSchemaOutputSchema();
          case "hop_execute" -> executionOutputSchema();
          case "hop_start_execution", "hop_stop_execution" -> executionStatusOutputSchema();
          case "hop_execution_status" -> executionStatusOutputSchema();
          case "hop_execution_history" -> executionHistoryOutputSchema();
          case "hop_execution_detail" -> executionDetailOutputSchema();
          case "hop_execution_log" -> executionLogOutputSchema();
          case "hop_execution_children" -> executionChildrenOutputSchema();
          case "hop_execution_metrics" -> executionMetricsOutputSchema();
          case "hop_diagnose_execution" -> diagnosisOutputSchema();
          case "hop_data_profile" -> dataProfileOutputSchema();
          case "hop_deep_check" -> deepCheckOutputSchema();
          case "hop_test_definition" -> testDefinitionOutputSchema();
          case "hop_logs" -> logsOutputSchema();
          case "hop_web_request" -> webRequestOutputSchema();
          case "hop_mutate_definition" -> mutationOutputSchema();
          case "hop_prepare_correction_plan" -> correctionPlanOutputSchema();
          case "hop_apply_correction_plan" -> correctionPlanApplyOutputSchema();
          case "hop_correction_plan_status" -> correctionPlanStatusOutputSchema();
          case "hop_rollback_mutation" -> rollbackOutputSchema();
          default -> null;
        };
    return result == null ? null : errorAwareOutputSchema(result);
  }

  private static Map<String, Object> configOutputSchema() {
    Map<String, Object> readBytesSchema =
        boundedInteger(0, ProjectFiles.MAX_READ_BYTES, "Maximum project-file read size");
    return schema(
        fields(
            "version", boundedString(64, "Connector version"),
            "project_root", boundedString(4096, "Canonical configured project root"),
            "project_name", boundedString(200, "Project bound to this Hop Web session"),
            "transport", enumStr("stdio", "streamable_http"),
            "presentation_default", enumStr("guided", "instant", "result_only"),
            "read_only",
                bool("Whether mutation, execution, deep checks and web requests are all disabled"),
            "definition_write_enabled", bool("Whether native definition writes are enabled"),
            "allow_deep_check", bool("Whether native deep checks are authorized"),
            "allow_execution", bool("Whether local execution is authorized"),
            "allow_mutation", bool("Whether semantic mutation is authorized"),
            "allow_metadata_mutation",
                bool("Whether server, run, audit and connection metadata can be changed"),
            "allow_remote_execution", bool("Whether the project's Hop servers can be used"),
            "allow_web_api", bool("Whether Hop Web requests are authorized"),
            "web_api_configured", bool("Whether a Hop Web base URL is configured"),
            "web_api_base", boundedString(2048, "Configured Hop Web base URL"),
            "max_read_bytes", readBytesSchema,
            "max_scan_files", nonNegativeInteger("Maximum returned files in one project scan"),
            "max_regular_files_examined",
                nonNegativeInteger("Maximum regular files examined during one project scan")),
        List.of(
            "version",
            "project_root",
            "transport",
            "read_only",
            "definition_write_enabled",
            "allow_deep_check",
            "allow_execution",
            "allow_mutation",
            "allow_metadata_mutation",
            "allow_remote_execution",
            "allow_web_api",
            "web_api_configured",
            "web_api_base",
            "max_read_bytes",
            "max_scan_files",
            "max_regular_files_examined"));
  }

  private static Map<String, Object> runtimeMetricsOutputSchema() {
    Map<String, Object> lastRefresh =
        schema(
            fields(
                "total_ms", nonNegativeInteger("Duration of the last index refresh"),
                "scan_ms", nonNegativeInteger("Filesystem scan duration of the last refresh"),
                "regular_files_examined",
                    boundedInteger(
                        0,
                        ProjectFiles.MAX_REGULAR_FILES_EXAMINED,
                        "Regular files examined by the last refresh"),
                "definitions_found",
                    boundedInteger(
                        0, ProjectFiles.MAX_SCAN_FILES, "Hop definitions returned by the scan"),
                "bytes_read",
                    boundedInteger(
                        0, ProjectFiles.MAX_TOTAL_SCAN_BYTES, "Source bytes read by the refresh"),
                "cache_hits",
                    boundedInteger(0, ProjectFiles.MAX_SCAN_FILES, "Unchanged definitions reused"),
                "cache_misses",
                    boundedInteger(
                        0, ProjectFiles.MAX_SCAN_FILES, "Definitions that needed parsing"),
                "truncated", bool("Whether the last refresh encountered a bound or read failure")),
            List.of(
                "total_ms",
                "scan_ms",
                "regular_files_examined",
                "definitions_found",
                "bytes_read",
                "cache_hits",
                "cache_misses",
                "truncated"));
    Map<String, Object> projectIndex =
        schema(
            fields(
                "generation", nonNegativeInteger("Current project-index invalidation generation"),
                "entries",
                    boundedInteger(0, ProjectFiles.MAX_SCAN_FILES, "Definitions in the index"),
                "source_bytes_indexed",
                    boundedInteger(
                        0,
                        ProjectFiles.MAX_TOTAL_SCAN_BYTES,
                        "Source bytes represented by the index"),
                "metadata_references", nonNegativeInteger("Typed metadata references in the index"),
                "table_references", nonNegativeInteger("Table references in the index"),
                "definition_references", nonNegativeInteger("Definition references in the index"),
                "refreshes", nonNegativeInteger("Refresh attempts since server start"),
                "last_refresh", lastRefresh),
            List.of(
                "generation",
                "entries",
                "source_bytes_indexed",
                "metadata_references",
                "table_references",
                "definition_references",
                "refreshes",
                "last_refresh"));
    Map<String, Object> deepChecks =
        schema(
            fields(
                "active", boundedInteger(0, 1, "Active deep checks"),
                "queued",
                    boundedInteger(0, HopDeepCheckExecutor.MAX_QUEUED_CHECKS, "Queued deep checks"),
                "completed", nonNegativeInteger("Deep checks whose work ended"),
                "timeouts", nonNegativeInteger("Deep checks that reached their deadline"),
                "cancelled", nonNegativeInteger("Deep checks whose futures were cancelled"),
                "rejected", nonNegativeInteger("Deep checks rejected by the bounded queue"),
                "submitted", nonNegativeInteger("Deep checks accepted by the worker"),
                "health", enumStr("HEALTHY", "DEGRADED")),
            List.of(
                "active",
                "queued",
                "completed",
                "timeouts",
                "cancelled",
                "rejected",
                "submitted",
                "health"));
    return toolOutputSchema(
        fields(
            "project_index", projectIndex,
            "deep_checks", deepChecks,
            "redaction_applied", bool("Whether output was passed through secret redaction")),
        List.of("project_index", "deep_checks", "redaction_applied"));
  }

  private static Map<String, Object> definitionsOutputSchema() {
    Map<String, Object> definition =
        schema(
            fields(
                "path", boundedString(4096, "Project-relative definition path"),
                "type", enumStr("pipeline", "workflow")),
            List.of("path", "type"));
    return toolOutputSchema(
        fields(
            "offset", nonNegativeInteger("First returned definition offset"),
            "limit",
                boundedInteger(
                    1, ProjectFiles.MAX_STRUCTURED_RESULTS, "Maximum definitions requested"),
            "scanned",
                boundedInteger(
                    0,
                    ProjectFiles.MAX_REGULAR_FILES_EXAMINED,
                    "Regular files examined during traversal"),
            "regular_files_examined",
                boundedInteger(
                    0,
                    ProjectFiles.MAX_REGULAR_FILES_EXAMINED,
                    "Regular files examined during traversal"),
            "visited",
                boundedInteger(
                    0, BoundedProjectWalker.MAX_VISITED_ENTRIES, "Directory entries visited"),
            "scan_limit_reached", bool("Whether a traversal bound stopped the scan"),
            "results_truncated", bool("Whether more matching definitions were found"),
            "count", nonNegativeInteger("Definitions found so far in the bounded scan"),
            "count_complete", bool("Whether count includes the complete bounded scan"),
            "returned",
                boundedInteger(0, ProjectFiles.MAX_STRUCTURED_RESULTS, "Definitions returned"),
            "has_more", bool("Whether more definitions may be available"),
            "definitions", arrayOf(definition, ProjectFiles.MAX_STRUCTURED_RESULTS)),
        List.of(
            "offset",
            "limit",
            "scanned",
            "visited",
            "scan_limit_reached",
            "results_truncated",
            "count",
            "count_complete",
            "returned",
            "has_more",
            "definitions"));
  }

  private static Map<String, Object> readTextOutputSchema() {
    return toolOutputSchema(
        fields(
            "path", boundedString(4096, "Project-relative path"),
            "offset",
                boundedInteger(
                    0,
                    ProjectFiles.MAX_REDACTED_FILE_BYTES,
                    "UTF-8 byte offset into the redacted view"),
            "returned_bytes",
                boundedInteger(0, ProjectFiles.MAX_TEXT_RESPONSE_BYTES, "Bytes in this chunk"),
            "total_bytes",
                boundedInteger(
                    0,
                    ProjectFiles.MAX_REDACTED_FILE_BYTES,
                    "UTF-8 byte size of the redacted file view"),
            "truncated", bool("Whether more content follows"),
            "next_offset",
                boundedInteger(
                    0, ProjectFiles.MAX_REDACTED_FILE_BYTES, "Next offset in the redacted view"),
            "eof", bool("Whether this chunk reaches end of file"),
            "text",
                boundedString(
                    ProjectFiles.MAX_TEXT_RESPONSE_BYTES,
                    "UTF-8 text chunk with secret values redacted")),
        List.of(
            "path",
            "offset",
            "returned_bytes",
            "total_bytes",
            "truncated",
            "next_offset",
            "eof",
            "text"));
  }

  private static Map<String, Object> searchOutputSchema() {
    Map<String, Object> match =
        schema(
            fields(
                "path",
                boundedString(4096, "Project-relative file path"),
                "line",
                boundedInteger(1, ProjectFiles.MAX_FILE_BYTES, "One-based line number"),
                "text",
                boundedString(501, "Bounded matching line snippet")),
            List.of("path", "line", "text"));
    return toolOutputSchema(
        fields(
            "query", boundedString(256, "Search text"),
            "glob", boundedString(256, "Applied file glob"),
            "offset", nonNegativeInteger("First matching line offset"),
            "limit",
                boundedInteger(1, ProjectFiles.MAX_STRUCTURED_RESULTS, "Maximum matches requested"),
            "count",
                boundedInteger(
                    0,
                    ProjectFiles.MAX_SCAN_FILES + ProjectFiles.MAX_STRUCTURED_RESULTS + 1,
                    "Matches found during this bounded scan, including one lookahead"),
            "count_complete", bool("Whether count includes the full bounded scan"),
            "returned", boundedInteger(0, ProjectFiles.MAX_STRUCTURED_RESULTS, "Matches returned"),
            "scanned_files", boundedInteger(0, ProjectFiles.MAX_SCAN_FILES, "Text files scanned"),
            "visited_entries",
                boundedInteger(
                    0, BoundedProjectWalker.MAX_VISITED_ENTRIES, "Directory entries visited"),
            "scanned_bytes",
                boundedInteger(0, ProjectFiles.MAX_TOTAL_SCAN_BYTES, "Bytes read during search"),
            "scan_limit_reached", bool("Whether a scan budget stopped the search"),
            "result_limit_reached", bool("Whether another match exists past this page"),
            "results_truncated", bool("Whether matches were omitted"),
            "has_more", bool("Whether more matches may be available"),
            "results", arrayOf(match, ProjectFiles.MAX_STRUCTURED_RESULTS)),
        List.of(
            "query",
            "glob",
            "offset",
            "limit",
            "count",
            "count_complete",
            "returned",
            "scanned_files",
            "visited_entries",
            "scanned_bytes",
            "scan_limit_reached",
            "result_limit_reached",
            "results_truncated",
            "has_more",
            "results"));
  }

  private static Map<String, Object> findTableOutputSchema() {
    Map<String, Object> match =
        schema(
            fields(
                "path", boundedString(4096, "Project-relative definition path"),
                "table", boundedString(2048, "SQL table reference")),
            List.of("path", "table"));
    return toolOutputSchema(
        fields(
            "table", boundedString(512, "Requested table substring"),
            "offset", nonNegativeInteger("First returned match offset"),
            "limit",
                boundedInteger(1, ProjectFiles.MAX_STRUCTURED_RESULTS, "Maximum matches requested"),
            "count",
                boundedInteger(
                    0,
                    ProjectFiles.MAX_SCAN_FILES + ProjectFiles.MAX_STRUCTURED_RESULTS + 1,
                    "Matches found during this bounded scan, including one lookahead"),
            "count_complete", bool("Whether count includes the full bounded scan"),
            "returned", boundedInteger(0, ProjectFiles.MAX_STRUCTURED_RESULTS, "Matches returned"),
            "scanned_files",
                boundedInteger(0, ProjectFiles.MAX_SCAN_FILES, "Definition files scanned"),
            "visited_entries",
                boundedInteger(
                    0, BoundedProjectWalker.MAX_VISITED_ENTRIES, "Directory entries visited"),
            "scanned_bytes",
                boundedInteger(0, ProjectFiles.MAX_TOTAL_SCAN_BYTES, "Bytes read during search"),
            "scan_limit_reached", bool("Whether a scan budget stopped the search"),
            "result_limit_reached", bool("Whether another match exists past this page"),
            "results_truncated", bool("Whether matches were omitted"),
            "has_more", bool("Whether more matches may be available"),
            "matches", arrayOf(match, ProjectFiles.MAX_STRUCTURED_RESULTS)),
        List.of(
            "table",
            "offset",
            "limit",
            "count",
            "count_complete",
            "returned",
            "scanned_files",
            "visited_entries",
            "scanned_bytes",
            "scan_limit_reached",
            "result_limit_reached",
            "results_truncated",
            "has_more",
            "matches"));
  }

  private static Map<String, Object> dependenciesOutputSchema() {
    Map<String, Object> dependency =
        schema(
            fields(
                "reference", boundedString(4096, "Definition reference"),
                "resolved", boundedString(4096, "Resolved project-relative path"),
                "exists",
                    Map.of(
                        "type",
                        List.of("boolean", "null"),
                        "description",
                        "Existence after resolution, or null when resolution could not be checked"),
                "resolution_status", enumStr("resolved", "missing", "unresolved", "rejected"),
                "error", boundedString(1000, "Safe resolution error")),
            List.of("reference", "exists"));
    return toolOutputSchema(
        fields(
            "path", boundedString(4096, "Project-relative definition path"),
            "dependencies", arrayOf(dependency, ProjectFiles.MAX_STRUCTURED_RESULTS),
            "count",
                boundedInteger(
                    0,
                    ProjectFiles.MAX_STRUCTURED_RESULTS + 1,
                    "References discovered or one-item truncation lookahead"),
            "count_complete", bool("Whether all references were counted"),
            "returned",
                boundedInteger(0, ProjectFiles.MAX_STRUCTURED_RESULTS, "References returned"),
            "truncated", bool("Whether references were omitted")),
        List.of("path", "dependencies", "count", "count_complete", "returned", "truncated"));
  }

  private static Map<String, Object> componentOutputSchema() {
    Map<String, Object> output =
        new LinkedHashMap<>(
            toolOutputSchema(
                fields(
                    "path", boundedString(4096, "Project-relative definition path"),
                    "name", boundedString(1024, "Component name"),
                    "kind", enumStr("transform", "action"),
                    "config", componentConfigObjectSchema(0),
                    "config_truncated", bool("Whether the component configuration was bounded"),
                    "tables",
                        arrayOf(
                            boundedString(2048, "SQL table reference"),
                            ProjectFiles.MAX_STRUCTURED_RESULTS),
                    "references",
                        arrayOf(
                            boundedString(4096, "Project-relative definition reference"),
                            ProjectFiles.MAX_STRUCTURED_RESULTS)),
                List.of(
                    "path", "name", "kind", "config", "config_truncated", "tables", "references")));
    Map<String, Object> definitions = new LinkedHashMap<>();
    for (int depth = 0; depth <= HopXml.MAX_COMPONENT_CONFIG_DEPTH; depth++) {
      definitions.put("componentConfigValue" + depth, componentConfigValueSchema(depth));
    }
    output.put("$defs", definitions);
    return output;
  }

  private static Map<String, Object> componentConfigObjectSchema(int depth) {
    return Map.of(
        "type",
        "object",
        "additionalProperties",
        componentConfigValueReference(depth),
        "propertyNames",
        boundedString(256, "Bounded component configuration key"),
        "maxProperties",
        HopXml.MAX_COMPONENT_CONFIG_PROPERTIES);
  }

  private static Map<String, Object> componentConfigValueSchema(int depth) {
    Map<String, Object> text = boundedString(1024, "Bounded component configuration value");
    if (depth >= HopXml.MAX_COMPONENT_CONFIG_DEPTH)
      return Map.of("anyOf", List.of(text, arrayOf(text, HopXml.MAX_COMPONENT_CONFIG_VALUES)));
    return Map.of(
        "anyOf",
        List.of(
            text,
            componentConfigObjectSchema(depth + 1),
            arrayOf(componentConfigValueReference(depth + 1), HopXml.MAX_COMPONENT_CONFIG_VALUES)));
  }

  private static Map<String, Object> componentConfigValueReference(int depth) {
    return Map.of("$ref", "#/$defs/componentConfigValue" + depth);
  }

  private static Map<String, Object> routingBranchesSchema() {
    return arrayOf(
        enumStr(
            "true",
            "false",
            "case",
            "default",
            "execution_result",
            "result_rows",
            "result_files",
            "success",
            "failure",
            "unconditional"),
        10);
  }

  private static Map<String, Object> contextOutputSchema() {
    Map<String, Object> safeError =
        schema(
            fields(
                "ok", Map.of("const", false),
                "operation", enumStr("inspect", "validate"),
                "code", boundedString(64, "Stable error code"),
                "category", boundedString(32, "Error category"),
                "message", boundedString(1000, "Safe error message"),
                "retryable", bool("Whether retrying may succeed")),
            List.of("ok", "operation", "code", "category", "message", "retryable"));
    return toolOutputSchema(
        fields(
            "path", boundedString(4096, "Project-relative definition path"),
            "type", enumStr("pipeline", "workflow"),
            "inspection", Map.of("anyOf", List.of(inspectOutputSchema(), safeError)),
            "validation", Map.of("anyOf", List.of(validationOutputSchema(), safeError)),
            "dependencies", dependenciesOutputSchema()),
        List.of("path", "type", "inspection", "validation", "dependencies"));
  }

  private static Map<String, Object> deepCheckOutputSchema() {
    Map<String, Object> counts =
        schema(
            fields(
                "errors", nonNegativeInteger("Error count"),
                "warnings", nonNegativeInteger("Warning count"),
                "comments", nonNegativeInteger("Comment count"),
                "ok", nonNegativeInteger("Successful check count"),
                "none", nonNegativeInteger("Unclassified check count")),
            List.of("errors", "warnings", "comments", "ok", "none"));
    Map<String, Object> issue =
        schema(
            fields(
                "type",
                    boundedInteger(
                        Integer.MIN_VALUE, Integer.MAX_VALUE, "Apache Hop check result type"),
                "text",
                    boundedString(SensitiveData.MAX_SANITIZED_TEXT_LENGTH, "Sanitized diagnostic")),
            List.of("type", "text"));
    return toolOutputSchema(
        fields(
            "checker", enumStr("apache-hop"),
            "deep", bool("Whether Apache Hop deep checking ran"),
            "may_access_external_systems",
                bool("Whether the checker may access configured external systems"),
            "valid", bool("Whether Apache Hop reported errors"),
            "summary", counts,
            "issues_truncated", bool("Whether diagnostic rows were capped"),
            "issues", arrayOf(issue, ProjectFiles.MAX_STRUCTURED_RESULTS)),
        List.of(
            "checker",
            "deep",
            "may_access_external_systems",
            "valid",
            "summary",
            "issues_truncated",
            "issues"));
  }

  private static Map<String, Object> testDefinitionOutputSchema() {
    Map<String, Object> phase =
        schema(
            fields(
                "requested", bool("Whether this phase was requested"),
                "performed", bool("Whether this phase ran"),
                "passed", bool("Whether this phase passed"),
                "skipped_reason", boundedString(64, "Reason a requested phase was skipped")),
            List.of("requested", "performed", "passed"));
    Map<String, Object> phases =
        schema(
            fields(
                "structural_validation", phase,
                "deep_check", phase,
                "execution", phase),
            List.of("structural_validation", "deep_check", "execution"));
    Map<String, Object> diagnostic =
        schema(
            fields(
                "phase", enumStr("structural", "deep_check", "execution", "execution_log"),
                "severity", enumStr("error", "warning", "info"),
                "code", boundedString(128, "Diagnostic code"),
                "message",
                    boundedString(SensitiveData.MAX_SANITIZED_TEXT_LENGTH, "Redacted diagnostic")),
            List.of("phase", "severity", "code", "message"));
    Map<String, Object> suggestion =
        schema(
            fields(
                "code", boundedString(128, "Suggested recovery action"),
                "reason", boundedString(1024, "Safe suggestion"),
                "tool", boundedString(128, "Suggested MCP tool"),
                "operation_candidates", stringArray(10),
                "requires_preview", bool("Whether the suggested action requires preview"),
                "auto_applied", bool("Whether the suggestion was applied automatically")),
            List.of(
                "code",
                "reason",
                "tool",
                "operation_candidates",
                "requires_preview",
                "auto_applied"));
    return toolOutputSchema(
        fields(
            "path", boundedString(4096, "Project-relative definition path"),
            "passed", bool("Whether all requested test phases passed"),
            "correction_mode", enumStr("advisory_only"),
            "corrections_applied", bool("Whether corrections were applied automatically"),
            "phases", phases,
            "structural_validation", validationOutputSchema(),
            "deep_check", deepCheckOutputSchema(),
            "execution", executionOutputSchema(),
            "execution_logs", logsOutputSchema(),
            "diagnostic_count",
                boundedInteger(0, HopDefinitionTestReport.MAX_DIAGNOSTICS, "Diagnostics returned"),
            "diagnostics", arrayOf(diagnostic, HopDefinitionTestReport.MAX_DIAGNOSTICS),
            "suggestions", arrayOf(suggestion, 10)),
        List.of(
            "path",
            "passed",
            "correction_mode",
            "corrections_applied",
            "phases",
            "structural_validation",
            "diagnostic_count",
            "diagnostics",
            "suggestions"));
  }

  private static Map<String, Object> logsOutputSchema() {
    Map<String, Object> event =
        schema(
            fields(
                "timestamp", nonNegativeInteger("Hop log event timestamp"),
                "level", boundedString(32, "Hop log level"),
                "message",
                    boundedString(
                        ProjectFiles.MAX_LOG_MESSAGE_CHARS + 1, "Sanitized bounded log message")),
            List.of("timestamp", "level", "message"));
    return toolOutputSchema(
        fields(
            "from", nonNegativeInteger("First log cursor"),
            "to", nonNegativeInteger("Last log cursor"),
            "last_line", boundedInteger(-1, Integer.MAX_VALUE, "Latest Hop log cursor"),
            "count", boundedInteger(0, ProjectFiles.MAX_LOG_EVENTS, "Events returned"),
            "returned_bytes",
                boundedInteger(0, ProjectFiles.MAX_LOG_BYTES, "Approximate returned log bytes"),
            "truncated", bool("Whether the event or byte bound omitted events"),
            "events", arrayOf(event, ProjectFiles.MAX_LOG_EVENTS)),
        List.of("from", "to", "last_line", "count", "returned_bytes", "truncated", "events"));
  }

  private static Map<String, Object> webRequestOutputSchema() {
    Map<String, Object> headers =
        Map.of(
            "type",
            "object",
            "maxProperties",
            32,
            "additionalProperties",
            boundedString(1024, "Redacted response header value"));
    return toolOutputSchema(
        fields(
            "method", enumStr("GET", "HEAD"),
            "url", boundedString(4096, "Hop Web URL without query values"),
            "query_present", bool("Whether a query string was present"),
            "status", boundedInteger(100, 599, "HTTP response status"),
            "ok", bool("Whether the response status is 2xx"),
            "headers", headers,
            "body",
                boundedString(
                    ProjectFiles.MAX_WEB_BODY_RETURN_BYTES, "Redacted bounded response body"),
            "body_bytes",
                boundedInteger(0, HopWebClient.MAX_HTTP_READ_BYTES, "Bytes read from the response"),
            "returned_bytes",
                boundedInteger(
                    0, ProjectFiles.MAX_WEB_BODY_RETURN_BYTES, "Bytes in the returned body"),
            "body_truncated", bool("Whether the response body was truncated")),
        List.of(
            "method",
            "url",
            "query_present",
            "status",
            "ok",
            "headers",
            "body",
            "body_bytes",
            "returned_bytes",
            "body_truncated"));
  }

  private static Map<String, Object> lineageOutputSchema() {
    Map<String, Object> edge =
        schema(
            fields(
                "from", boundedString(1024, "Source component"),
                "to", boundedString(1024, "Target component"),
                "enabled", bool("Whether the hop is enabled"),
                "evaluation", bool("Workflow result required by this edge"),
                "unconditional", bool("Whether this workflow edge ignores the result"),
                "branches", routingBranchesSchema(),
                "routing_field", boundedString(256, "Switch routing field"),
                "depth", boundedInteger(1, 50, "Traversal depth")),
            List.of("from", "to", "depth"));
    return toolOutputSchema(
        fields(
            "path", boundedString(4096, "Project-relative definition path"),
            "component", boundedString(1024, "Starting component"),
            "direction", enumStr("upstream", "downstream"),
            "edges", arrayOf(edge, 500),
            "edges_truncated", bool("Whether the edge bound stopped traversal"),
            "visited_nodes", boundedInteger(0, ProjectFiles.MAX_READ_BYTES, "Nodes visited"),
            "max_depth_applied", boundedInteger(1, 50, "Depth bound applied")),
        List.of(
            "path",
            "component",
            "direction",
            "edges",
            "edges_truncated",
            "visited_nodes",
            "max_depth_applied"));
  }

  private static Map<String, Object> pluginsOutputSchema() {
    Map<String, Object> type =
        schema(
            fields(
                "type", boundedString(512, "Plugin type class"),
                "count", nonNegativeInteger("Plugins registered for this type")),
            List.of("type", "count"));
    return toolOutputSchema(
        fields(
            "plugin_registry", boundedString(1024, "Native Hop registry class"),
            "plugin_type_count", nonNegativeInteger("Plugin type count"),
            "plugin_count", nonNegativeInteger("Total registered plugins"),
            "matched_plugin_count", nonNegativeInteger("Plugins matching filters"),
            "returned_plugin_count", boundedInteger(0, 50, "Plugins returned"),
            "offset", nonNegativeInteger("First returned plugin offset"),
            "limit", boundedInteger(1, 50, "Maximum plugins requested"),
            "has_more", bool("Whether more matching plugins exist"),
            "plugin_types_truncated", bool("Whether the plugin type summary was capped"),
            "type_filter", boundedString(512, "Plugin type filter"),
            "query", boundedString(256, "Plugin text filter"),
            "plugin_types", arrayOf(type, 100),
            "plugins", arrayOf(pluginInventoryRowSchema(), 50)),
        List.of(
            "plugin_registry",
            "plugin_type_count",
            "plugin_count",
            "matched_plugin_count",
            "returned_plugin_count",
            "offset",
            "limit",
            "has_more",
            "plugin_types_truncated",
            "plugin_types",
            "plugins"));
  }

  private static Map<String, Object> metadataTypeSchema() {
    return schema(
        fields(
            "key", boundedString(HopMetadataService.MAX_METADATA_NAME_LENGTH, "Metadata type key"),
            "name", boundedString(1024, "Native metadata type name"),
            "description", boundedString(4096, "Native metadata type description"),
            "category", boundedString(256, "Native metadata category")),
        List.of("key", "name"));
  }

  private static Map<String, Object> metadataValueSchema() {
    return Map.of("$ref", "#/$defs/metadataValue" + HopMetadataService.MAX_METADATA_DEPTH);
  }

  private static Map<String, Object> metadataValueDefinitions() {
    Map<String, Object> scalar =
        Map.of(
            "anyOf",
            List.of(
                boundedString(8192, "Redacted metadata scalar"),
                boundedInteger(-1_000_000_000L, 1_000_000_000L, "Metadata integer"),
                Map.of("type", "number"),
                bool("Metadata boolean"),
                Map.of("type", "null")));
    Map<String, Object> definitions = new LinkedHashMap<>();
    definitions.put("metadataValue0", scalar);
    for (int remaining = 1; remaining <= HopMetadataService.MAX_METADATA_DEPTH; remaining++) {
      Map<String, Object> child = Map.of("$ref", "#/$defs/metadataValue" + (remaining - 1));
      Map<String, Object> object =
          Map.of(
              "type",
              "object",
              "additionalProperties",
              child,
              "maxProperties",
              HopMetadataService.MAX_METADATA_FIELDS);
      Map<String, Object> array =
          Map.of(
              "type",
              "array",
              "items",
              child,
              "maxItems",
              HopMetadataService.MAX_METADATA_COLLECTION_ITEMS + 1);
      definitions.put("metadataValue" + remaining, Map.of("anyOf", List.of(scalar, object, array)));
    }
    return definitions;
  }

  private static Map<String, Object> metadataMapSchema() {
    return Map.of(
        "type",
        "object",
        "additionalProperties",
        metadataValueSchema(),
        "maxProperties",
        HopMetadataService.MAX_METADATA_FIELDS + 3);
  }

  private static Map<String, Object> metadataTypesOutputSchema() {
    return toolOutputSchema(
        fields(
            "offset", nonNegativeInteger("First metadata type offset"),
            "limit",
                boundedInteger(
                    1, HopMetadataService.MAX_METADATA_TYPES, "Maximum metadata types requested"),
            "count", nonNegativeInteger("Metadata types discovered"),
            "count_complete", bool("Whether all metadata types were inspected"),
            "returned",
                boundedInteger(0, HopMetadataService.MAX_METADATA_TYPES, "Metadata types returned"),
            "has_more", bool("Whether another metadata type page remains"),
            "types", arrayOf(metadataTypeSchema(), HopMetadataService.MAX_METADATA_TYPES)),
        List.of("offset", "limit", "count", "count_complete", "returned", "has_more", "types"));
  }

  private static Map<String, Object> metadataObjectSchema() {
    return schema(
        fields(
            "name",
                boundedString(HopMetadataService.MAX_METADATA_NAME_LENGTH, "Metadata object name"),
            "virtual_path", boundedString(4096, "Native metadata virtual path")),
        List.of("name", "virtual_path"));
  }

  private static Map<String, Object> metadataListOutputSchema() {
    return toolOutputSchema(
        fields(
            "type", boundedString(HopMetadataService.MAX_METADATA_NAME_LENGTH, "Metadata type key"),
            "query",
                boundedString(HopMetadataService.MAX_METADATA_QUERY_LENGTH, "Applied name filter"),
            "offset", nonNegativeInteger("First metadata object offset"),
            "limit",
                boundedInteger(
                    1,
                    HopMetadataService.MAX_METADATA_RESULTS,
                    "Maximum metadata objects requested"),
            "count", nonNegativeInteger("Matching metadata object count"),
            "count_complete", bool("Whether all metadata objects were inspected"),
            "returned",
                boundedInteger(
                    0, HopMetadataService.MAX_METADATA_RESULTS, "Metadata objects returned"),
            "has_more", bool("Whether another metadata object page remains"),
            "objects", arrayOf(metadataObjectSchema(), HopMetadataService.MAX_METADATA_RESULTS)),
        List.of(
            "type",
            "query",
            "offset",
            "limit",
            "count",
            "count_complete",
            "returned",
            "has_more",
            "objects"));
  }

  private static Map<String, Object> metadataGetOutputSchema() {
    Map<String, Object> output =
        new LinkedHashMap<>(
            toolOutputSchema(
                fields(
                    "type",
                        boundedString(
                            HopMetadataService.MAX_METADATA_NAME_LENGTH, "Metadata type key"),
                    "name",
                        boundedString(
                            HopMetadataService.MAX_METADATA_NAME_LENGTH, "Metadata object name"),
                    "metadata", metadataMapSchema(),
                    "redaction_applied", bool("Whether secret-safe projection was applied")),
                List.of("type", "name", "metadata", "redaction_applied")));
    output.put("$defs", metadataValueDefinitions());
    return output;
  }

  private static Map<String, Object> metadataDependenciesOutputSchema() {
    Map<String, Object> dependency =
        schema(
            fields(
                "path", boundedString(4096, "Project-relative definition path"),
                "component", boundedString(1024, "Referencing transform/action or unknown"),
                "reference_source", enumStr("native", "metadata_property", "text_fallback")),
            List.of("path", "component", "reference_source"));
    return toolOutputSchema(
        fields(
            "type", boundedString(HopMetadataService.MAX_METADATA_NAME_LENGTH, "Metadata type key"),
            "name",
                boundedString(HopMetadataService.MAX_METADATA_NAME_LENGTH, "Metadata object name"),
            "offset", nonNegativeInteger("First dependency offset"),
            "limit",
                boundedInteger(
                    1, HopMetadataService.MAX_DEPENDENCY_RESULTS, "Maximum dependencies requested"),
            "count", nonNegativeInteger("Dependent definition/component count"),
            "count_complete", bool("Whether the bounded dependency scan completed"),
            "returned",
                boundedInteger(
                    0, HopMetadataService.MAX_DEPENDENCY_RESULTS, "Dependencies returned"),
            "has_more", bool("Whether another dependency page remains"),
            "used_by", arrayOf(dependency, HopMetadataService.MAX_DEPENDENCY_RESULTS)),
        List.of(
            "type",
            "name",
            "offset",
            "limit",
            "count",
            "count_complete",
            "returned",
            "has_more",
            "used_by"));
  }

  private Map<String, Object> metadataMutationInputSchema() {
    Map<String, Object> properties =
        fields(
            "type", enumStr(HopMetadataAuthoring.Type.keys().toArray(String[]::new)),
            "name", boundedString(HopMetadataRules.MAX_NAME_LENGTH, "Metadata object name"),
            "object",
                Map.of(
                    "type",
                    "object",
                    "description",
                    "Properties to set, such as {\"engineRunConfiguration\": {\"Remote\": {\"hop_server\": \"HP Mini\"}}}",
                    "maxProperties",
                    HopMetadataAuthoring.MAX_PROPERTIES),
            "expected_sha256",
                boundedString(64, "old_sha256 of the preview; required to change an object"),
            "apply", bool("Write the change; default false"));
    if (service.usesHopServers()) {
      properties.put(
          "server",
          boundedString(
              HopMetadataRules.MAX_NAME_LENGTH,
              "Write an execution-info-location on this Hop server instead of the project: the server needs it there to answer hop_execution_history"));
    }
    return schema(properties, List.of("type", "name", "object"));
  }

  private static Map<String, Object> metadataSchemaOutputSchema() {
    Map<String, Object> property =
        schema(
            fields(
                "key", boundedString(512, "Key in the object"),
                "description", boundedString(4096, "What it is"),
                "value_type",
                    enumStr(
                        "string",
                        "integer",
                        "boolean",
                        "choice",
                        "variable",
                        "reference",
                        "plugin",
                        "plugin_list",
                        "variable_list",
                        "attributes"),
                "allowed_values", stringArray(128),
                "reference", boundedString(64, "Metadata type of the object it names")),
            List.of("key", "description", "value_type", "allowed_values", "reference"));
    Map<String, Object> plugin =
        schema(
            fields(
                "id", boundedString(512, "Plugin ID, used as the key of its settings"),
                "name", boundedString(2048, "Plugin name")),
            List.of("id", "name"));
    return toolOutputSchema(
        fields(
            "type", enumStr(HopMetadataAuthoring.Type.keys().toArray(String[]::new)),
            "name", boundedString(1024, "Type name"),
            "description", boundedString(4096, "Type description"),
            "properties", arrayOf(property, HopMetadataAuthoring.MAX_PROPERTIES),
            "plugin_property", boundedString(512, "Property that holds the plugin, if any"),
            "plugins", arrayOf(plugin, HopMetadataAuthoring.MAX_PLUGINS),
            "plugin_id", boundedString(512, "Plugin whose properties are listed, if any"),
            "plugin_properties", arrayOf(property, HopMetadataAuthoring.MAX_PROPERTIES),
            "jdbc_options",
                arrayOf(
                    boundedString(64, "Option for attributes, as EXTRA_OPTION_<type>.<option>"),
                    HopMetadataRules.JDBC_OPTIONS.size()),
            "example",
                Map.of(
                    "type",
                    "object",
                    "description",
                    "Object to adapt for hop_mutate_metadata",
                    "maxProperties",
                    HopMetadataAuthoring.MAX_PROPERTIES)),
        List.of(
            "type",
            "name",
            "description",
            "properties",
            "plugin_property",
            "plugins",
            "plugin_id",
            "plugin_properties",
            "jdbc_options",
            "example"));
  }

  private static Map<String, Object> metadataMutationOutputSchema() {
    Map<String, Object> change =
        schema(
            fields(
                "property", boundedString(1024, "Property path"),
                "from", boundedString(HopMetadataAuthoring.MAX_VALUE_LENGTH, "Previous value"),
                "to", boundedString(HopMetadataAuthoring.MAX_VALUE_LENGTH, "New value")),
            List.of("property", "from", "to"));
    return toolOutputSchema(
        fields(
            "type", enumStr(HopMetadataAuthoring.Type.keys().toArray(String[]::new)),
            "name", boundedString(HopMetadataRules.MAX_NAME_LENGTH, "Metadata object name"),
            "server", boundedString(HopMetadataRules.MAX_NAME_LENGTH, "Hop server that has it"),
            "path", boundedString(4096, "Project-relative metadata file; empty on a server"),
            "target_exists", bool("Whether the object existed before"),
            "preview", bool("Whether this response is preview only"),
            "applied", bool("Whether the object was written"),
            "changed", bool("Whether the object differs"),
            "old_sha256", boundedString(64, "SHA-256 of the current file"),
            "new_sha256", boundedString(64, "SHA-256 of the proposed file"),
            "changes", arrayOf(change, HopMetadataAuthoring.MAX_DIFFERENCES),
            "warnings",
                arrayOf(
                    boundedString(1024, "What the object still needs"),
                    HopMetadataAuthoring.MAX_WARNINGS),
            "unresolved_variables",
                arrayOf(
                    boundedString(128, "Variable without a value in this process"),
                    HopMetadataAuthoring.MAX_WARNINGS),
            "native_reload_valid", bool("Whether Hop can load the result"),
            "backup", enumStr("", "protected"),
            "transaction_id", boundedString(64, "Rollback transaction ID or empty"),
            "rollback_available", bool("Whether rollback is available in this session"),
            "expires_at", boundedString(64, "Rollback expiry time in RFC 3339 format"),
            "atomic_replace_used", bool("Whether the filesystem supported atomic replacement")),
        List.of(
            "type",
            "name",
            "path",
            "target_exists",
            "preview",
            "applied",
            "changed",
            "old_sha256",
            "new_sha256",
            "changes",
            "warnings",
            "unresolved_variables",
            "native_reload_valid",
            "backup",
            "transaction_id",
            "rollback_available"));
  }

  private static Map<String, Object> connectionTestOutputSchema() {
    return toolOutputSchema(
        fields(
            "type",
                enumStr(
                    HopConnectionService.DATABASE,
                    HopConnectionService.SERVER,
                    HopConnectionService.AUDIT),
            "name", boundedString(HopConnectionService.MAX_NAME_LENGTH, "Metadata object name"),
            "status", enumStr("success", "failure", "timeout"),
            "success", bool("Whether the native connection test succeeded"),
            "timeout_seconds",
                boundedInteger(
                    1,
                    HopConnectionService.MAX_TIMEOUT_SECONDS,
                    "Configured native connection-test timeout"),
            "message",
                boundedString(
                    SensitiveData.MAX_SANITIZED_TEXT_LENGTH, "Redacted diagnostic message"),
            "hint", boundedString(HopConnectionService.MAX_HINT_LENGTH, "What to change, if known"),
            "unresolved_variables",
                arrayOf(
                    boundedString(128, "Variable without a value in this process"),
                    HopMetadataAuthoring.MAX_WARNINGS),
            "server",
                schema(
                    fields(
                        "status", boundedString(256, "Status the server reports"),
                        "running_pipelines", nonNegativeInteger("Pipelines running now"),
                        "running_workflows", nonNegativeInteger("Workflows running now"),
                        "system", boundedString(256, "Operating system and architecture"),
                        "cpu_cores", nonNegativeInteger("Processors"),
                        "memory_free_bytes", nonNegativeInteger("Free memory of its JVM"),
                        "memory_total_bytes", nonNegativeInteger("Memory of its JVM"),
                        "uptime_ms", nonNegativeInteger("Time since it started")),
                    List.of("status", "running_pipelines", "running_workflows")),
            "redaction_applied", bool("Whether diagnostic redaction was applied")),
        List.of(
            "type",
            "name",
            "status",
            "success",
            "timeout_seconds",
            "message",
            "hint",
            "unresolved_variables",
            "redaction_applied"));
  }

  private static Map<String, Object> schemaCompareOutputSchema() {
    Map<String, Object> nullableBoolean =
        Map.of("anyOf", List.of(bool("Whether the column accepts nulls"), Map.of("type", "null")));
    Map<String, Object> nullableInteger =
        Map.of(
            "anyOf",
            List.of(
                boundedInteger(-1, Integer.MAX_VALUE, "Native column size attribute"),
                Map.of("type", "null")));
    Map<String, Object> column =
        schema(
            fields(
                "name", boundedString(HopSchemaCompareService.MAX_NAME_LENGTH, "Column name"),
                "type",
                    boundedString(
                        HopSchemaCompareService.MAX_FIELD_TYPE_LENGTH,
                        "Hop value type or expected type"),
                "original_type_name",
                    boundedString(
                        HopSchemaCompareService.MAX_FIELD_TYPE_LENGTH, "Native database type name"),
                "length", nullableInteger,
                "precision", nullableInteger,
                "scale", nullableInteger,
                "nullable", nullableBoolean),
            List.of(
                "name", "type", "original_type_name", "length", "precision", "scale", "nullable"));
    Map<String, Object> nullableColumn = Map.of("anyOf", List.of(column, Map.of("type", "null")));
    Map<String, Object> difference =
        schema(
            fields(
                "code",
                enumStr(
                    "COLUMN_ADDED",
                    "COLUMN_REMOVED",
                    "TYPE_CHANGED",
                    "LENGTH_CHANGED",
                    "PRECISION_CHANGED",
                    "SCALE_CHANGED",
                    "NULLABILITY_CHANGED"),
                "attribute",
                enumStr("column", "type", "length", "precision", "scale", "nullable"),
                "column",
                boundedString(HopSchemaCompareService.MAX_NAME_LENGTH, "Affected column"),
                "expected",
                nullableColumn,
                "actual",
                nullableColumn),
            List.of("code", "attribute", "column", "expected", "actual"));
    return toolOutputSchema(
        fields(
            "type", enumStr("rdbms"),
            "connection",
                boundedString(
                    HopSchemaCompareService.MAX_NAME_LENGTH, "RDBMS metadata object name"),
            "schema",
                boundedString(HopSchemaCompareService.MAX_NAME_LENGTH, "Database schema name"),
            "table", boundedString(HopSchemaCompareService.MAX_NAME_LENGTH, "Database table name"),
            "status", enumStr("success"),
            "matches", bool("Whether the actual schema matches the expected schema"),
            "expected_count",
                boundedInteger(0, HopSchemaCompareService.MAX_FIELDS, "Expected columns"),
            "actual_count", nonNegativeInteger("Native columns discovered"),
            "actual_fields_returned",
                boundedInteger(0, HopSchemaCompareService.MAX_FIELDS, "Native columns returned"),
            "actual_truncated", bool("Whether native columns exceeded the bound"),
            "comparison_complete", bool("Whether all native columns were compared"),
            "difference_count",
                boundedInteger(0, HopSchemaCompareService.MAX_DIFFERENCES, "Schema differences"),
            "difference_count_complete", bool("Whether all differences fit the response bound"),
            "differences", arrayOf(difference, HopSchemaCompareService.MAX_DIFFERENCES),
            "expected_fields", arrayOf(column, HopSchemaCompareService.MAX_FIELDS),
            "actual_fields", arrayOf(column, HopSchemaCompareService.MAX_FIELDS),
            "redaction_applied", bool("Whether secret-like column names were redacted")),
        List.of(
            "type",
            "connection",
            "schema",
            "table",
            "status",
            "matches",
            "expected_count",
            "actual_count",
            "actual_fields_returned",
            "actual_truncated",
            "comparison_complete",
            "difference_count",
            "difference_count_complete",
            "differences",
            "expected_fields",
            "actual_fields",
            "redaction_applied"));
  }

  private static Map<String, Object> definitionDiffOutputSchema() {
    Map<String, Object> componentChange =
        schema(
            fields(
                "name", boundedString(512, "Changed native transform or action name"),
                "kind", enumStr("transform", "action"),
                "properties", stringArray(HopDefinitionDiffService.MAX_PROPERTIES),
                "properties_truncated", bool("Whether changed property names reached the bound")),
            List.of("name", "kind", "properties", "properties_truncated"));
    Map<String, Object> hop =
        schema(
            fields(
                "from", boundedString(512, "Native source component name"),
                "to", boundedString(512, "Native target component name"),
                "kind", enumStr("pipeline", "workflow"),
                "properties", boundedObject(bool("Native hop property value"), 3)),
            List.of("from", "to", "kind", "properties"));
    Map<String, Object> hopChange =
        schema(
            fields(
                "from", boundedString(512, "Native source component name"),
                "to", boundedString(512, "Native target component name"),
                "properties", stringArray(3)),
            List.of("from", "to", "properties"));
    Map<String, Object> parameterChange =
        schema(
            fields(
                "name", boundedString(512, "Changed native parameter name"),
                "properties", stringArray(HopDefinitionDiffService.MAX_PROPERTIES)),
            List.of("name", "properties"));
    Map<String, Object> definitionChange =
        schema(fields("properties", stringArray(4)), List.of("properties"));
    return toolOutputSchema(
        fields(
            "path_a",
                boundedString(
                    HopDefinitionDiffService.MAX_PATH_LENGTH,
                    "Project-relative first definition path"),
            "path_b",
                boundedString(
                    HopDefinitionDiffService.MAX_PATH_LENGTH,
                    "Project-relative second definition path"),
            "kind", enumStr("pipeline", "workflow"),
            "identical", bool("Whether all compared semantic sections match"),
            "definition_changed", definitionChange,
            "components_added", stringArray(HopDefinitionDiffService.MAX_COMPONENTS),
            "components_removed", stringArray(HopDefinitionDiffService.MAX_COMPONENTS),
            "components_changed", arrayOf(componentChange, HopDefinitionDiffService.MAX_COMPONENTS),
            "hops_added", arrayOf(hop, HopDefinitionDiffService.MAX_HOPS),
            "hops_removed", arrayOf(hop, HopDefinitionDiffService.MAX_HOPS),
            "hops_changed", arrayOf(hopChange, HopDefinitionDiffService.MAX_HOPS),
            "parameters_changed", arrayOf(parameterChange, HopDefinitionDiffService.MAX_PARAMETERS),
            "metadata_references_changed", stringArray(HopDefinitionDiffService.MAX_PROPERTIES),
            "metadata_references_added", stringArray(HopDefinitionDiffService.MAX_REFERENCES),
            "metadata_references_removed", stringArray(HopDefinitionDiffService.MAX_REFERENCES),
            "redaction_applied", bool("Whether returned names and references were redacted"),
            "truncated", bool("Whether a bounded section was truncated"),
            "comparison_complete", bool("Whether all bounded sections were compared")),
        List.of(
            "path_a",
            "path_b",
            "kind",
            "identical",
            "definition_changed",
            "components_added",
            "components_removed",
            "components_changed",
            "hops_added",
            "hops_removed",
            "hops_changed",
            "parameters_changed",
            "metadata_references_changed",
            "metadata_references_added",
            "metadata_references_removed",
            "redaction_applied",
            "truncated",
            "comparison_complete"));
  }

  private static Map<String, Object> expectedSchema() {
    Map<String, Object> nullableBoolean = Map.of("type", "boolean");
    Map<String, Object> nullableInteger =
        boundedInteger(-1, Integer.MAX_VALUE, "Expected column size attribute");
    Map<String, Object> column =
        schema(
            fields(
                "name",
                    boundedString(HopSchemaCompareService.MAX_NAME_LENGTH, "Expected column name"),
                "type",
                    boundedString(
                        HopSchemaCompareService.MAX_FIELD_TYPE_LENGTH,
                        "Expected Hop or database type"),
                "length", nullableInteger,
                "precision", nullableInteger,
                "scale", nullableInteger,
                "nullable", nullableBoolean),
            List.of("name", "type"));
    return Map.of(
        "type",
        "array",
        "description",
        "Expected table columns; omitted size and nullability attributes are not compared.",
        "items",
        column,
        "maxItems",
        HopSchemaCompareService.MAX_FIELDS);
  }

  private static Map<String, Object> impactAnalysisOutputSchema() {
    Map<String, Object> query =
        schema(
            fields(
                "table",
                    boundedString(HopImpactAnalysisService.MAX_SELECTOR_LENGTH, "Table selector"),
                "metadata",
                    boundedString(
                        HopImpactAnalysisService.MAX_SELECTOR_LENGTH, "Metadata selector"),
                "definition",
                    boundedString(HopImpactAnalysisService.MAX_PATH_LENGTH, "Definition selector")),
            List.of());
    Map<String, Object> node =
        schema(
            fields(
                "path",
                    boundedString(
                        HopImpactAnalysisService.MAX_PATH_LENGTH,
                        "Project-relative definition path"),
                "kind", enumStr("pipeline", "workflow"),
                "depth", boundedInteger(0, HopImpactAnalysisService.MAX_DEPTH, "Traversal depth")),
            List.of("path", "kind", "depth"));
    Map<String, Object> dependency =
        schema(
            fields(
                "from",
                    boundedString(
                        HopImpactAnalysisService.MAX_PATH_LENGTH, "Source definition path"),
                "to",
                    boundedString(
                        HopImpactAnalysisService.MAX_PATH_LENGTH, "Target definition path"),
                "type", enumStr("definition_reference"),
                "from_kind", enumStr("pipeline", "workflow", "definition"),
                "to_kind", enumStr("pipeline", "workflow", "definition")),
            List.of("from", "to", "type", "from_kind", "to_kind"));
    Map<String, Object> tableReference =
        schema(
            fields(
                "path", boundedString(HopImpactAnalysisService.MAX_PATH_LENGTH, "Definition path"),
                "table", boundedString(1024, "Redacted table reference")),
            List.of("path", "table"));
    Map<String, Object> metadataReference =
        schema(
            fields(
                "path", boundedString(HopImpactAnalysisService.MAX_PATH_LENGTH, "Definition path"),
                "metadata",
                    boundedString(
                        HopImpactAnalysisService.MAX_SELECTOR_LENGTH,
                        "Redacted metadata reference"),
                "type",
                    boundedString(
                        HopImpactAnalysisService.MAX_SELECTOR_LENGTH, "Metadata type key"),
                "component", boundedString(1024, "Referencing transform/action or unknown"),
                "reference_source", enumStr("native", "metadata_property", "text_fallback")),
            List.of("path", "metadata", "type", "component", "reference_source"));
    Map<String, Object> lineage =
        schema(
            fields(
                "path", boundedString(HopImpactAnalysisService.MAX_PATH_LENGTH, "Definition path"),
                "from", boundedString(512, "Source component name"),
                "to", boundedString(512, "Target component name"),
                "depth",
                    boundedInteger(
                        1, HopImpactAnalysisService.MAX_DEPTH, "Structural lineage depth")),
            List.of("path", "from", "to", "depth"));
    return toolOutputSchema(
        fields(
            "query", query,
            "nodes", arrayOf(node, HopImpactAnalysisService.MAX_RESULTS),
            "dependencies", arrayOf(dependency, HopImpactAnalysisService.MAX_EDGES),
            "metadata_references",
                arrayOf(metadataReference, HopImpactAnalysisService.MAX_METADATA_REFERENCES),
            "table_references",
                arrayOf(tableReference, HopImpactAnalysisService.MAX_TABLE_REFERENCES),
            "pipeline_workflow_references", arrayOf(dependency, HopImpactAnalysisService.MAX_EDGES),
            "lineage", arrayOf(lineage, HopImpactAnalysisService.MAX_EDGES),
            "node_count",
                boundedInteger(
                    0, HopImpactAnalysisService.MAX_RESULTS, "Impacted definition count"),
            "returned_nodes",
                boundedInteger(
                    0, HopImpactAnalysisService.MAX_RESULTS, "Returned impacted definitions"),
            "edge_count",
                boundedInteger(0, HopImpactAnalysisService.MAX_EDGES, "Dependency edge count"),
            "returned_edges",
                boundedInteger(0, HopImpactAnalysisService.MAX_EDGES, "Returned dependency edges"),
            "max_depth_applied",
                boundedInteger(1, HopImpactAnalysisService.MAX_DEPTH, "Applied depth bound"),
            "max_edges_applied",
                boundedInteger(1, HopImpactAnalysisService.MAX_EDGES, "Applied edge bound"),
            "max_results_applied",
                boundedInteger(1, HopImpactAnalysisService.MAX_RESULTS, "Applied result bound"),
            "count_complete", bool("Whether the bounded project scan is complete"),
            "results_truncated", bool("Whether one or more result sections were truncated"),
            "has_more", bool("Whether a narrower page or larger bound can reveal more results"),
            "redaction_applied", bool("Whether returned selectors and names were redacted")),
        List.of(
            "query",
            "nodes",
            "dependencies",
            "metadata_references",
            "table_references",
            "pipeline_workflow_references",
            "lineage",
            "node_count",
            "returned_nodes",
            "edge_count",
            "returned_edges",
            "max_depth_applied",
            "max_edges_applied",
            "max_results_applied",
            "count_complete",
            "results_truncated",
            "has_more",
            "redaction_applied"));
  }

  private static Map<String, Object> environmentDiffOutputSchema() {
    Map<String, Object> profile =
        schema(
            fields(
                "path",
                    boundedString(
                        HopEnvironmentDiffService.MAX_PATH_LENGTH,
                        "Project-relative definition path"),
                "run_configuration",
                    boundedString(
                        HopEnvironmentDiffService.MAX_NAME_LENGTH, "Native run configuration name"),
                "parameter_names", stringArray(HopEnvironmentDiffService.MAX_PARAMETERS)),
            List.of("path", "run_configuration", "parameter_names"));
    Map<String, Object> valueChange =
        schema(
            fields(
                "name",
                    boundedString(
                        HopEnvironmentDiffService.MAX_VALUE_LENGTH, "Changed variable name"),
                "before",
                    boundedString(
                        HopEnvironmentDiffService.MAX_VALUE_LENGTH,
                        "Non-sensitive value before the change"),
                "after",
                    boundedString(
                        HopEnvironmentDiffService.MAX_VALUE_LENGTH,
                        "Non-sensitive value after the change"),
                "redacted", bool("Whether one of the compared values was redacted")),
            List.of("name", "before", "after", "redacted"));
    Map<String, Object> referenceChange =
        schema(
            fields(
                "path",
                    boundedString(
                        HopEnvironmentDiffService.MAX_VALUE_LENGTH,
                        "Element path of the metadata reference in the definition"),
                "before",
                    boundedString(
                        HopEnvironmentDiffService.MAX_VALUE_LENGTH,
                        "Non-sensitive value before the change"),
                "after",
                    boundedString(
                        HopEnvironmentDiffService.MAX_VALUE_LENGTH,
                        "Non-sensitive value after the change"),
                "redacted", bool("Whether one of the compared values was redacted")),
            List.of("path", "before", "after", "redacted"));
    Map<String, Object> propertyChange =
        schema(
            fields(
                "property",
                    boundedString(
                        HopEnvironmentDiffService.MAX_VALUE_LENGTH,
                        "Changed run configuration property"),
                "before",
                    boundedString(
                        HopEnvironmentDiffService.MAX_VALUE_LENGTH,
                        "Non-sensitive value before the change"),
                "after",
                    boundedString(
                        HopEnvironmentDiffService.MAX_VALUE_LENGTH,
                        "Non-sensitive value after the change"),
                "redacted", bool("Whether one of the compared values was redacted")),
            List.of("property", "before", "after", "redacted"));
    Map<String, Object> parameterChange =
        schema(
            fields(
                "name",
                    boundedString(
                        HopEnvironmentDiffService.MAX_NAME_LENGTH, "Changed parameter name"),
                "property",
                    boundedString(
                        HopEnvironmentDiffService.MAX_NAME_LENGTH, "Changed parameter property"),
                "before",
                    boundedString(
                        HopEnvironmentDiffService.MAX_VALUE_LENGTH,
                        "Non-sensitive default before the change"),
                "after",
                    boundedString(
                        HopEnvironmentDiffService.MAX_VALUE_LENGTH,
                        "Non-sensitive default after the change"),
                "redacted", bool("Whether one of the compared defaults was redacted")),
            List.of("name", "property", "before", "after", "redacted"));
    Map<String, Object> unresolved =
        schema(
            fields(
                "environment", enumStr("a", "b"),
                "name",
                    boundedString(
                        HopEnvironmentDiffService.MAX_NAME_LENGTH,
                        "Unresolved variable reference name"),
                "source", enumStr("definition_or_run_configuration")),
            List.of("environment", "name", "source"));
    return toolOutputSchema(
        fields(
            "path_a",
                boundedString(HopEnvironmentDiffService.MAX_PATH_LENGTH, "First definition path"),
            "path_b",
                boundedString(HopEnvironmentDiffService.MAX_PATH_LENGTH, "Second definition path"),
            "kind", enumStr("pipeline", "workflow"),
            "profiles", schema(fields("a", profile, "b", profile), List.of("a", "b")),
            "variables_changed", arrayOf(valueChange, HopEnvironmentDiffService.MAX_CHANGES),
            "metadata_references_changed",
                arrayOf(referenceChange, HopEnvironmentDiffService.MAX_CHANGES),
            "run_configuration_changed",
                arrayOf(propertyChange, HopEnvironmentDiffService.MAX_CHANGES),
            "parameter_defaults_changed",
                arrayOf(parameterChange, HopEnvironmentDiffService.MAX_CHANGES),
            "unresolved_variables", arrayOf(unresolved, HopEnvironmentDiffService.MAX_VARIABLES),
            "identical", bool("Whether no bounded environment difference was found"),
            "redaction_applied", bool("Whether secret-like values were redacted"),
            "truncated", bool("Whether a bounded section was truncated"),
            "comparison_complete", bool("Whether all bounded sections were compared")),
        List.of(
            "path_a",
            "path_b",
            "kind",
            "profiles",
            "variables_changed",
            "metadata_references_changed",
            "run_configuration_changed",
            "parameter_defaults_changed",
            "unresolved_variables",
            "identical",
            "redaction_applied",
            "truncated",
            "comparison_complete"));
  }

  private static Map<String, Object> diagnosisOutputSchema() {
    Map<String, Object> scalar =
        Map.of(
            "anyOf",
            List.of(Map.of("type", "string"), Map.of("type", "boolean"), Map.of("type", "number")));
    Map<String, Object> executionEvidence =
        schema(
            fields(
                "available", bool("Whether execution state evidence was available"),
                "status", boundedString(64, "Observed native execution status"),
                "failed", bool("Observed native failure flag"),
                "active", bool("Observed native active flag"),
                "duration_ms", boundedInteger(0, Long.MAX_VALUE, "Observed execution duration"),
                "state_status", boundedString(64, "Observed native state status"),
                "state_description",
                    boundedString(
                        HopDiagnosisService.MAX_VALUE_LENGTH, "Redacted native state description"),
                "error_count",
                    boundedInteger(
                        0,
                        HopExecutionRepository.MAX_ERRORS,
                        "Errors that the state or, of a failed run, its log reports"),
                "errors", stringArray(20),
                "reason", boundedString(128, "Reason execution evidence was unavailable")),
            List.of("available"));
    Map<String, Object> logError =
        schema(
            fields(
                "timestamp", boundedInteger(0, Long.MAX_VALUE, "Log timestamp"),
                "level", boundedString(32, "Log level"),
                "message",
                    boundedString(
                        HopDiagnosisService.MAX_LOG_ERROR_LENGTH,
                        "Redacted error with its reason, without the stack trace")),
            List.of("timestamp", "level", "message"));
    Map<String, Object> logsEvidence =
        schema(
            fields(
                "available", bool("Whether log evidence was available"),
                "event_count",
                    boundedInteger(0, ProjectFiles.MAX_LOG_EVENTS, "Returned log event count"),
                "error_count",
                    boundedInteger(0, ProjectFiles.MAX_LOG_EVENTS, "Observed ERROR/FATAL count"),
                "errors", arrayOf(logError, HopDiagnosisService.MAX_LOG_ERRORS),
                "truncated", bool("Whether log evidence was truncated"),
                "reason", boundedString(128, "Reason log evidence was unavailable")),
            List.of("available"));
    Map<String, Object> metricsEvidence =
        schema(
            fields(
                "available", bool("Whether persisted metrics were available"),
                "component_count",
                    boundedInteger(
                        0, HopDiagnosisService.MAX_METRICS, "Returned metric component count"),
                "truncated", bool("Whether metrics were truncated"),
                "components", arrayOf(componentMetricsSchema(), HopDiagnosisService.MAX_METRICS),
                "reason", boundedString(128, "Reason metrics were unavailable")),
            List.of("available"));
    Map<String, Object> metadataReference =
        schema(
            fields(
                "path",
                    boundedString(HopDiagnosisService.MAX_VALUE_LENGTH, "Metadata property path"),
                "value",
                    boundedString(
                        HopDiagnosisService.MAX_VALUE_LENGTH, "Redacted metadata reference value"),
                "redacted", bool("Whether the metadata value was redacted")),
            List.of("path", "value", "redacted"));
    Map<String, Object> parameter =
        schema(
            fields(
                "name", boundedString(HopDiagnosisService.MAX_NAME_LENGTH, "Parameter name"),
                "default",
                    boundedString(
                        HopDiagnosisService.MAX_VALUE_LENGTH, "Redacted parameter default"),
                "redacted", bool("Whether the parameter default was redacted")),
            List.of("name", "default", "redacted"));
    Map<String, Object> metadataEvidence =
        schema(
            fields(
                "available", bool("Whether definition metadata evidence was available"),
                "type", boundedString(32, "Definition type"),
                "name", boundedString(512, "Definition name"),
                "metadata_references",
                    arrayOf(metadataReference, HopDiagnosisService.MAX_METADATA_REFERENCES),
                "definition_references", stringArray(ProjectFiles.MAX_STRUCTURED_RESULTS),
                "tables", stringArray(ProjectFiles.MAX_STRUCTURED_RESULTS),
                "parameters", arrayOf(parameter, HopDiagnosisService.MAX_PARAMETERS),
                "truncated", bool("Whether definition evidence was truncated"),
                "reason", boundedString(128, "Reason definition evidence was unavailable")),
            List.of("available"));
    Map<String, Object> connection =
        schema(
            fields(
                "name", boundedString(512, "Referenced connection name"),
                "metadata_available", bool("Whether native RDBMS metadata was found")),
            List.of("name", "metadata_available"));
    Map<String, Object> connectionsEvidence =
        schema(
            fields(
                "available", bool("Whether connection references were found"),
                "references", arrayOf(connection, HopDiagnosisService.MAX_CONNECTIONS),
                "metadata_checked", bool("Whether native metadata lookup was attempted")),
            List.of("available", "references", "metadata_checked"));
    Map<String, Object> parametersEvidence =
        schema(
            fields(
                "available", bool("Whether parameter defaults were available"),
                "defaults", arrayOf(parameter, HopDiagnosisService.MAX_PARAMETERS),
                "count", boundedInteger(0, HopDiagnosisService.MAX_PARAMETERS, "Parameter count")),
            List.of("available", "defaults", "count"));
    Map<String, Object> engine = boundedObject(boundedString(512, "Redacted engine property"), 16);
    Map<String, Object> configurationEvidence =
        schema(
            fields(
                "available", bool("Whether native run configuration evidence was available"),
                "name", boundedString(512, "Run configuration name"),
                "run_configuration", boundedString(512, "Effective run configuration"),
                "engine", engine,
                "execution_info_location",
                    boundedString(
                        HopDiagnosisService.MAX_VALUE_LENGTH, "Execution information location"),
                "data_profile",
                    boundedString(HopDiagnosisService.MAX_VALUE_LENGTH, "Execution data profile"),
                "unresolved_references",
                    stringArray(HopRunConfigurationService.MAX_UNRESOLVED_REFERENCES),
                "redaction_applied", bool("Whether configuration values were redacted"),
                "reason", boundedString(128, "Reason run configuration evidence was unavailable")),
            List.of("available"));
    Map<String, Object> previousExecution =
        schema(
            fields(
                "execution_id", boundedString(256, "Previous native execution ID"),
                "status", boundedString(64, "Previous execution status"),
                "failed", bool("Previous execution failure flag"),
                "run_configuration", boundedString(512, "Previous run configuration"),
                "start_epoch_ms", boundedInteger(0, Long.MAX_VALUE, "Previous start timestamp"),
                "duration_ms", boundedInteger(0, Long.MAX_VALUE, "Previous duration")),
            List.of(
                "execution_id",
                "status",
                "failed",
                "run_configuration",
                "start_epoch_ms",
                "duration_ms"));
    Map<String, Object> previousEvidence =
        schema(
            fields(
                "available", bool("Whether previous execution evidence was available"),
                "count",
                    boundedInteger(
                        0, HopExecutionRepository.MAX_HISTORY_RESULTS, "Previous execution count"),
                "returned",
                    boundedInteger(
                        0,
                        HopDiagnosisService.MAX_PREVIOUS_EXECUTIONS,
                        "Returned previous executions"),
                "has_more", bool("Whether more previous executions exist"),
                "executions",
                    arrayOf(previousExecution, HopDiagnosisService.MAX_PREVIOUS_EXECUTIONS),
                "reason", boundedString(128, "Reason previous execution evidence was unavailable")),
            List.of("available"));
    Map<String, Object> evidence =
        schema(
            fields(
                "execution", executionEvidence,
                "logs", logsEvidence,
                "component_metrics", metricsEvidence,
                "metadata", metadataEvidence,
                "connections", connectionsEvidence,
                "parameters", parametersEvidence,
                "run_configuration", configurationEvidence,
                "previous_executions", previousEvidence),
            List.of(
                "execution",
                "logs",
                "component_metrics",
                "metadata",
                "connections",
                "parameters",
                "run_configuration",
                "previous_executions"));
    Map<String, Object> fact =
        schema(
            fields(
                "id", boundedString(128, "Stable fact identifier"),
                "source", boundedString(64, "Evidence source"),
                "name", boundedString(128, "Observed field name"),
                "value", scalar,
                "observed", bool("Whether the value was directly observed")),
            List.of("id", "source", "name", "value", "observed"));
    Map<String, Object> cause =
        schema(
            fields(
                "code", boundedString(128, "Possible cause code"),
                "confidence", enumStr("low", "medium", "high"),
                "explanation",
                    boundedString(
                        HopDiagnosisService.MAX_VALUE_LENGTH, "Explicitly unverified explanation"),
                "evidence", stringArray(16),
                "verified", bool("Always false unless separately verified by evidence")),
            List.of("code", "confidence", "explanation", "evidence", "verified"));
    Map<String, Object> recommendation =
        schema(
            fields(
                "code", boundedString(128, "Recommendation code"),
                "reason",
                    boundedString(
                        HopDiagnosisService.MAX_VALUE_LENGTH, "Non-mutating recommendation reason"),
                "tool", boundedString(128, "Suggested next MCP tool"),
                "requires_preview", bool("Whether a future mutation would require preview"),
                "auto_applied", bool("Whether any change was automatically applied")),
            List.of("code", "reason", "tool", "requires_preview", "auto_applied"));
    return toolOutputSchema(
        fields(
            "location",
                boundedString(
                    HopDiagnosisService.MAX_LOCATION_LENGTH,
                    "Native execution information location"),
            "execution_id",
                boundedString(HopDiagnosisService.MAX_EXECUTION_ID_LENGTH, "Native execution ID"),
            "path",
                boundedString(
                    HopDiagnosisService.MAX_PATH_LENGTH,
                    "Project-relative execution definition path"),
            "run_configuration", boundedString(512, "Observed execution run configuration"),
            "evidence", evidence,
            "facts", arrayOf(fact, HopDiagnosisService.MAX_FACTS),
            "possible_causes", arrayOf(cause, HopDiagnosisService.MAX_POSSIBLE_CAUSES),
            "recommendations", arrayOf(recommendation, HopDiagnosisService.MAX_RECOMMENDATIONS),
            "redaction_applied", bool("Whether evidence was redacted"),
            "evidence_complete", bool("Whether all evidence sources were available and complete"),
            "truncated", bool("Whether a bounded evidence section was truncated")),
        List.of(
            "location",
            "execution_id",
            "path",
            "run_configuration",
            "evidence",
            "facts",
            "possible_causes",
            "recommendations",
            "redaction_applied",
            "evidence_complete",
            "truncated"));
  }

  private static Map<String, Object> runConfigurationOutputSchema() {
    Map<String, Object> engine =
        schema(
            fields(
                "plugin_id", boundedString(512, "Native engine plugin ID"),
                "plugin_name", boundedString(1024, "Native engine plugin name")),
            List.of("plugin_id", "plugin_name"));
    Map<String, Object> effective =
        schema(
            fields(
                "run_configuration",
                    boundedString(
                        HopRunConfigurationService.MAX_NAME_LENGTH,
                        "Effective native run configuration"),
                "engine", engine,
                "execution_info_location",
                    boundedString(
                        HopRunConfigurationService.MAX_VALUE_LENGTH,
                        "Effective execution information location"),
                "data_profile",
                    boundedString(
                        HopRunConfigurationService.MAX_VALUE_LENGTH,
                        "Effective execution data profile")),
            List.of("run_configuration", "engine", "execution_info_location", "data_profile"));
    Map<String, Object> variable =
        schema(
            fields(
                "name", boundedString(1024, "Configuration variable name"),
                "value",
                    boundedString(
                        HopRunConfigurationService.MAX_VALUE_LENGTH,
                        "Resolved or redacted variable value"),
                "resolved", bool("Whether no variable reference remains"),
                "description",
                    boundedString(
                        HopRunConfigurationService.MAX_VALUE_LENGTH, "Variable description"),
                "redacted", bool("Whether the variable value was redacted")),
            List.of("name", "value", "resolved", "description", "redacted"));
    return toolOutputSchema(
        fields(
            "kind", enumStr("pipeline", "workflow"),
            "name",
                boundedString(HopRunConfigurationService.MAX_NAME_LENGTH, "Run configuration name"),
            "path",
                boundedString(
                    HopRunConfigurationService.MAX_PATH_LENGTH, "Project-relative definition path"),
            "run_configuration",
                boundedString(
                    HopRunConfigurationService.MAX_NAME_LENGTH,
                    "Effective native run configuration"),
            "description",
                boundedString(
                    HopRunConfigurationService.MAX_VALUE_LENGTH, "Run configuration description"),
            "execution_info_location",
                boundedString(
                    HopRunConfigurationService.MAX_VALUE_LENGTH,
                    "Execution information location name"),
            "data_profile",
                boundedString(
                    HopRunConfigurationService.MAX_VALUE_LENGTH, "Execution data profile name"),
            "default_selection", bool("Whether this is the default run configuration"),
            "engine", engine,
            "parameters",
                boundedObject(
                    boundedString(
                        HopRunConfigurationService.MAX_VALUE_LENGTH, "Redacted parameter value"),
                    HopRunConfigurationService.MAX_PARAMETERS),
            "effective_configuration", effective,
            "variables", arrayOf(variable, HopRunConfigurationService.MAX_VARIABLES),
            "unresolved_references",
                stringArray(HopRunConfigurationService.MAX_UNRESOLVED_REFERENCES),
            "variables_truncated", bool("Whether configured variables exceeded the bound"),
            "remote",
                schema(
                    fields(
                        "server", boundedString(512, "Hop server"),
                        "server_run_configuration",
                            boundedString(512, "Run configuration used on the server"),
                        "exports_resources", bool("Whether referenced files go with the run"),
                        "server_audit_location",
                            boundedString(512, "Location that the server writes, if any"),
                        "audit_readable_through",
                            arrayOf(
                                boundedString(512, "Location that reads it from here"),
                                HopRemoteSetup.MAX_READERS),
                        "unresolved_variables", stringArray(HopMetadataAuthoring.MAX_WARNINGS),
                        "can_run", bool("Whether nothing defined here keeps it from starting"),
                        "can_read_audit", bool("Whether its audit and log can be read from here"),
                        "problems", arrayOf(boundedString(1024, "What is missing"), 20)),
                    List.of(
                        "server",
                        "server_run_configuration",
                        "exports_resources",
                        "server_audit_location",
                        "audit_readable_through",
                        "unresolved_variables",
                        "can_run",
                        "can_read_audit",
                        "problems")),
            "redaction_applied", bool("Whether secret-safe projection was applied")),
        List.of(
            "kind",
            "name",
            "path",
            "run_configuration",
            "description",
            "execution_info_location",
            "data_profile",
            "default_selection",
            "engine",
            "parameters",
            "effective_configuration",
            "variables",
            "unresolved_references",
            "variables_truncated",
            "redaction_applied"));
  }

  private static Map<String, Object> liveUiStatusOutputSchema() {
    Map<String, Object> activeClients =
        Map.of(
            "type",
            "object",
            "maxProperties",
            2,
            "additionalProperties",
            boundedInteger(0, 100, "Active sessions for this client type"));
    Map<String, Object> acknowledgement =
        schema(
            fields(
                "event_id", boundedString(36, "Semantic event ID"),
                "acknowledged_at", nonNegativeInteger("Acknowledgement time in epoch milliseconds"),
                "status", boundedString(32, "Acknowledgement status"),
                "client_type", enumStr("desktop", "web"),
                "message", boundedString(512, "Sanitized acknowledgement message")),
            List.of("event_id", "acknowledged_at", "status", "client_type", "message"));
    return toolOutputSchema(
        fields(
            "available", bool("Whether a live-UI session is available"),
            "adapter", enumStr("none", "project_event_bridge"),
            "active_sessions", boundedInteger(0, 100, "Active live-UI sessions"),
            "active_clients", activeClients,
            "active_file", boundedString(4096, "Open file in the connected Web editor"),
            "other_edit_in_progress", bool("A different agent is editing within this project"),
            "transaction_id", boundedString(64, "Optional filtered mutation transaction ID"),
            "acknowledgements", arrayOf(acknowledgement, 100),
            "acknowledgement_count", boundedInteger(0, 100, "Acknowledgements returned"),
            "session_ttl_seconds", nonNegativeInteger("Live-UI session lifetime in seconds")),
        List.of("available", "adapter", "transaction_id", "acknowledgements"));
  }

  private static Map<String, Object> pluginInventoryRowSchema() {
    return schema(
        fields(
            "type", boundedString(1024, "Plugin type class"),
            "ids", stringArray(64),
            "name", boundedString(2048, "Plugin display name"),
            "description", boundedString(8192, "Plugin description"),
            "category", boundedString(1024, "Plugin category")),
        List.of("type", "ids", "name", "description", "category"));
  }

  private static Map<String, Object> capabilitiesOutputSchema() {
    Map<String, Object> operation =
        schema(
            fields(
                "operation", boundedString(64, "Semantic operation identifier"),
                "definition_kinds", arrayOf(enumStr("pipeline", "workflow"), 2),
                "required", stringArray(32),
                "optional", stringArray(32),
                "destructive", bool("Whether applying the operation changes a definition")),
            List.of("operation", "definition_kinds", "required", "optional", "destructive"));
    Map<String, Object> testCycle =
        schema(
            fields(
                "phases", arrayOf(enumStr("structural_validation", "deep_check", "execution"), 3),
                "gated", bool("Whether deep checks and execution require authorization"),
                "correction_mode", enumStr("advisory_only"),
                "auto_apply", bool("Whether generated corrections apply automatically")),
            List.of("phases", "gated", "correction_mode", "auto_apply"));
    Map<String, Object> correction =
        schema(
            fields(
                "scope", enumStr("same_mcp_session"),
                "max_retained", nonNegativeInteger("Maximum retained plans"),
                "ttl_seconds", nonNegativeInteger("Plan lifetime in seconds"),
                "single_use", bool("Whether a prepared plan can be applied once"),
                "sha256_bound", bool("Whether the plan is bound to a file hash"),
                "explicit_apply", bool("Whether applying requires a separate request"),
                "auto_apply", bool("Whether a prepared plan applies automatically")),
            List.of(
                "scope",
                "max_retained",
                "ttl_seconds",
                "single_use",
                "sha256_bound",
                "explicit_apply",
                "auto_apply"));
    return schema(
        fields(
            "product", boundedString(128, "Product name"),
            "definition_kinds", arrayOf(enumStr("pipeline", "workflow"), 2),
            "semantic_operations", arrayOf(operation, 32),
            "preview_available", bool("Whether native mutations can be previewed"),
            "apply_enabled", bool("Whether semantic mutation is authorized"),
            "transactional_write", bool("Whether writes are transactional"),
            "sha256_precondition", bool("Whether writes require file hash preconditions"),
            "native_reload_validation", bool("Whether writes are reloaded through Hop APIs"),
            "rollback", enumStr("same_mcp_session"),
            "test_cycle", testCycle,
            "correction_plans", correction,
            "live_ui_available", bool("Whether a live UI event adapter is available"),
            "live_ui_status", enumStr("connected", "headless_not_connected"),
            "live_ui_adapter", enumStr("project_event_bridge"),
            "live_ui_dirty_tab_policy", enumStr("never_overwrite"),
            "live_ui_supported_clients", arrayOf(enumStr("desktop", "web"), 2),
            "tested_hop_versions", stringArray(8)),
        List.of(
            "product",
            "definition_kinds",
            "semantic_operations",
            "preview_available",
            "apply_enabled",
            "transactional_write",
            "sha256_precondition",
            "native_reload_validation",
            "rollback",
            "test_cycle",
            "correction_plans",
            "live_ui_available",
            "live_ui_status",
            "live_ui_adapter",
            "live_ui_dirty_tab_policy",
            "live_ui_supported_clients",
            "tested_hop_versions"));
  }

  private static Map<String, Object> validationOutputSchema() {
    return toolOutputSchema(
        fields(
            "path", boundedString(4096, "Project-relative definition path"),
            "type", enumStr("pipeline", "workflow"),
            "valid", bool("Whether structural validation passed"),
            "errors", stringArray(ProjectFiles.MAX_RESULTS),
            "warnings", stringArray(ProjectFiles.MAX_RESULTS),
            "diagnostics_truncated", bool("Whether the diagnostics limit was reached"),
            "validation_level", enumStr("structural"),
            "execution_validated",
                bool("False: structural checks do not execute ETL or test connections")),
        List.of("path", "type", "valid", "errors", "warnings", "diagnostics_truncated"));
  }

  private static Map<String, Object> inspectOutputSchema() {
    Map<String, Object> component =
        schema(
            fields(
                "name", boundedString(1024, "Transform or action name"),
                "plugin", boundedString(1024, "Native Hop plugin identifier"),
                "tag", enumStr("transform", "action")),
            List.of("name", "tag"));
    Map<String, Object> hop =
        schema(
            fields(
                "from", boundedString(1024, "Hop source component"),
                "to", boundedString(1024, "Hop target component"),
                "enabled", bool("Whether this Hop edge is enabled"),
                "evaluation", bool("Workflow result required by this edge"),
                "unconditional", bool("Whether this workflow edge ignores the result"),
                "branches", routingBranchesSchema(),
                "routing_field", boundedString(256, "Switch routing field")),
            List.of("from", "to"));
    return toolOutputSchema(
        fields(
            "path", boundedString(4096, "Project-relative definition path"),
            "type", enumStr("pipeline", "workflow"),
            "name", boundedString(1024, "Definition name"),
            "components", arrayOf(component, ProjectFiles.MAX_RESULTS),
            "hops", arrayOf(hop, ProjectFiles.MAX_RESULTS),
            "components_truncated", bool("Whether the component list was truncated"),
            "hops_truncated", bool("Whether the Hop edge list was truncated"),
            "component_count", nonNegativeInteger("Returned component count"),
            "hop_count", nonNegativeInteger("Returned Hop edge count"),
            "tables", stringArray(ProjectFiles.MAX_RESULTS),
            "references", stringArray(ProjectFiles.MAX_RESULTS)),
        List.of(
            "path",
            "type",
            "name",
            "components",
            "hops",
            "components_truncated",
            "hops_truncated",
            "component_count",
            "hop_count",
            "tables",
            "references"));
  }

  private static Map<String, Object> catalogOutputSchema() {
    Map<String, Object> file =
        schema(
            fields(
                "path", boundedString(4096, "Project-relative path"),
                "kind", boundedString(32, "Recognized file kind"),
                "extension", boundedString(32, "File extension"),
                "bytes", boundedInteger(0, Long.MAX_VALUE, "File size in bytes"),
                "last_modified_epoch_ms", boundedInteger(0, Long.MAX_VALUE, "Modification time"),
                "sha256", boundedString(64, "SHA-256 digest or empty when skipped"),
                "hash_skipped", bool("Whether the content hash was skipped"),
                "hash_skip_reason", boundedString(128, "Reason the content hash was skipped")),
            List.of(
                "path",
                "kind",
                "extension",
                "bytes",
                "last_modified_epoch_ms",
                "sha256",
                "hash_skipped"));
    return toolOutputSchema(
        fields(
            "glob", boundedString(2048, "Applied project-relative glob"),
            "offset", nonNegativeInteger("First returned match offset"),
            "limit", catalogLimit("Maximum requested files"),
            "scanned",
                boundedInteger(
                    0,
                    ProjectFiles.MAX_REGULAR_FILES_EXAMINED,
                    "Regular files examined during traversal"),
            "regular_files_examined",
                boundedInteger(
                    0,
                    ProjectFiles.MAX_REGULAR_FILES_EXAMINED,
                    "Regular files examined during traversal"),
            "scanned_bytes",
                boundedInteger(0, ProjectFiles.MAX_TOTAL_SCAN_BYTES, "Bytes read for file hashes"),
            "visited",
                boundedInteger(
                    0, BoundedProjectWalker.MAX_VISITED_ENTRIES, "Directory entries visited"),
            "scan_limit_reached", bool("Whether the project scan limit was reached"),
            "count", nonNegativeInteger("Matched file count"),
            "count_complete", bool("Whether count includes the complete bounded scan"),
            "returned", boundedInteger(0, 200, "Returned file count"),
            "results_truncated", bool("Whether matching files were omitted"),
            "has_more", bool("Whether another page or scan remains"),
            "files", arrayOf(file, 200)),
        List.of(
            "glob",
            "offset",
            "limit",
            "scanned",
            "regular_files_examined",
            "scanned_bytes",
            "visited",
            "scan_limit_reached",
            "count",
            "count_complete",
            "returned",
            "results_truncated",
            "has_more",
            "files"));
  }

  private static Map<String, Object> componentTypesOutputSchema() {
    return toolOutputSchema(
        fields(
            "kind", enumStr("pipeline", "workflow"),
            "matched_component_count", nonNegativeInteger("Matching plugin count"),
            "returned_component_count", boundedInteger(0, 50, "Returned plugin count"),
            "offset",
                boundedInteger(
                    0, HopComponentAuthoring.MAX_PLUGIN_OFFSET, "First returned plugin offset"),
            "limit", boundedInteger(1, 50, "Maximum requested plugins"),
            "has_more", bool("Whether another page remains"),
            "query",
                boundedString(
                    HopComponentAuthoring.MAX_PLUGIN_QUERY_LENGTH, "Applied search query"),
            "components", arrayOf(pluginRowSchema(), 50)),
        List.of(
            "kind",
            "matched_component_count",
            "returned_component_count",
            "offset",
            "limit",
            "has_more",
            "components"));
  }

  private static Map<String, Object> componentSchemaOutputSchema() {
    Map<String, Object> property =
        schema(
            fields(
                "key", boundedString(512, "Injectable property key"),
                "description", boundedString(4096, "Translated property description"),
                "java_type", boundedString(512, "Java property type"),
                "value_type", enumStr("string", "boolean", "integer", "number", "enum"),
                "allowed_values", stringArray(128)),
            List.of("key", "description", "java_type", "value_type"));
    Map<String, Object> propertyGroup =
        schema(
            fields(
                "key", boundedString(512, "Tabular group key"),
                "description", boundedString(4096, "Translated group description"),
                "max_rows",
                    boundedInteger(
                        1, HopComponentAuthoring.MAX_ROWS_PER_GROUP, "Maximum supported rows"),
                "properties", arrayOf(property, HopComponentAuthoring.MAX_SCHEMA_PROPERTIES)),
            List.of("key", "description", "max_rows", "properties"));
    return toolOutputSchema(
        fields(
            "kind", enumStr("pipeline", "workflow"),
            "plugin", pluginRowSchema(),
            "native_injection_supported", bool("Whether native metadata injection is supported"),
            "scalar_injection_supported", bool("Whether safe scalar injection is supported"),
            "tabular_injection_supported", bool("Whether supported tabular injection is available"),
            "property_count",
                boundedInteger(
                    0, HopComponentAuthoring.MAX_SCHEMA_PROPERTIES, "Scalar property count"),
            "properties", arrayOf(property, HopComponentAuthoring.MAX_SCHEMA_PROPERTIES),
            "property_group_count",
                boundedInteger(0, HopComponentAuthoring.MAX_PROPERTY_GROUPS, "Tabular group count"),
            "property_groups", arrayOf(propertyGroup, HopComponentAuthoring.MAX_PROPERTY_GROUPS),
            "sensitive_properties_excluded", bool("Whether sensitive properties were excluded"),
            "collection_properties_excluded", bool("Whether collection properties were excluded"),
            "nested_collection_properties_excluded",
                bool("Whether nested collections were excluded"),
            "structural_properties_excluded", bool("Whether structural properties were excluded")),
        List.of(
            "kind",
            "plugin",
            "native_injection_supported",
            "scalar_injection_supported",
            "tabular_injection_supported",
            "property_count",
            "properties",
            "property_group_count",
            "property_groups",
            "sensitive_properties_excluded",
            "collection_properties_excluded",
            "nested_collection_properties_excluded",
            "structural_properties_excluded"));
  }

  private static Map<String, Object> executionOutputSchema() {
    return toolOutputSchema(
        executionResultFields(),
        List.of(
            "kind",
            "path",
            "run_configuration",
            "ok",
            "timed_out",
            "error_count",
            "status",
            "log_channel_id",
            "started_at",
            "finished_at",
            "diagnostics"));
  }

  private static Map<String, Object> executionStatusOutputSchema() {
    return toolOutputSchema(
        fields(
            "operation_id",
            boundedString(64, "Execution operation ID"),
            "path",
            boundedString(4096, "Project-relative definition path"),
            "run_configuration",
            boundedString(256, "Hop run configuration"),
            "state",
            enumStr("running", "completed", "timed_out", "failed", "stopped", "stopping"),
            "started_at",
            boundedInteger(0, Long.MAX_VALUE, "Execution start time in epoch milliseconds"),
            "active_executions",
            nonNegativeInteger("Currently active executions"),
            "native_worker_active",
            bool("Whether the connector's native worker is still active"),
            "finished_at",
            boundedInteger(0, Long.MAX_VALUE, "Execution finish time in epoch milliseconds"),
            "log_channel_id",
            boundedString(128, "Hop log channel identifier"),
            "server_object_id",
            boundedString(256, "ID that the Hop server gave to a remote run"),
            "result",
            executionResultSchema(),
            "error",
            executionErrorSchema(),
            "stop_requested",
            bool("Whether cancellation was requested"),
            "server_silent_seconds",
            nonNegativeInteger(
                "For how long the Hop server of the run does not answer; the connector keeps"
                    + " asking, and repeats a stop until the server gets it")),
        List.of(
            "operation_id",
            "path",
            "run_configuration",
            "state",
            "started_at",
            "active_executions",
            "native_worker_active"));
  }

  private static Map<String, Object> executionHistoryOutputSchema() {
    Map<String, Object> execution = executionSummarySchema();
    return toolOutputSchema(
        fields(
            "location",
                boundedString(
                    HopExecutionRepository.MAX_LOCATION_LENGTH, "Execution Information Location"),
            "path",
                boundedString(
                    HopExecutionRepository.MAX_FILTER_LENGTH, "Applied definition path filter"),
            "status", boundedString(32, "Applied execution status filter"),
            "from_epoch_ms", nonNegativeInteger("Applied start-time lower bound or zero"),
            "to_epoch_ms", nonNegativeInteger("Applied start-time upper bound or zero"),
            "offset", nonNegativeInteger("First history offset"),
            "limit",
                boundedInteger(
                    1, HopExecutionRepository.MAX_HISTORY_RESULTS, "Maximum history results"),
            "count", nonNegativeInteger("Matching executions in the bounded scan"),
            "count_complete", bool("Whether the native location was fully scanned"),
            "returned",
                boundedInteger(
                    0, HopExecutionRepository.MAX_HISTORY_RESULTS, "Executions returned"),
            "has_more", bool("Whether another history page remains"),
            "scan_truncated", bool("Whether the bounded native scan stopped early"),
            "executions", arrayOf(execution, HopExecutionRepository.MAX_HISTORY_RESULTS)),
        List.of(
            "location",
            "path",
            "status",
            "from_epoch_ms",
            "to_epoch_ms",
            "offset",
            "limit",
            "count",
            "count_complete",
            "returned",
            "has_more",
            "scan_truncated",
            "executions"));
  }

  private static Map<String, Object> executionDetailOutputSchema() {
    return toolOutputSchema(
        fields(
            "location",
                boundedString(
                    HopExecutionRepository.MAX_LOCATION_LENGTH, "Execution Information Location"),
            "execution", executionSummarySchema(),
            "state", executionStateSchema(),
            "children_count",
                boundedInteger(
                    0, HopExecutionRepository.MAX_CHILD_IDS, "Bounded immediate child count"),
            "metrics",
                arrayOf(componentMetricsSchema(), HopExecutionRepository.MAX_COMPONENT_METRICS),
            "details",
                boundedObject(
                    boundedString(4096, "Redacted native state detail"),
                    HopExecutionRepository.MAX_DETAILS),
            "errors", stringArray(HopExecutionRepository.MAX_ERRORS),
            "log_level", boundedString(32, "Log level of the execution"),
            "logging_available", bool("Whether hop_execution_log has a log to read")),
        List.of(
            "location",
            "execution",
            "state",
            "children_count",
            "metrics",
            "details",
            "errors",
            "log_level",
            "logging_available"));
  }

  private static Map<String, Object> executionLogOutputSchema() {
    return toolOutputSchema(
        fields(
            "location",
                boundedString(
                    HopExecutionRepository.MAX_LOCATION_LENGTH, "Execution Information Location"),
            "execution_id", boundedString(256, "Native execution ID"),
            "available", bool("Whether a log was stored"),
            "complete", bool("Whether the whole log fits in the size that is read"),
            "offset", nonNegativeInteger("UTF-8 byte offset of this chunk"),
            "returned_bytes",
                boundedInteger(
                    0, HopExecutionRepository.MAX_LOG_CHUNK_BYTES, "Bytes in this chunk"),
            "total_bytes", nonNegativeInteger("Bytes of the redacted log"),
            "truncated", bool("Whether more text follows"),
            "next_offset", nonNegativeInteger("Offset of the next chunk"),
            "eof", bool("Whether this chunk ends the log"),
            "text", boundedString(HopExecutionRepository.MAX_LOG_CHUNK_BYTES, "Redacted log text")),
        List.of(
            "location",
            "execution_id",
            "available",
            "complete",
            "offset",
            "returned_bytes",
            "total_bytes",
            "truncated",
            "next_offset",
            "eof",
            "text"));
  }

  private static Map<String, Object> executionChildrenOutputSchema() {
    Map<String, Object> child = new LinkedHashMap<>(executionSummarySchema());
    @SuppressWarnings("unchecked")
    Map<String, Object> childProperties = (Map<String, Object>) child.get("properties");
    childProperties.put(
        "depth",
        boundedInteger(
            1, HopExecutionRepository.MAX_CHILDREN_DEPTH, "Depth from the root execution"));
    childProperties.put(
        "via_execution_id", boundedString(256, "Native ID traversed to this child"));
    childProperties.put("relationship", enumStr("parent", "launcher"));
    @SuppressWarnings("unchecked")
    List<String> required = (List<String>) child.get("required");
    required = new ArrayList<>(required);
    required.add("depth");
    required.add("via_execution_id");
    required.add("relationship");
    child.put("required", required);
    return toolOutputSchema(
        fields(
            "location",
                boundedString(
                    HopExecutionRepository.MAX_LOCATION_LENGTH, "Execution Information Location"),
            "root_execution_id", boundedString(256, "Root execution ID"),
            "max_depth",
                boundedInteger(1, HopExecutionRepository.MAX_CHILDREN_DEPTH, "Applied depth bound"),
            "max_nodes",
                boundedInteger(1, HopExecutionRepository.MAX_CHILDREN_NODES, "Applied node bound"),
            "visited", nonNegativeInteger("Visited execution IDs"),
            "scanned",
                boundedInteger(
                    0, HopExecutionRepository.MAX_HISTORY_SCAN + 1, "Native execution IDs read"),
            "scan_truncated", bool("Whether the native execution scan hit its bound"),
            "returned",
                boundedInteger(
                    0, HopExecutionRepository.MAX_CHILDREN_NODES, "Returned child executions"),
            "truncated", bool("Whether the child traversal hit a bound"),
            "children", arrayOf(child, HopExecutionRepository.MAX_CHILDREN_NODES)),
        List.of(
            "location",
            "root_execution_id",
            "max_depth",
            "max_nodes",
            "visited",
            "scanned",
            "scan_truncated",
            "returned",
            "truncated",
            "children"));
  }

  private static Map<String, Object> executionMetricsOutputSchema() {
    return toolOutputSchema(
        fields(
            "location",
                boundedString(
                    HopExecutionRepository.MAX_LOCATION_LENGTH, "Execution Information Location"),
            "execution_id", boundedString(256, "Native execution ID"),
            "available", bool("Whether native component metrics were stored"),
            "component_count",
                boundedInteger(
                    0,
                    HopExecutionRepository.MAX_COMPONENT_METRICS,
                    "Returned component metric rows"),
            "truncated", bool("Whether component metrics exceeded the response bound"),
            "components",
                arrayOf(componentMetricsSchema(), HopExecutionRepository.MAX_COMPONENT_METRICS)),
        List.of(
            "location", "execution_id", "available", "component_count", "truncated", "components"));
  }

  private static Map<String, Object> dataProfileOutputSchema() {
    Map<String, Object> value =
        Map.of(
            "anyOf",
            List.of(
                Map.of("type", "string", "maxLength", 4096),
                Map.of("type", "number"),
                Map.of("type", "integer"),
                Map.of("type", "boolean"),
                Map.of("type", "null")));
    Map<String, Object> measure =
        schema(
            fields(
                "measure",
                    enumStr(
                        "min_value",
                        "max_value",
                        "nr_nulls",
                        "nr_non_nulls",
                        "min_length",
                        "max_length"),
                "copy", boundedString(32, "Transform copy"),
                "value", value),
            List.of("measure", "copy", "value"));
    Map<String, Object> field =
        schema(
            fields(
                "available", bool("Whether sampled rows or measures of the field are stored"),
                "observed_rows", nonNegativeInteger("Sampled rows observed for the field"),
                "nulls", nonNegativeInteger("Null values in observed stored rows"),
                "distinct", nonNegativeInteger("Observed distinct values"),
                "distinct_truncated", bool("Whether distinct counting hit its bound"),
                "complete", bool("Whether the stored data is known to be complete"),
                "min", value,
                "max", value,
                "average", value,
                "samples", arrayOf(value, HopExecutionRepository.MAX_PROFILE_SAMPLES),
                "measures", arrayOf(measure, HopExecutionRepository.MAX_PROFILE_MEASURES)),
            List.of(
                "available",
                "observed_rows",
                "nulls",
                "distinct",
                "distinct_truncated",
                "complete",
                "samples",
                "measures"));
    return toolOutputSchema(
        fields(
            "location",
                boundedString(
                    HopExecutionRepository.MAX_LOCATION_LENGTH, "Execution Information Location"),
            "execution_id", boundedString(256, "Native execution ID"),
            "transform",
                boundedString(HopExecutionRepository.MAX_FILTER_LENGTH, "Applied transform"),
            "available", bool("Whether stored execution data was available"),
            "source", enumStr("stored_execution_data"),
            "data_sets_scanned",
                boundedInteger(
                    0,
                    HopExecutionRepository.MAX_PROFILE_DATA_SETS,
                    "Bounded stored data sets inspected"),
            "rows_scanned",
                boundedInteger(
                    0, HopExecutionRepository.MAX_PROFILE_ROWS, "Bounded stored rows inspected"),
            "rows_truncated", bool("Whether stored row inspection hit its bound"),
            "stored_fields", stringArray(HopExecutionRepository.MAX_PROFILE_FIELDS),
            "fields", boundedObject(field, HopExecutionRepository.MAX_PROFILE_FIELDS)),
        List.of(
            "location",
            "execution_id",
            "transform",
            "available",
            "source",
            "data_sets_scanned",
            "rows_scanned",
            "rows_truncated",
            "stored_fields",
            "fields"));
  }

  private static Map<String, Object> executionSummarySchema() {
    return schema(
        fields(
            "execution_id", boundedString(256, "Native execution ID"),
            "path",
                boundedString(
                    4096, "Project-relative definition path or protected external marker"),
            "name", boundedString(512, "Native execution name"),
            "type", boundedString(32, "Native pipeline or workflow type"),
            "parent_id", boundedString(256, "Parent execution ID"),
            "owner_execution_id",
                boundedString(256, "Owner ID when explicitly recorded with a launcher"),
            "launched_by_id", boundedString(256, "Native component launcher ID when available"),
            "parent_relationship",
                enumStr("none", "unresolved", "launcher_only", "owner_and_launcher"),
            "run_configuration", boundedString(256, "Native run configuration name"),
            "host", boundedString(256, "Machine that ran it"),
            "server_object_id", boundedString(256, "ID that a Hop server gave to the run"),
            "registration_epoch_ms", nonNegativeInteger("Registration time"),
            "start_epoch_ms", nonNegativeInteger("Execution start time"),
            "end_epoch_ms", nonNegativeInteger("Execution end time or zero"),
            "duration_ms", nonNegativeInteger("Execution duration or zero"),
            "status",
                boundedString(
                    256, "Native execution status; unavailable when Hop recorded no state of it"),
            "failed", bool("Whether native state reports failure"),
            "active", bool("Whether native state reports an active execution"),
            "action_result", bool("What a finished action returned, which chooses its next hop")),
        List.of(
            "execution_id",
            "path",
            "name",
            "type",
            "parent_id",
            "owner_execution_id",
            "launched_by_id",
            "parent_relationship",
            "run_configuration",
            "host",
            "server_object_id",
            "registration_epoch_ms",
            "start_epoch_ms",
            "end_epoch_ms",
            "duration_ms",
            "status",
            "failed",
            "active"));
  }

  private static Map<String, Object> executionStateSchema() {
    return schema(
        fields(
            "execution_id", boundedString(256, "Native state execution ID"),
            "type", boundedString(32, "Native pipeline, workflow or component type"),
            "parent_id", boundedString(256, "Parent execution ID"),
            "name", boundedString(512, "Native state name"),
            "status", boundedString(256, "Normalized native state status"),
            "status_description", boundedString(512, "Redacted native status description"),
            "failed", bool("Native failure flag"),
            "running", bool("Native running flag"),
            "finished", bool("Native finished flag"),
            "end_epoch_ms", nonNegativeInteger("Native end time or zero"),
            "child_ids", stringArray(HopExecutionRepository.MAX_CHILD_IDS)),
        List.of(
            "execution_id",
            "type",
            "parent_id",
            "name",
            "status",
            "status_description",
            "failed",
            "running",
            "finished",
            "end_epoch_ms",
            "child_ids"));
  }

  private static Map<String, Object> componentMetricsSchema() {
    return schema(
        fields(
            "component", boundedString(512, "Native component name"),
            "copy", boundedString(128, "Native component copy"),
            "metrics",
                boundedObject(
                    boundedInteger(Long.MIN_VALUE, Long.MAX_VALUE, "Native metric value"),
                    HopExecutionRepository.MAX_METRIC_VALUES)),
        List.of("component", "copy", "metrics"));
  }

  private static Map<String, Object> boundedObject(
      Map<String, Object> valueSchema, int maxProperties) {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("type", "object");
    result.put("additionalProperties", valueSchema);
    result.put("maxProperties", maxProperties);
    return result;
  }

  private static Map<String, Object> mutationOutputSchema() {
    return toolOutputSchema(
        mutationFields(),
        List.of(
            "path",
            "kind",
            "target_exists",
            "preview",
            "applied",
            "changed",
            "old_sha256",
            "new_sha256",
            "before",
            "after",
            "changes",
            "native_reload_valid",
            "backup",
            "transaction_id",
            "rollback_available"));
  }

  private static Map<String, Object> rollbackOutputSchema() {
    return toolOutputSchema(
        fields(
            "transaction_id", boundedString(64, "Mutation transaction ID"),
            "path", boundedString(4096, "Project-relative definition path"),
            "rolled_back", bool("Whether the mutation was rolled back"),
            "restored_existing_file", bool("Whether rollback restored a prior file"),
            "restored_sha256", boundedString(64, "Restored definition SHA-256"),
            "atomic_replace_used", bool("Whether the filesystem supported atomic replacement"),
            "semantic_event_published", bool("Whether a semantic UI event was accepted")),
        List.of(
            "transaction_id",
            "path",
            "rolled_back",
            "restored_existing_file",
            "restored_sha256",
            "atomic_replace_used",
            "semantic_event_published"));
  }

  private static Map<String, Object> correctionPlanOutputSchema() {
    return toolOutputSchema(
        fields(
            "plan_id",
            boundedString(64, "Session correction plan ID"),
            "plan_sha256",
            boundedString(64, "Immutable plan SHA-256"),
            "state",
            enumStr("prepared"),
            "path",
            boundedString(4096, "Project-relative definition path"),
            "kind",
            enumStr("pipeline", "workflow"),
            "target_exists",
            bool("Whether a definition existed when the plan was prepared"),
            "bound_sha256",
            boundedString(64, "SHA-256 of the original definition or empty"),
            "operation_count",
            boundedInteger(0, HopDefinitionMutator.MAX_OPERATIONS, "Number of operations"),
            "created_at",
            boundedString(64, "Creation time in RFC 3339 format"),
            "expires_at",
            boundedString(64, "Expiry time in RFC 3339 format"),
            "single_use",
            bool("Whether the correction plan can be applied once"),
            "auto_apply",
            bool("Whether the correction plan applies automatically"),
            "presentation",
            presentationOutputSchema(),
            "preview",
            mutationSuccessSchema()),
        List.of(
            "plan_id",
            "plan_sha256",
            "state",
            "path",
            "kind",
            "target_exists",
            "bound_sha256",
            "operation_count",
            "created_at",
            "expires_at",
            "single_use",
            "auto_apply",
            "preview"));
  }

  private static Map<String, Object> correctionPlanApplyOutputSchema() {
    return toolOutputSchema(
        fields(
            "plan_id", boundedString(64, "Session correction plan ID"),
            "plan_sha256", boundedString(64, "Immutable plan SHA-256"),
            "state", enumStr("applied"),
            "path", boundedString(4096, "Project-relative definition path"),
            "kind", enumStr("pipeline", "workflow"),
            "target_exists", bool("Whether a definition existed when the plan was prepared"),
            "bound_sha256", boundedString(64, "SHA-256 of the original definition or empty"),
            "operation_count",
                boundedInteger(0, HopDefinitionMutator.MAX_OPERATIONS, "Number of operations"),
            "created_at", boundedString(64, "Creation time in RFC 3339 format"),
            "expires_at", boundedString(64, "Expiry time in RFC 3339 format"),
            "single_use", bool("Whether the correction plan can be applied once"),
            "auto_apply", bool("Whether the correction plan applies automatically"),
            "presentation", presentationOutputSchema(),
            "mutation", mutationSuccessSchema()),
        List.of(
            "plan_id",
            "plan_sha256",
            "state",
            "path",
            "kind",
            "target_exists",
            "bound_sha256",
            "operation_count",
            "created_at",
            "expires_at",
            "single_use",
            "auto_apply",
            "mutation"));
  }

  private static Map<String, Object> correctionPlanStatusOutputSchema() {
    Map<String, Object> auditEvent =
        schema(
            fields(
                "timestamp", boundedString(64, "Audit timestamp in RFC 3339 format"),
                "event", enumStr("prepared", "applied", "failed", "superseded", "cancelled"),
                "message",
                    boundedString(
                        SensitiveData.MAX_SANITIZED_TEXT_LENGTH, "Sanitized audit message")),
            List.of("timestamp", "event", "message"));
    return toolOutputSchema(
        fields(
            "plan_id", boundedString(64, "Session correction plan ID"),
            "plan_sha256", boundedString(64, "Immutable plan SHA-256"),
            "state", enumStr("prepared", "applied", "failed", "superseded", "cancelled"),
            "path", boundedString(4096, "Project-relative definition path"),
            "kind", enumStr("pipeline", "workflow"),
            "target_exists", bool("Whether a definition existed when the plan was prepared"),
            "bound_sha256", boundedString(64, "SHA-256 of the original definition or empty"),
            "operation_count",
                boundedInteger(0, HopDefinitionMutator.MAX_OPERATIONS, "Number of operations"),
            "created_at", boundedString(64, "Creation time in RFC 3339 format"),
            "expires_at", boundedString(64, "Expiry time in RFC 3339 format"),
            "single_use", bool("Whether the correction plan can be applied once"),
            "auto_apply", bool("Whether the correction plan applies automatically"),
            "presentation", presentationOutputSchema(),
            "audit", arrayOf(auditEvent, 10)),
        List.of(
            "plan_id",
            "plan_sha256",
            "state",
            "path",
            "kind",
            "target_exists",
            "bound_sha256",
            "operation_count",
            "created_at",
            "expires_at",
            "single_use",
            "auto_apply",
            "audit"));
  }

  private static Map<String, Object> presentationOutputSchema() {
    return schema(
        fields(
            "mode",
            enumStr("guided", "instant", "result_only"),
            "async",
            bool("The model need not wait for GUI playback"),
            "ui_notified",
            bool("Whether a visual packet was delivered to the bridge"),
            "presentation_id",
            boundedString(36, "Stable visual draft ID"),
            "revision",
            boundedInteger(1, 100, "Visual draft revision")),
        List.of("mode", "async", "ui_notified", "presentation_id", "revision"));
  }

  private static Map<String, Object> executionResultFields() {
    return fields(
        "kind", enumStr("pipeline", "workflow"),
        "path", boundedString(4096, "Project-relative definition path"),
        "run_configuration", boundedString(256, "Hop run configuration"),
        "ok", bool("Whether execution succeeded"),
        "timed_out", bool("Whether execution reached its timeout"),
        "error_count",
            boundedInteger(-1, Long.MAX_VALUE, "Hop error count; -1 means unavailable at timeout"),
        "status", boundedString(256, "Hop execution status"),
        "log_channel_id", boundedString(128, "Hop log channel identifier"),
        "started_at",
            boundedInteger(0, Long.MAX_VALUE, "Execution start time in epoch milliseconds"),
        "finished_at",
            boundedInteger(0, Long.MAX_VALUE, "Execution finish time in epoch milliseconds"),
        "diagnostics", boundedString(512, "Pointer to bounded Hop log output"),
        "operation_id",
            boundedString(
                64, "Operation that follows the run, when its Hop server stopped answering"),
        "remote",
            schema(
                fields(
                    "server", boundedString(512, "Hop server that ran it"),
                    "server_run_configuration",
                        boundedString(512, "Run configuration used on the server"),
                    "server_object_id", boundedString(256, "ID that the server gave to the run"),
                    "audit_location",
                        boundedString(512, "Location that reads the audit of the server, if any"),
                    "audit_execution_id",
                        boundedString(256, "Execution ID in that location, if found"),
                    "problems",
                        arrayOf(boundedString(1024, "What could not be known or read"), 20)),
                List.of(
                    "server",
                    "server_run_configuration",
                    "server_object_id",
                    "audit_location",
                    "audit_execution_id",
                    "problems")));
  }

  private static Map<String, Object> executionResultSchema() {
    return schema(
        executionResultFields(),
        List.of(
            "kind",
            "path",
            "run_configuration",
            "ok",
            "timed_out",
            "error_count",
            "status",
            "log_channel_id",
            "started_at",
            "finished_at",
            "diagnostics"));
  }

  private static Map<String, Object> executionErrorSchema() {
    return schema(
        fields(
            "error", boundedString(128, "Execution exception type"),
            "message", boundedString(4096, "Sanitized execution error message")),
        List.of("error", "message"));
  }

  private static Map<String, Object> mutationFields() {
    return fields(
        "path", boundedString(4096, "Project-relative definition path"),
        "kind", enumStr("pipeline", "workflow"),
        "target_exists", bool("Whether a definition existed before preview"),
        "preview", bool("Whether this response is preview only"),
        "applied", bool("Whether the definition was written"),
        "changed", bool("Whether serialized definition content differs"),
        "old_sha256", boundedString(64, "Previous definition SHA-256"),
        "new_sha256", boundedString(64, "Proposed definition SHA-256"),
        "before", definitionSummarySchema(),
        "after", definitionSummarySchema(),
        "changes", arrayOf(semanticChangeSchema(), HopDefinitionMutator.MAX_OPERATIONS),
        "native_reload_valid", bool("Whether native Hop reload validation succeeded"),
        "backup", enumStr("", "protected"),
        "transaction_id", boundedString(64, "Rollback transaction ID or empty when not applied"),
        "rollback_available", bool("Whether rollback is available in this session"),
        "expires_at", boundedString(64, "Rollback transaction expiry time in RFC 3339 format"),
        "atomic_replace_used", bool("Whether the filesystem supported atomic replacement"),
        "semantic_event_published", bool("Whether a semantic UI event was accepted"));
  }

  private static Map<String, Object> mutationSuccessSchema() {
    return schema(
        mutationFields(),
        List.of(
            "path",
            "kind",
            "target_exists",
            "preview",
            "applied",
            "changed",
            "old_sha256",
            "new_sha256",
            "before",
            "after",
            "changes",
            "native_reload_valid",
            "backup",
            "transaction_id",
            "rollback_available"));
  }

  private static Map<String, Object> definitionSummarySchema() {
    return schema(
        fields(
            "name", boundedString(1024, "Definition name"),
            "description_present", bool("Whether a description is set"),
            "component_count", nonNegativeInteger("Transform or action count"),
            "hop_count", nonNegativeInteger("Hop edge count")),
        List.of("name", "description_present", "component_count", "hop_count"));
  }

  private static Map<String, Object> semanticChangeSchema() {
    Map<String, Object> item =
        schema(
            fields(
                "operation",
                enumStr(HopSemanticCapabilities.OPERATION_NAMES.toArray(String[]::new))),
            List.of("operation"));
    item.put("additionalProperties", boundedChangeValueSchema());
    item.put("maxProperties", 8);
    return item;
  }

  private static Map<String, Object> boundedChangeValueSchema() {
    Map<String, Object> scalar =
        Map.of(
            "anyOf",
            List.of(
                boundedString(8192, "Semantic change value"),
                boundedInteger(-1_000_000_000L, 1_000_000_000L, "Numeric semantic change value"),
                bool("Boolean semantic change value"),
                Map.of("type", "null")));
    Map<String, Object> object = new LinkedHashMap<>();
    object.put("type", "object");
    object.put("additionalProperties", scalar);
    object.put("maxProperties", HopComponentAuthoring.MAX_PROPERTIES);
    Map<String, Object> rowObject = new LinkedHashMap<>();
    rowObject.put("type", "object");
    rowObject.put("additionalProperties", scalar);
    rowObject.put("maxProperties", HopComponentAuthoring.MAX_PROPERTIES);
    Map<String, Object> array = new LinkedHashMap<>();
    array.put("type", "array");
    array.put("items", Map.of("anyOf", List.of(scalar, rowObject)));
    array.put("maxItems", HopComponentAuthoring.MAX_ROWS_PER_GROUP);
    Map<String, Object> objectValues = new LinkedHashMap<>();
    objectValues.put("type", "object");
    objectValues.put("additionalProperties", Map.of("anyOf", List.of(scalar, array)));
    objectValues.put("maxProperties", HopComponentAuthoring.MAX_PROPERTIES);
    return Map.of("anyOf", List.of(scalar, object, array, objectValues));
  }

  private static Map<String, Object> pluginRowSchema() {
    return schema(
        fields(
            "id",
                boundedString(
                    HopComponentAuthoring.MAX_PLUGIN_ID_OUTPUT_LENGTH, "Canonical Hop plugin ID"),
            "ids",
                arrayOf(
                    boundedString(
                        HopComponentAuthoring.MAX_PLUGIN_ID_VALUE_LENGTH, "Hop plugin ID"),
                    HopComponentAuthoring.MAX_PLUGIN_IDS),
            "name",
                boundedString(HopComponentAuthoring.MAX_PLUGIN_NAME_LENGTH, "Plugin display name"),
            "description",
                boundedString(
                    HopComponentAuthoring.MAX_PLUGIN_DESCRIPTION_LENGTH, "Plugin description"),
            "category",
                boundedString(HopComponentAuthoring.MAX_PLUGIN_CATEGORY_LENGTH, "Plugin category")),
        List.of("id", "ids", "name", "description", "category"));
  }

  private static Map<String, Object> toolOutputSchema(
      Map<String, Object> properties, List<String> required) {
    return schema(properties, required);
  }

  private static Map<String, Object> errorAwareOutputSchema(Map<String, Object> success) {
    Map<String, Object> error =
        schema(
            fields(
                "code", boundedString(64, "Stable error code"),
                "category",
                    enumStr(
                        "VALIDATION",
                        "AUTHORIZATION",
                        "NOT_FOUND",
                        "CONFLICT",
                        "PRECONDITION_FAILED",
                        "TIMEOUT",
                        "EXECUTION",
                        "UNSUPPORTED",
                        "SECURITY",
                        "INTERNAL"),
                "message", boundedString(1000, "Safe, actionable error message"),
                "retryable", bool("Whether retrying without changes may succeed")),
            List.of("code", "category", "message", "retryable"));
    Map<String, Object> result = new LinkedHashMap<>();
    Map<String, Object> successBranch = new LinkedHashMap<>(success);
    Object definitions = successBranch.remove("$defs");
    result.put("type", "object");
    result.put("oneOf", List.of(successBranch, error));
    if (definitions != null) result.put("$defs", definitions);
    return result;
  }

  private static Map<String, Object> boundedInteger(
      long minimum, long maximum, String description) {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("type", "integer");
    result.put("description", description);
    result.put("minimum", minimum);
    result.put("maximum", maximum);
    return result;
  }

  private static Map<String, Object> stringArray(int maxItems) {
    return arrayOf(boundedString(4096, "Bounded string value"), maxItems);
  }

  private static Map<String, Object> arrayOf(Map<String, Object> item, int maxItems) {
    return Map.of("type", "array", "items", item, "maxItems", maxItems);
  }

  private static Map<String, Object> fields(Object... nameAndSchemas) {
    if (nameAndSchemas.length % 2 != 0)
      throw new IllegalArgumentException("Schema fields must be key/value pairs");
    Map<String, Object> result = new LinkedHashMap<>();
    for (int i = 0; i < nameAndSchemas.length; i += 2) {
      result.put((String) nameAndSchemas[i], nameAndSchemas[i + 1]);
    }
    return result;
  }

  private static Map<String, Object> boundedString(int maxLength, String description) {
    Map<String, Object> result = new LinkedHashMap<>(str(description));
    result.put("maxLength", maxLength);
    return result;
  }

  private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("type", "object");
    out.put("properties", properties);
    out.put("additionalProperties", false);
    if (!required.isEmpty()) out.put("required", required);
    return out;
  }

  private static Map<String, Object> str(String d) {
    return Map.of("type", "string", "description", d);
  }

  private static Map<String, Object> integer(String d) {
    return Map.of("type", "integer", "description", d, "minimum", 1, "maximum", 50);
  }

  private static Map<String, Object> enumStr(String... v) {
    return Map.of("type", "string", "enum", List.of(v));
  }

  private static Map<String, Object> nonNegativeInteger(String d) {
    return Map.of("type", "integer", "description", d, "minimum", 0, "maximum", Long.MAX_VALUE);
  }

  private static Map<String, Object> catalogLimit(String d) {
    return Map.of("type", "integer", "description", d, "minimum", 1, "maximum", 200);
  }

  private static Map<String, Object> bool(String d) {
    return Map.of("type", "boolean", "description", d);
  }

  private static Map<String, Object> executionTimeout(String d) {
    return Map.of(
        "type",
        "integer",
        "description",
        d,
        "minimum",
        1,
        "maximum",
        HopNative.MAX_EXECUTION_TIMEOUT_SECONDS);
  }

  private static Map<String, Object> logCursor(String d) {
    return boundedInteger(-1, Integer.MAX_VALUE, d);
  }

  private static Map<String, Object> stringMapSchema(String d) {
    return Map.of(
        "type",
        "object",
        "description",
        d,
        "additionalProperties",
        boundedString(2048, "Header value"),
        "propertyNames",
        Map.of("type", "string", "maxLength", 128),
        "maxProperties",
        100);
  }

  private static Map<String, Object> operationsSchema() {
    Map<String, Object> item =
        schema(
            Map.ofEntries(
                Map.entry(
                    "operation",
                    enumStr(HopSemanticCapabilities.OPERATION_NAMES.toArray(String[]::new))),
                Map.entry(
                    "value",
                    boundedString(
                        8192, "Value for set_name/set_description or add_parameter default")),
                Map.entry(
                    "plugin_id",
                    boundedString(
                        HopComponentAuthoring.MAX_PLUGIN_ID_LENGTH,
                        "Native Hop plugin ID for add_component")),
                Map.entry(
                    "name",
                    boundedString(
                        HopComponentAuthoring.MAX_COMPONENT_NAME_LENGTH,
                        "New transform/action name for add_component")),
                Map.entry(
                    "properties",
                    componentPropertiesSchema(
                        "Safe scalar properties returned by hop_component_schema")),
                Map.entry("property_groups", componentPropertyGroupsSchema()),
                Map.entry(
                    "distribute",
                    bool(
                        "Pipeline add/update_component only: true distributes rows; false copies to every outgoing hop")),
                Map.entry("component", boundedString(1024, "Existing transform/action name")),
                Map.entry("new_name", boundedString(1024, "New transform/action name")),
                Map.entry("from", boundedString(1024, "Hop source component")),
                Map.entry("to", boundedString(1024, "Hop target component")),
                Map.entry("enabled", bool("Desired hop state")),
                Map.entry("x", coordinate("Canvas X coordinate")),
                Map.entry("y", coordinate("Canvas Y coordinate")),
                Map.entry("evaluation", bool("Workflow hop success/failure evaluation")),
                Map.entry("unconditional", bool("Workflow hop unconditional state"))),
            List.of("operation"));
    return Map.of(
        "type",
        "array",
        "description",
        "Ordered native semantic mutation operations; finish new flows with auto_layout to arrange the canvas without changing routing",
        "items",
        item,
        "maxItems",
        HopDefinitionMutator.MAX_OPERATIONS);
  }

  private static Map<String, Object> coordinate(String d) {
    return Map.of("type", "integer", "description", d, "minimum", 0, "maximum", 1_000_000);
  }

  private static Map<String, Object> componentPropertiesSchema(String d) {
    return Map.of(
        "type",
        "object",
        "description",
        d,
        "additionalProperties",
        boundedScalarInputSchema(),
        "propertyNames",
        boundedString(HopComponentAuthoring.MAX_PLUGIN_ID_LENGTH, "Native component property key"),
        "maxProperties",
        HopComponentAuthoring.MAX_PROPERTIES);
  }

  private static Map<String, Object> boundedScalarInputSchema() {
    return Map.of(
        "anyOf",
        List.of(
            boundedString(8192, "Native component property text"),
            Map.of("type", "number", "minimum", -1_000_000_000L, "maximum", 1_000_000_000L),
            bool("Native component property boolean")));
  }

  private static Map<String, Object> componentPropertyGroupsSchema() {
    Map<String, Object> row =
        Map.of(
            "type",
            "object",
            "additionalProperties",
            boundedScalarInputSchema(),
            "propertyNames",
            boundedString(
                HopComponentAuthoring.MAX_PLUGIN_ID_LENGTH, "Native component row property key"),
            "minProperties",
            1,
            "maxProperties",
            HopComponentAuthoring.MAX_PROPERTIES);
    return Map.of(
        "type",
        "object",
        "description",
        "Tabular property groups returned by hop_component_schema",
        "additionalProperties",
        Map.of(
            "type",
            "array",
            "minItems",
            1,
            "maxItems",
            HopComponentAuthoring.MAX_ROWS_PER_GROUP,
            "items",
            row),
        "propertyNames",
        boundedString(
            HopComponentAuthoring.MAX_PLUGIN_ID_LENGTH, "Native component property group key"),
        "maxProperties",
        HopComponentAuthoring.MAX_PROPERTY_GROUPS);
  }

  private static Map<String, Object> headersSchema() {
    return Map.of(
        "type",
        "object",
        "description",
        "Optional request headers; authentication headers are managed by MCP.",
        "additionalProperties",
        boundedString(2048, "Request header value"),
        "propertyNames",
        Map.of("type", "string", "maxLength", 128),
        "maxProperties",
        32);
  }

  private static Map<String, String> headers(Object value) {
    if (value == null) return Map.of();
    if (!(value instanceof Map<?, ?> map))
      throw new IllegalArgumentException("headers must be an object");
    if (map.size() > 32) throw new IllegalArgumentException("headers cannot exceed 32 entries");
    Map<String, String> out = new LinkedHashMap<>();
    for (Map.Entry<?, ?> entry : map.entrySet()) {
      if (entry.getKey() == null || entry.getValue() == null)
        throw new IllegalArgumentException("headers cannot contain null keys or values");
      String key = String.valueOf(entry.getKey());
      String headerValue = String.valueOf(entry.getValue());
      if (key.length() > 128 || headerValue.length() > 2048)
        throw new IllegalArgumentException("header names and values exceed their size limits");
      out.put(key, headerValue);
    }
    return out;
  }

  private static Map<String, String> stringMap(Object value, String name) {
    if (value == null) return Map.of();
    if (!(value instanceof Map<?, ?> map))
      throw new IllegalArgumentException(name + " must be an object");
    if (map.size() > 100) throw new IllegalArgumentException(name + " cannot exceed 100 entries");
    Map<String, String> out = new LinkedHashMap<>();
    for (Map.Entry<?, ?> entry : map.entrySet()) {
      if (entry.getKey() == null
          || String.valueOf(entry.getKey()).isBlank()
          || entry.getValue() == null)
        throw new IllegalArgumentException(
            name + " must contain non-empty names and non-null values");
      out.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
    }
    return out;
  }

  private static Map<String, Object> object(Object value, String name) {
    if (!(value instanceof Map<?, ?> map))
      throw new IllegalArgumentException(name + " must be an object");
    Map<String, Object> out = new LinkedHashMap<>();
    map.forEach((key, item) -> out.put(String.valueOf(key), item));
    return out;
  }

  private static List<String> strings(Object value, String name) {
    if (!(value instanceof List<?> list))
      throw new IllegalArgumentException(name + " must be an array");
    if (list.size() > HopExecutionRepository.MAX_PROFILE_FIELDS)
      throw new IllegalArgumentException(
          name + " cannot exceed " + HopExecutionRepository.MAX_PROFILE_FIELDS + " entries");
    List<String> result = new ArrayList<>();
    for (Object item : list) {
      if (item == null || String.valueOf(item).isBlank())
        throw new IllegalArgumentException(name + " must contain non-empty strings");
      result.add(String.valueOf(item));
    }
    return result;
  }

  private static List<Map<String, Object>> expectedFields(Object value) {
    if (!(value instanceof List<?> list))
      throw new IllegalArgumentException("expected must be an array");
    if (list.size() > HopSchemaCompareService.MAX_FIELDS)
      throw new IllegalArgumentException(
          "expected cannot exceed " + HopSchemaCompareService.MAX_FIELDS + " fields");
    List<Map<String, Object>> result = new ArrayList<>();
    for (Object item : list) {
      if (!(item instanceof Map<?, ?> map))
        throw new IllegalArgumentException("each expected field must be an object");
      Map<String, Object> field = new LinkedHashMap<>();
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        if (entry.getKey() == null)
          throw new IllegalArgumentException("expected field keys cannot be null");
        field.put(String.valueOf(entry.getKey()), entry.getValue());
      }
      result.add(field);
    }
    return result;
  }

  private static List<Map<String, Object>> operations(Object value) {
    if (!(value instanceof List<?> list))
      throw new IllegalArgumentException("operations must be an array");
    if (list.size() > HopDefinitionMutator.MAX_OPERATIONS)
      throw new IllegalArgumentException(
          "operations cannot exceed " + HopDefinitionMutator.MAX_OPERATIONS + " entries");
    List<Map<String, Object>> out = new java.util.ArrayList<>();
    for (Object item : list) {
      if (!(item instanceof Map<?, ?> map))
        throw new IllegalArgumentException("each operation must be an object");
      Map<String, Object> operation = new LinkedHashMap<>();
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        if (entry.getKey() == null)
          throw new IllegalArgumentException("operation keys cannot be null");
        operation.put(String.valueOf(entry.getKey()), entry.getValue());
      }
      out.add(operation);
    }
    return out;
  }

  private static boolean boolValue(Object value) {
    if (value == null) return false;
    if (value instanceof Boolean bool) return bool;
    if (value instanceof String text
        && ("true".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text)))
      return Boolean.parseBoolean(text);
    throw new IllegalArgumentException("boolean value expected");
  }

  private static boolean boolDefault(Map<String, Object> values, String key, boolean fallback) {
    return values.containsKey(key) ? boolValue(values.get(key)) : fallback;
  }

  private static String s(Map<String, Object> a, String k) {
    Object v = a.get(k);
    if (v == null || String.valueOf(v).isBlank())
      throw new IllegalArgumentException(k + " is required");
    return String.valueOf(v);
  }

  private static String sDefault(Map<String, Object> a, String k, String d) {
    Object v = a.get(k);
    return v == null ? d : String.valueOf(v);
  }

  private static int iDefault(Map<String, Object> a, String k, int d) {
    Object v = a.get(k);
    if (v == null) return d;
    if (v instanceof Number n) return n.intValue();
    return Integer.parseInt(String.valueOf(v));
  }

  private static Long longDefault(Map<String, Object> a, String k) {
    Object v = a.get(k);
    if (v == null) return null;
    if (v instanceof Number n) return n.longValue();
    return Long.parseLong(String.valueOf(v));
  }

  @Override
  public void close() {
    try {
      if (server != null) server.closeGracefully();
      if (httpServer != null) httpServer.close();
    } finally {
      service.close();
    }
  }

  private static final class TrackingInputStream extends FilterInputStream {
    private final CountDownLatch eof = new CountDownLatch(1);

    TrackingInputStream(InputStream in) {
      super(in);
    }

    @Override
    public int read() throws IOException {
      int r = super.read();
      if (r < 0) eof.countDown();
      return r;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      int r = super.read(b, off, len);
      if (r < 0) eof.countDown();
      return r;
    }

    @Override
    public void close() throws IOException {
      try {
        super.close();
      } finally {
        eof.countDown();
      }
    }

    void awaitEof() throws InterruptedException {
      eof.await();
    }
  }
}
