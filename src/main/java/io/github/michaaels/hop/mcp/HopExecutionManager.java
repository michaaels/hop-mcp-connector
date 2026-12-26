package io.github.michaaels.hop.mcp;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Tracks a bounded number of explicitly authorized Hop executions, here or on a Hop server. */
final class HopExecutionManager implements AutoCloseable {
  private static final int MAX_ACTIVE_EXECUTIONS = 4;
  private static final int MAX_RETAINED_EXECUTIONS = 100;
  private static final int REMOTE_STOP_SECONDS = 10;

  @FunctionalInterface
  interface NativeRunner {
    Map<String, Object> execute(
        HopRunRequest request, HopRunProgress progress, HopExecutionLifecycle lifecycle)
        throws Exception;
  }

  private final ExecutorService executor;
  private final NativeRunner runner;
  private final Map<String, Job> jobs = new ConcurrentHashMap<>();
  private final AtomicInteger active = new AtomicInteger();

  HopExecutionManager() {
    this(
        HopNative::execute,
        Executors.newFixedThreadPool(
            MAX_ACTIVE_EXECUTIONS,
            runnable -> {
              Thread thread = new Thread(runnable, "hop-mcp-connector-async-execution");
              thread.setDaemon(true);
              return thread;
            }));
  }

  HopExecutionManager(NativeRunner runner, ExecutorService executor) {
    this.runner = runner;
    this.executor = executor;
  }

  Map<String, Object> start(HopRunRequest request) {
    if (request.timeoutSeconds() < 1
        || request.timeoutSeconds() > HopNative.MAX_EXECUTION_TIMEOUT_SECONDS) {
      throw new IllegalArgumentException(
          "timeout_seconds must be between 1 and " + HopNative.MAX_EXECUTION_TIMEOUT_SECONDS);
    }
    retainCompletedJobs();
    if (active.incrementAndGet() > MAX_ACTIVE_EXECUTIONS) {
      active.decrementAndGet();
      throw new IllegalStateException(
          "Maximum concurrent MCP executions reached: " + MAX_ACTIVE_EXECUTIONS);
    }
    String id = UUID.randomUUID().toString();
    Job job =
        new Job(
            request.file(),
            request.runConfiguration(),
            System.currentTimeMillis(),
            this::completeJob);
    jobs.put(id, job);
    try {
      job.task =
          new FutureTask<Void>(
              () -> {
                synchronized (job) {
                  // A queued FutureTask can enter its callable while cancellation is racing it.
                  if (job.controllerFinished) return null;
                  job.taskStarted = true;
                }
                try {
                  job.lifecycle.checkCancellation();
                  job.result = runner.execute(request, job.progress, job.lifecycle);
                  job.terminalState =
                      Boolean.TRUE.equals(job.result.get("timed_out")) ? "timed_out" : "completed";
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  job.terminalState = job.stopRequested ? "stopped" : "failed";
                  job.error =
                      Map.of(
                          "error",
                          e.getClass().getSimpleName(),
                          "message",
                          "Execution interrupted");
                } catch (Exception e) {
                  job.terminalState = job.stopRequested ? "stopped" : "failed";
                  job.error =
                      Map.of(
                          "error", e.getClass().getSimpleName(),
                          "message", HopXml.redact(String.valueOf(e.getMessage())));
                } finally {
                  synchronized (job) {
                    job.controllerFinished = true;
                    // Future cancellation ends the wait, not necessarily the native work.
                    if (job.lifecycle.nativeWorkerActive()) job.state = "stopping";
                    job.lifecycle.callerFinished();
                  }
                }
                return null;
              });
      executor.execute(job.task);
    } catch (RuntimeException e) {
      jobs.remove(id, job);
      releaseActive(job);
      throw e;
    }
    return status(id);
  }

