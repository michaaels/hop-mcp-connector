package io.github.michaaels.hop.mcp;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.logging.HopLogStore;
import org.apache.hop.core.logging.LogLevel;
import org.apache.hop.core.logging.LoggingObject;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.pipeline.PipelineMeta;
import org.apache.hop.pipeline.config.PipelineRunConfiguration;
import org.apache.hop.pipeline.engine.PipelineEngineFactory;
import org.apache.hop.pipeline.engines.remote.RemotePipelineEngine;
import org.apache.hop.www.HopServerPipelineStatus;

/** Hop's remote pipeline engine, followed by {@link HopRemoteRun}. */
final class HopRemotePipeline extends RemotePipelineEngine implements HopRemoteRun.Engine {
  private HopServerClient client;
  private boolean asksToStart;
  private boolean startedOnServer;

  /** Prepares the engine as {@link PipelineEngineFactory} does for the ones it creates. */
  static HopRemotePipeline create(
      HopRunRequest request,
      PipelineRunConfiguration configuration,
      PipelineMeta meta,
      HopServerClient client)
      throws HopException {
    IVariables variables = new Variables();
    variables.copyFrom(request.variables());
    configuration.applyToVariables(variables);
    configuration.getEngineRunConfiguration().copyFrom(variables);

    HopRemotePipeline engine = new HopRemotePipeline();
    engine.client = client;
    engine.setPluginId(configuration.getEngineRunConfiguration().getEnginePluginId());
    engine.setPipelineRunConfiguration(configuration);
    engine.setPipelineMeta(meta);
    // Hop gives the log of an earlier run to another with the same parent, or with none.
    engine.setParent(new LoggingObject("ApacheHopMCP " + UUID.randomUUID()));
    engine.initializeFrom(variables);
    meta.setInternalHopVariables(engine);
    engine.copyParametersFromDefinitions(meta);
    PipelineEngineFactory.applyVariableDefinitions(
        engine, configuration.getConfigurationVariables());
    engine.setMetadataProvider(request.metadataProvider());
    meta.setMetadataProvider(request.metadataProvider());
    engine.setLogLevel(request.logLevel() == null ? LogLevel.BASIC : request.logLevel());
    HopNative.applyParameters(engine, request.parameters());
    engine.activateParameters(engine);
    return engine;
  }

  @Override
  public HopRemoteRun.Outcome run(HopRunProgress progress, HopExecutionLifecycle lifecycle)
      throws Exception {
    try {
      prepareExecution();
      // While it prepares, Hop copies the first lines as one text, which hop_logs would cut short.
      HopLogStore.discardLines(getLogChannelId(), false);
      lastLogLineNr = 0;
      logChannel.logBasic("Running on Hop server '" + hopServer.getName() + "'");
      progress.startedOnServer(getLogChannelId(), containerId);
      lifecycle.checkCancellation();
      startThreads();
      return HopRemoteRun.follow(
          this::status,
          lastLogLineNr,
          logChannel,
          remotePipelineRunConfiguration,
          this,
          progress,
          lifecycle);
    } catch (InterruptedException cancelled) {
      // Whoever cancels tells the server, unless the run was only just starting there.
      if (startedOnServer) HopRemoteRun.stop(this::stopOnServer, progress);
      throw cancelled;
    } finally {
      if (containerId != null && !startedOnServer) discard(progress);
    }
  }

  @Override
  public void startThreads() throws HopException {
    asksToStart = true;
    super.startThreads();
    startedOnServer = true;
    // Hop polls with a timer that dies on the first failure and outlives a run that is stopped.
    refreshTimer.cancel();
  }

  @Override
  public boolean stopOnServer() throws Exception {
    if (containerId != null) client.stopPipeline(subject.getName(), containerId);
    return true;
  }

  @Override
  public List<String> components() {
    List<String> names = new ArrayList<>(List.of(subject.getName()));
    subject.getTransforms().forEach(transform -> names.add(transform.getName()));
    return names;
  }

  private void discard(HopRunProgress progress) {
    if (asksToStart) {
      // It can have started, when only the answer was lost.
      HopRemoteRun.stop(this::remove, progress);
      return;
    }
    try {
      remove();
    } catch (Exception unreachable) {
      // The server drops it on its own after a while.
    }
  }

  private boolean remove() throws Exception {
    client.removePipeline(subject.getName(), containerId);
    return true;
  }

  private HopRemoteRun.Status status(int fromLogLine) throws Exception {
    HopServerPipelineStatus status =
        client.pipelineStatus(subject.getName(), containerId, fromLogLine);
    long errors =
        Math.max(
            status.getNrTransformErrors(),
            status.getResult() == null ? 0 : status.getResult().getNrErrors());
    return new HopRemoteRun.Status(
        status.getStatusDescription(),
        status.isFinished() || status.isStopped(),
        status.isFinished() && errors == 0,
        errors,
        status.getLoggingString(),
        status.getLastLoggingLineNr());
  }
}
