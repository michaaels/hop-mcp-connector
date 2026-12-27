package io.github.michaaels.hop.mcp;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.hop.core.encryption.Encr;
import org.apache.hop.core.logging.LogChannel;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.execution.ExecutionInfoLocation;
import org.apache.hop.execution.local.FileExecutionInfoLocation;
import org.apache.hop.metadata.serializer.json.JsonMetadataProvider;
import org.apache.hop.metadata.serializer.multi.MultiMetadataProvider;
import org.apache.hop.server.HopServerMeta;
import org.apache.hop.www.HopServerConfig;
import org.apache.hop.www.PipelineMap;
import org.apache.hop.www.WebServer;
import org.apache.hop.www.WorkflowMap;

/** A real Hop server in this process, with its own metadata. Hop must be initialized first. */
final class HopServerFixture implements AutoCloseable {
  static final String PASSWORD = "server-fixture-password";

  final int port;
  private final Path home;
  private final MultiMetadataProvider metadata;
  private final PipelineMap pipelines = new PipelineMap();
  private final WorkflowMap workflows = new WorkflowMap();
  private final WebServer server;

  HopServerFixture(Path home) throws Exception {
    this.home = home;
    this.port = freePort();
    Variables variables = new Variables();
    variables.initializeFrom(null);
    metadata = provider(home.resolve("metadata"), variables);
    HopServerConfig config =
        new HopServerConfig(new HopServerMeta("test", "127.0.0.1", "" + port, "cluster", PASSWORD));
    config.setVariables(variables);
    config.setMetadataProvider(metadata);
    pipelines.setHopServerConfig(config);
    workflows.setHopServerConfig(config);
    server = new WebServer(new LogChannel("Test"), pipelines, workflows, "127.0.0.1", port);
    server.start();
  }

  /** The metadata of this server, as a client would send it. */
  Map<String, Object> asMetadata(String password) {
    return serverMetadata(port, password);
  }

  static Map<String, Object> serverMetadata(int port, String password) {
    return Map.of(
        "hostname", "127.0.0.1", "port", port, "username", "cluster", "password", password);
  }

  /** An audit location in a folder of the server. */
  Map<String, Object> folder(String name) {
    return Map.of(
        "dataLoggingInterval",
        500,
        "executionInfoLocation",
        Map.of("local-folder", Map.of("rootFolder", home.resolve(name).toString())));
  }

  /** The folder of an audit location that the server has, or null when it does not have it. */
  String auditFolder(String name) throws Exception {
    ExecutionInfoLocation location = metadata.getSerializer(ExecutionInfoLocation.class).load(name);
    return location == null
        ? null
        : ((FileExecutionInfoLocation) location.getExecutionInfoLocation()).getRootFolder();
  }

  /** The pipelines and workflows that go on. A workflow does until what it runs ended. */
  long running() {
    return pipelines.getPipelineObjects().stream()
            .filter(entry -> pipelines.getPipeline(entry).isRunning())
            .count()
        + workflows.getWorkflowObjects().stream()
            .filter(entry -> workflows.getWorkflow(entry).isActive())
            .count();
  }

  static MultiMetadataProvider provider(Path folder, IVariables variables) {
    return new MultiMetadataProvider(
        Encr.getEncoder(),
        new ArrayList<>(
            List.of(new JsonMetadataProvider(Encr.getEncoder(), folder.toString(), variables))),
        variables);
  }

  static int freePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      return socket.getLocalPort();
    }
  }

  @Override
  public void close() throws Exception {
    server.stop();
  }
}
