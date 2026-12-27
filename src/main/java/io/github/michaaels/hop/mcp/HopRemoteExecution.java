package io.github.michaaels.hop.mcp;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.hop.pipeline.PipelineMeta;
import org.apache.hop.pipeline.config.PipelineRunConfiguration;
import org.apache.hop.server.IRemoteCapableRunConfiguration;
import org.apache.hop.workflow.WorkflowMeta;
import org.apache.hop.workflow.config.WorkflowRunConfiguration;

/** Runs a pipeline or workflow on a Hop server with a Remote run configuration. */
final class HopRemoteExecution {
  static final String ENGINE = "Remote";
  private static final Duration LISTENER_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration AUDIT_CLOSE_TIMEOUT = Duration.ofSeconds(3);
  private static final Duration AUDIT_LOOKUP_TIMEOUT = Duration.ofSeconds(20);
  private static final int MAX_LOG_IN_A_MESSAGE = 512 * 1024;
  // Both fit in the message of an error, which is cut at 512 characters.
  private static final int MAX_REASON = 460;
  private static final int MIN_REASON = 200;
  private static final Duration LOG_MARGIN = Duration.ofSeconds(2);

  private HopRemoteExecution() {}

  static Map<String, Object> run(
      HopRunRequest request,
      String configuration,
      IRemoteCapableRunConfiguration remote,
      HopRunProgress progress,
      HopExecutionLifecycle lifecycle)
      throws Exception {
    String kind = request.isPipeline() ? "pipeline" : "workflow";
    HopRemoteSetup setup =
        HopRemoteSetup.of(kind, remote, request.metadataProvider(), request.variables());
    if (!setup.blockers().isEmpty()) {
      throw McpException.validation(
          "REMOTE_RUN_NOT_READY", "Nothing was started. " + String.join(" ", setup.blockers()));
    }
    // Before the check for a cancellation that comes with the worker: whoever closes the session
    // either sees that this run goes to a server or cancels it before it does.
    progress.goesToServer(setup);
    HopServerClient client = new HopServerClient(setup.serverMeta(), request.variables());
    HopRemoteRun.Engine engine;
    try {
      client.requireListener(LISTENER_TIMEOUT);
      engine = engine(request, configuration, client);
    } catch (Exception failure) {
      throw explained(failure, client, List.of(), 0);
    }

    long started = System.currentTimeMillis();
    ExecutorService executor = HopNative.executionExecutor();
    Future<HopRemoteRun.Outcome> future =
        HopNative.submitExecution(executor, lifecycle, () -> engine.run(progress, lifecycle));
    HopRemoteRun.Outcome outcome;
    boolean timedOut = false;
    try {
      outcome = future.get(request.timeoutSeconds(), TimeUnit.SECONDS);
    } catch (InterruptedException cancelled) {
      lifecycle.cancel();
      boolean stops = HopRemoteRun.stop(engine::stopOnServer, progress);
      future.cancel(true);
      if (!stops && !progress.abandoned()) throw notStopped();
      Thread.currentThread().interrupt();
      throw cancelled;
    } catch (TimeoutException timeout) {
      lifecycle.cancel();
      timedOut = true;
      String problem;
      if (!HopRemoteRun.stop(engine::stopOnServer, progress)) problem = notStopped().getMessage();
      else if (progress.serverObjectId() != null)
        problem = "The Hop server was told to stop the run.";
      else
        problem =
            "The Hop server did not say in time that it took the run. If it did, it is"
                + " told to stop it.";
      outcome = new HopRemoteRun.Outcome("timeout", false, -1, problem);
      future.cancel(true);
    } catch (ExecutionException failure) {
      throw explained(
          failure.getCause() instanceof Exception cause ? cause : new Exception(failure),
          client,
          engine.components(),
          System.currentTimeMillis() - started);
    } finally {
      executor.shutdownNow();
    }
    return result(request, kind, configuration, setup, progress, outcome, started, timedOut);
  }

  private static HopRemoteRun.Engine engine(
      HopRunRequest request, String configuration, HopServerClient client) throws Exception {
    String file = request.file().toString();
    if (request.isPipeline()) {
      return HopRemotePipeline.create(
          request,
          request
              .metadataProvider()
              .getSerializer(PipelineRunConfiguration.class)
              .load(configuration),
          new PipelineMeta(file, request.metadataProvider(), request.variables()),
          client);
    }
    return HopRemoteWorkflow.create(
        request,
        request
            .metadataProvider()
            .getSerializer(WorkflowRunConfiguration.class)
            .load(configuration),
        new WorkflowMeta(request.variables(), file, request.metadataProvider()),
        client);
  }

  private static McpException notStopped() {
    return McpException.execution(
        HopExecutionManager.NOT_STOPPED,
        "The Hop server answers that it cannot stop the run, which may still go on there. Look at"
            + " its status page.");
  }

