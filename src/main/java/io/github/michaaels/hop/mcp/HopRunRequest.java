package io.github.michaaels.hop.mcp;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.apache.hop.core.logging.LogLevel;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.metadata.api.IHopMetadataProvider;

/**
 * One run that a client asks for.
 *
 * @param logLevel how much to log, or null for what Hop does by default
 * @param hopServers whether a Remote run configuration is allowed
 * @param audits finds the audit record of a run on a Hop server
 */
record HopRunRequest(
    Path file,
    IVariables variables,
    IHopMetadataProvider metadataProvider,
    String runConfiguration,
    Map<String, String> parameters,
    int timeoutSeconds,
    LogLevel logLevel,
    boolean hopServers,
    AuditFinder audits) {

  @FunctionalInterface
  interface AuditFinder {
    /**
     * The id of the execution that a server registered for one of its runs, or an empty text. Waits
     * up to a time for the audit of the run to be closed.
     */
    String find(String location, String serverObjectId, Duration wait) throws Exception;
  }

  boolean isPipeline() {
    return hasExtension(".hpl");
  }

  boolean isWorkflow() {
    return hasExtension(".hwf");
  }

  private boolean hasExtension(String extension) {
    return file.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(extension);
  }
}
