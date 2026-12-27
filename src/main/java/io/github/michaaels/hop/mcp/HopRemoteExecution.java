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
    progress.goesToServer();
    HopServerClient client = new HopServerClient(setup.serverMeta(), request.variables());
    HopRemoteRun.Engine engine;
    try {
      client.requireListener(LISTENER_TIMEOUT);
      engine = engine(request, configuration, client);
    } catch (Exception failure) {
      throw explained(failure);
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
      engine.stopOnServer();
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw cancelled;
    } catch (TimeoutException timeout) {
      lifecycle.cancel();
      timedOut = true;
      outcome =
          new HopRemoteRun.Outcome(
              "timeout",
              false,
              -1,
              engine.stopOnServer()
                  ? "The Hop server was told to stop the run."
                  : "The Hop server could not be told to stop the run, which may still go on"
                      + " there.");
      future.cancel(true);
    } catch (ExecutionException failure) {
      throw explained(
          failure.getCause() instanceof Exception cause ? cause : new Exception(failure));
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

  /** Hop reports a server that rejects a run in many layers; the reason is what helps. */
  private static Exception explained(Exception failure) {
    if (failure instanceof McpException || failure instanceof InterruptedException) return failure;
    HopServerFailure known = HopServerFailure.of(failure);
    if (known != null) return known.exception();
    Throwable reason = failure;
    for (int i = 0; i < 20 && reason.getCause() != null; i++) reason = reason.getCause();
    String message = SensitiveData.sanitizeExceptionMessage(reason);
    return McpException.execution(
        "REMOTE_RUN_REJECTED",
        "The run did not start on the Hop server: "
            + (message == null || message.isBlank() ? "no reason was given" : message.strip()));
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
    String location = setup.auditReaders().isEmpty() ? "" : setup.auditReaders().getFirst();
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

    Map<String, Object> remote = new LinkedHashMap<>();
    remote.put("server", setup.server());
    remote.put("server_run_configuration", setup.serverRunConfiguration());
    remote.put("server_object_id", serverObjectId);
    remote.put("audit_location", location);
    remote.put("audit_execution_id", executionId);
    remote.put("problems", problems);
    result.put("remote", remote);
    result.put(
        "diagnostics",
        executionId.isEmpty()
            ? "Use hop_logs with log_channel_id for the log that the server sent."
            : "Use hop_execution_log with remote.audit_location and remote.audit_execution_id for"
                + " the complete log.");
    return result;
  }
}