  Map<String, Object> status(String id) {
    Job job = job(id);
    synchronized (job) {
      Map<String, Object> result = new LinkedHashMap<>();
      result.put("operation_id", id);
      result.put("path", job.file.toString());
      result.put("run_configuration", job.runConfiguration);
      result.put(
          "state",
          "running".equals(job.state) && job.lifecycle.cancellationRequested()
              ? "stopping"
              : job.state);
      result.put("started_at", job.startedAt);
      result.put("active_executions", active.get());
      result.put("native_worker_active", job.lifecycle.nativeWorkerActive());
      if (job.finishedAt > 0) result.put("finished_at", job.finishedAt);
      if (job.progress.logChannelId() != null) {
        result.put("log_channel_id", job.progress.logChannelId());
      }
      if (job.progress.serverObjectId() != null) {
        result.put("server_object_id", job.progress.serverObjectId());
      }
      if (job.result != null) result.put("result", job.result);
      if (job.error != null) result.put("error", job.error);
      if (job.stopRequested) result.put("stop_requested", true);
      return result;
    }
  }

  Map<String, Object> stop(String id) {
    Job job = job(id);
    requestStop(job);
    return status(id);
  }

  private void requestStop(Job job) {
    synchronized (job) {
      if ("running".equals(job.state)) {
        job.stopRequested = true;
        job.state = "stopping";
        job.lifecycle.cancel();
        Future<?> task = job.task;
        if (task != null && task.cancel(true) && !job.taskStarted) {
          job.terminalState = "stopped";
          job.error = Map.of("error", "CancellationException", "message", "Execution cancelled");
          job.controllerFinished = true;
          job.lifecycle.callerFinished();
        }
      }
    }
  }

  private void completeJob(Job job) {
    synchronized (job) {
      job.state = job.stopRequested ? "stopped" : job.terminalState;
      job.finishedAt = System.currentTimeMillis();
      releaseActive(job);
    }
  }

  private void releaseActive(Job job) {
    if (job.activeReleased.compareAndSet(false, true)) active.decrementAndGet();
  }

  private Job job(String id) {
    if (id == null || id.isBlank()) {
      throw new IllegalArgumentException("operation_id is required");
    }
    Job job = jobs.get(id);
    if (job == null) throw new IllegalArgumentException("Unknown execution operation: " + id);
    return job;
  }

  private void retainCompletedJobs() {
    if (jobs.size() < MAX_RETAINED_EXECUTIONS) return;
    for (String id : jobs.keySet()) {
      Job job = jobs.get(id);
      if (job != null && !"running".equals(job.state) && !"stopping".equals(job.state)) {
        jobs.remove(id);
        if (jobs.size() < MAX_RETAINED_EXECUTIONS) break;
      }
    }
  }

  @Override
  public void close() {
    boolean onServer = false;
    for (Job job : jobs.values()) {
      onServer |= job.progress.serverObjectId() != null && job.finishedAt == 0;
      requestStop(job);
    }
    executor.shutdownNow();
    if (!onServer) return;
    // A local run ends with this process; one on a Hop server has to be told.
    try {
      executor.awaitTermination(REMOTE_STOP_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static final class Job {
    private final Path file;
    private final String runConfiguration;
    private final long startedAt;
    private final HopExecutionLifecycle lifecycle;
    private final HopRunProgress progress = new HopRunProgress();
    private final java.util.concurrent.atomic.AtomicBoolean activeReleased =
        new java.util.concurrent.atomic.AtomicBoolean();
    private volatile long finishedAt;
    private volatile String state = "running";
    private volatile boolean stopRequested;
    private volatile boolean taskStarted;
    private boolean controllerFinished;
    private volatile String terminalState = "failed";
    private volatile FutureTask<Void> task;
    private volatile Map<String, Object> result;
    private volatile Map<String, Object> error;

    private Job(
        Path file,
        String runConfiguration,
        long startedAt,
        java.util.function.Consumer<Job> completion) {
      this.file = file;
      this.runConfiguration = runConfiguration;
      this.startedAt = startedAt;
      this.lifecycle = new HopExecutionLifecycle(() -> completion.accept(this));
    }
  }
}
