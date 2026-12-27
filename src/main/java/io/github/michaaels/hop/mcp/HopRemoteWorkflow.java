package io.github.michaaels.hop.mcp;

import java.util.ArrayList;
import java.util.List;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.logging.LogChannel;
import org.apache.hop.core.logging.LogLevel;
import org.apache.hop.core.logging.LoggingObject;
import org.apache.hop.workflow.WorkflowMeta;
import org.apache.hop.workflow.config.WorkflowRunConfiguration;
import org.apache.hop.workflow.engines.remote.RemoteWorkflowEngine;
import org.apache.hop.www.HopServerWorkflowStatus;

/** Hop's remote workflow engine, followed by {@link HopRemoteRun}. */
final class HopRemoteWorkflow extends RemoteWorkflowEngine implements HopRemoteRun.Engine {
  private HopServerClient client;
  private HopRunProgress progress;
  private HopExecutionLifecycle lifecycle;
  private HopException submitFailure;
  private InterruptedException cancelled;
  private HopRemoteRun.Outcome outcome;

  /** Prepares the engine as Hop's workflow engine factory does for the ones it creates. */
  static HopRemoteWorkflow create(
      HopRunRequest request,
      WorkflowRunConfiguration configuration,
      WorkflowMeta meta,
      HopServerClient client)
      throws Exception {
    HopRemoteWorkflow engine = new HopRemoteWorkflow();
    engine.client = client;
    engine.setPluginId(configuration.getEngineRunConfiguration().getEnginePluginId());
    engine.setWorkflowRunConfiguration(configuration);
    // The engine takes its log level from its parent when it starts.
    LoggingObject parent = new LoggingObject("ApacheHopMCP");
    parent.setLogLevel(request.logLevel() == null ? LogLevel.BASIC : request.logLevel());
    engine.setParentLoggingObject(parent);
    engine.setWorkflowMeta(meta);
    engine.initializeFrom(request.variables());
    engine.setInternalHopVariables();
    engine.copyParametersFromDefinitions(meta);
    engine.setMetadataProvider(request.metadataProvider());
    meta.setMetadataProvider(request.metadataProvider());
    HopNative.applyParameters(engine, request.parameters());
    engine.activateParameters(engine);
    return engine;
  }

  @Override
  public HopRemoteRun.Outcome run(HopRunProgress progress, HopExecutionLifecycle lifecycle)
      throws Exception {
    this.progress = progress;
    this.lifecycle = lifecycle;
    startExecution();
    if (cancelled != null) {
      // Whoever cancels also tells the server, unless the run was only just starting there.
      HopRemoteRun.stop(this::stopOnServer, progress);
      throw cancelled;
    }
    // Hop only logs why it could not start the workflow.
    if (submitFailure != null) throw submitFailure;
    if (outcome == null) throw new HopException("The workflow did not start on the Hop server");
    return outcome;
  }

  @Override
  protected void submitToRemoteServer() throws HopException {
    // Hop gives the log of an earlier run of the workflow to this one; ask for a new one.
    logChannel = new LogChannel(workflowMeta, getParentLoggingObject(), false, true);
    try {
      super.submitToRemoteServer();
      progress.startedOnServer(getLogChannelId(), containerId);
    } catch (HopException failure) {
      submitFailure = failure;
      // It can have started, when only the answer was lost.
      if (containerId != null) HopRemoteRun.stop(this::remove, progress);
      throw failure;
    }
  }

  @Override
  public void monitorRemoteWorkflowUntilFinished() {
    try {
      outcome =
          HopRemoteRun.follow(
              this::status,
              lastLogLineNr,
              logChannel,
              remoteWorkflowRunConfiguration,
              this,
              progress,
              lifecycle);
      result.setNrErrors(Math.max(0, outcome.errors()));
      result.setResult(outcome.ok());
    } catch (InterruptedException stopped) {
      cancelled = stopped;
    }
  }

  @Override
  public boolean stopOnServer() throws Exception {
    return containerId == null || client.stopWorkflow(workflowMeta.getName(), containerId);
  }

  @Override
  public List<String> components() {
    List<String> names = new ArrayList<>(List.of(workflowMeta.getName()));
    workflowMeta.getActions().forEach(action -> names.add(action.getName()));
    return names;
  }

  private boolean remove() throws Exception {
    client.removeWorkflow(workflowMeta.getName(), containerId);
    return true;
  }

  private HopRemoteRun.Status status(int fromLogLine) throws Exception {
    HopServerWorkflowStatus status =
        client.workflowStatus(workflowMeta.getName(), containerId, fromLogLine);
    long errors = status.getResult() == null ? 0 : status.getResult().getNrErrors();
    boolean succeeded = status.getResult() == null || status.getResult().isResult();
    return new HopRemoteRun.Status(
        status.getStatusDescription(),
        status.isFinished() || status.isStopped(),
        status.isFinished() && succeeded && errors == 0,
        errors,
        status.getLoggingString(),
        status.getLastLoggingLineNr());
  }
}