  /**
   * Hop reports a server that rejects a run in many layers; the reason is what helps.
   *
   * @param components who can say why in the log that the server sends along: the definition, and
   *     then what it has
   * @param millis how long ago the run began
   */
  private static Exception explained(
      Exception failure, HopServerClient client, List<String> components, long millis) {
    if (failure instanceof McpException || failure instanceof InterruptedException) return failure;
    Throwable reason = failure;
    for (int i = 0; i < 20 && reason.getCause() != null; i++) reason = reason.getCause();
    String message = reason.getMessage();
    if (message == null || message.isBlank()) message = "No reason was given.";
    HopLogErrors.LogError logged =
        logged(message, components, Duration.ofMillis(millis).plus(LOG_MARGIN));
    HopServerFailure known = logged == null ? client.explained(HopServerFailure.of(failure)) : null;
    if (known != null) return known.exception();
    String hint = logged == null ? "" : HopDatabaseHints.of(logged.text());
    if (!hint.isEmpty()) hint = "\nFrom the server: " + hint;
    String told =
        logged == null
            ? message.strip()
            : logged.told(Math.max(MIN_REASON, MAX_REASON - hint.length()));
    return McpException.execution(
        "REMOTE_RUN_REJECTED",
        "The run did not start on the Hop server. " + SensitiveData.redactText(told) + hint);
  }

  /**
   * What a component of this run said in the log that the server sends, which also has errors of
   * other things and of earlier runs, or null. What the definition itself says only is a
   * consequence.
   */
  private static HopLogErrors.LogError logged(
      String message, List<String> components, Duration time) {
    String log = message.substring(Math.max(0, message.length() - MAX_LOG_IN_A_MESSAGE));
    HopLogErrors.LogError general = null;
    HopLogErrors.LogError found = null;
    for (HopLogErrors.LogError error : HopLogErrors.since(HopLogErrors.apart(log), time)) {
      int position = components.indexOf(error.component().replaceFirst("\\.\\d+$", ""));
      if (position > 0) found = error;
      if (position == 0) general = error;
    }
    return found == null ? general : found;
  }

  /**
   * What a caller gets when the server of its run does not answer. The run is still followed, as
   * the operation with this id.
   */
  static Map<String, Object> withoutNews(
      HopRunRequest request, HopRunProgress progress, long started, String operationId) {
    String why = progress.silence();
    Map<String, Object> result =
        HopNative.executionResult(
            request.isPipeline() ? "pipeline" : "workflow",
            request.file(),
            request.variables().resolve(request.runConfiguration()),
            progress.logChannelId(),
            false,
            -1,
            "connection lost",
            started,
            false);
    result.put("operation_id", operationId);
    result.put(
        "remote",
        remote(
            progress.setup(),
            progress,
            "",
            List.of(
                "The Hop server does not say how the run goes, so it may still go on there. "
                    + (why.isEmpty() ? "" : why + " ")
                    + "The connector keeps asking.")));
    result.put(
        "diagnostics",
        "Use hop_execution_status with operation_id: it has the result once the server answers."
            + " hop_stop_execution stops the run.");
    return result;
  }

  private static Map<String, Object> remote(
      HopRemoteSetup setup, HopRunProgress progress, String executionId, List<String> problems) {
    Map<String, Object> remote = new LinkedHashMap<>();
    remote.put("server", setup.server());
    remote.put("server_run_configuration", setup.serverRunConfiguration());
    remote.put(
        "server_object_id", progress.serverObjectId() == null ? "" : progress.serverObjectId());
    remote.put("audit_location", auditLocation(setup));
    remote.put("audit_execution_id", executionId);
    remote.put("problems", problems);
    return remote;
  }

  private static String auditLocation(HopRemoteSetup setup) {
    return setup.auditReaders().isEmpty() ? "" : setup.auditReaders().getFirst();
  }

  private static Map<String, Object> result(
      HopRunRequest request,
      String kind,
      String configuration,
      HopRemoteSetup setup,
      HopRunProgress progress,
      HopRemoteRun.Outcome outcome,
      long started,
      boolean timedOut) {
    Map<String, Object> result =
        HopNative.executionResult(
            kind,
            request.file(),
            configuration,
            progress.logChannelId(),
            outcome.ok(),
            outcome.errors(),
            outcome.status(),
            started,
            timedOut);
    String serverObjectId = progress.serverObjectId() == null ? "" : progress.serverObjectId();
    String location = auditLocation(setup);
    List<String> problems = new ArrayList<>();
    if (!outcome.problem().isEmpty()) problems.add(outcome.problem());
    String executionId = "";
    if (!location.isEmpty() && !serverObjectId.isEmpty() && request.audits() != null) {
      try {
        boolean ended = !timedOut && outcome.problem().isEmpty();
        Duration wait = ended ? AUDIT_CLOSE_TIMEOUT : Duration.ZERO;
        executionId =
            HopServerClient.within(
                AUDIT_LOOKUP_TIMEOUT, () -> request.audits().find(location, serverObjectId, wait));
        if (executionId.isEmpty()) {
          problems.add("The run is not in the audit '" + location + "' yet.");
        }
      } catch (InterruptedException cancelled) {
        Thread.currentThread().interrupt();
        problems.add("The audit '" + location + "' was not read, because the call was cancelled.");
      } catch (Exception failure) {
        HopServerFailure known = HopServerFailure.of(failure);
        problems.add(
            "The audit '"
                + location
                + "' could not be read. "
                + (failure instanceof McpException typed
                    ? typed.getMessage()
                    : known == null
                        ? "Test it with hop_test_connection."
                        : known.message() + " " + known.hint()));
      }
    }
    problems.addAll(setup.auditProblems());

    result.put("remote", remote(setup, progress, executionId, problems));
    result.put(
        "diagnostics",
        executionId.isEmpty()
            ? "Use hop_logs with log_channel_id for the log that the server sent."
            : "Use hop_execution_log with remote.audit_location and remote.audit_execution_id for"
                + " the complete log.");
    return result;
  }
}
