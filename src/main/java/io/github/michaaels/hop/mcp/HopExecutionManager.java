package io.github.michaaels.hop.mcp;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.apache.hop.core.logging.HopLogStore;
import org.apache.hop.core.logging.LogChannel;

/** Tracks a bounded number of explicitly authorized Hop executions, here or on a Hop server. */
final class HopExecutionManager implements AutoCloseable {
  private static final int MAX_ACTIVE_EXECUTIONS = 4;
  private static final int MAX_RETAINED_EXECUTIONS = 100;
  // Runs that gave their place back and still wait for a server that is off.
  private static final int MAX_WAITING_FOR_A_SERVER = 16;
  private static final int REMOTE_STOP_SECONDS = 10;
  private static final long SILENCE_CHECK_MS = 500;

  /** The code of a run that its server cannot stop. */
  static final String NOT_STOPPED = "REMOTE_RUN_NOT_STOPPED";

  @FunctionalInterface
  interface NativeRunner {
    Map<String, Object> execute(
        HopRunRequest request, HopRunProgress progress, HopExecutionLifecycle lifecycle)
        throws Exception;
  }

  private final ExecutorService executor;
  private final NativeRunner runner;
  private final long maxSilence;
  private final Map<String, Job> jobs = new ConcurrentHashMap<>();

  /** The runs whose caller waits for the result, which have no operation id. */
  private final Set<Job> waiting = ConcurrentHashMap.newKeySet();

  private final Object closing = new Object();
  private boolean ended;
  private volatile boolean closed;
  private final AtomicInteger active = new AtomicInteger();

  HopExecutionManager() {
    this(HopNative::execute, HopRemoteRun.MAX_SILENCE_MS);
  }

  HopExecutionManager(NativeRunner runner, long maxSilence) {
    this(
        runner,
        // The places are counted in active. A run that gives its place back keeps its thread.
        Executors.newCachedThreadPool(
            runnable -> {
              Thread thread = new Thread(runnable, "hop-mcp-connector-async-execution");
              thread.setDaemon(true);
              return thread;
            }),
        maxSilence);
  }

  HopExecutionManager(NativeRunner runner, ExecutorService executor) {
    this(runner, executor, HopRemoteRun.MAX_SILENCE_MS);
  }

  /**
   * @param maxSilence how long a caller waits for a server that does not answer, in milliseconds
   */
  HopExecutionManager(NativeRunner runner, ExecutorService executor, long maxSilence) {
    this.runner = runner;
    this.executor = executor;
    this.maxSilence = maxSilence;
  }

  /**
   * Runs a definition while the caller waits, and stops it when the session ends. When the server
   * of the run does not answer, the caller gets an operation id instead and the run is followed.
   */
  Map<String, Object> execute(HopRunRequest request) throws Exception {
    Job job = new Job(request, this::complete);
    // Only the runs that nobody waits for take one of the places for them.
    job.activeReleased.set(true);
    job.task = task(job, request);
    waiting.add(job);
    // Whoever closes this either finds the run here, or is found by it.
    if (closed) requestStop(job);
    Thread thread = new Thread(job.task, "hop-mcp-connector-execution-wait");
    thread.setDaemon(true);
    thread.start();
    try {
      synchronized (job) {
        while (!job.controllerFinished) {
          if (job.progress.silentMillis() >= maxSilence) {
            return handOver(job, request);
          }
          job.wait(Math.min(SILENCE_CHECK_MS, maxSilence));
        }
      }
    } catch (InterruptedException cancelled) {
      requestStop(job);
      Thread.currentThread().interrupt();
      throw cancelled;
    }
    if (job.failure == null) return job.result;
    if (job.failure instanceof InterruptedException) Thread.currentThread().interrupt();
    throw job.failure;
  }

  private Map<String, Object> handOver(Job job, HopRunRequest request) {
    String id = UUID.randomUUID().toString();
    jobs.put(id, job);
    waiting.remove(job);
    return HopRemoteExecution.withoutNews(request, job.progress, job.startedAt, id);
  }

  Map<String, Object> start(HopRunRequest request) {
    if (request.timeoutSeconds() < 1
        || request.timeoutSeconds() > HopNative.MAX_EXECUTION_TIMEOUT_SECONDS) {
      throw new IllegalArgumentException(
          "timeout_seconds must be between 1 and " + HopNative.MAX_EXECUTION_TIMEOUT_SECONDS);
    }
    retainCompletedJobs();
    releaseWhatWaitsForAServer();
    if (active.incrementAndGet() > MAX_ACTIVE_EXECUTIONS) {
      active.decrementAndGet();
      throw new IllegalStateException(
          "Maximum concurrent MCP executions reached: " + MAX_ACTIVE_EXECUTIONS);
    }
    String id = UUID.randomUUID().toString();
    Job job = new Job(request, this::complete);
    job.task = task(job, request);
    jobs.put(id, job);
    try {
      executor.execute(job.task);
    } catch (RuntimeException e) {
      jobs.remove(id, job);
      releaseActive(job);
      throw e;
    }
    return status(id);
  }

  /** What only waits to be stopped on a server that is off does nothing here. */
  private void releaseWhatWaitsForAServer() {
    long waitingForAServer =
        jobs.values().stream().filter(job -> job.activeReleased.get() && !job.hasEnded()).count();
    jobs.values().stream()
        .filter(job -> "stopping".equals(job.state) && !job.activeReleased.get())
        .filter(job -> job.progress.silentMillis() >= maxSilence)
        .limit(Math.max(0, MAX_WAITING_FOR_A_SERVER - waitingForAServer))
        .forEach(this::releaseActive);
  }

  private FutureTask<Void> task(Job job, HopRunRequest request) {
    return new FutureTask<>(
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
            job.failure = e;
            // That a stop interrupts the run is not an error of the run.
            if (!job.stopRequested) job.error = error(e, "Execution interrupted");
          } catch (Exception e) {
            job.failure = e;
            job.error = error(e, HopXml.redact(String.valueOf(e.getMessage())));
            job.goesOn = e instanceof McpException typed && NOT_STOPPED.equals(typed.code());
          } finally {
            synchronized (job) {
              job.controllerFinished = true;
              job.notifyAll();
              // Future cancellation ends the wait, not necessarily the native work.
              if (job.lifecycle.nativeWorkerActive()) job.state = "stopping";
              job.lifecycle.callerFinished();
            }
          }
          return null;
        });
  }

  private static Map<String, Object> error(Exception failure, String message) {
    return Map.of("error", failure.getClass().getSimpleName(), "message", message);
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
      long silent = job.finishedAt > 0 ? 0 : job.progress.silentMillis() / 1_000;
      if (silent > 0) result.put("server_silent_seconds", silent);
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
        if (job.task.cancel(true) && !job.taskStarted) {
          job.failure = new InterruptedException("Execution cancelled");
          job.controllerFinished = true;
          job.notifyAll();
          job.lifecycle.callerFinished();
        }
      }
    }
  }

  private void complete(Job job) {
    waiting.remove(job);
    synchronized (job) {
      job.state = job.stopRequested && !job.goesOn ? "stopped" : job.terminalState;
      job.finishedAt = System.currentTimeMillis();
      job.notifyAll();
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

  /** Stops every run. This also is what a process does last, so it can come from two threads. */
  @Override
  public void close() {
    closed = true;
    synchronized (closing) {
      if (ended) return;
      ended = true;
      // In this order, because a run can go from those that somebody waits for to the others.
      List<Job> open = new ArrayList<>(waiting);
      jobs.values().stream().filter(job -> !open.contains(job)).forEach(open::add);
      open.forEach(this::requestStop);
      executor.shutdownNow();
      // A local run ends with this process; one on a Hop server has to be told, and one that is
      // only on its way there can be told once it arrived.
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(REMOTE_STOP_SECONDS);
      try {
        for (Job job : open) if (job.progress.onServer()) job.awaitEnd(deadline);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
      long left = open.stream().filter(job -> job.progress.onServer() && !job.hasEnded()).count();
      open.forEach(job -> job.progress.abandon());
      if (left > 0 && HopLogStore.isInitialized()) {
        LogChannel.GENERAL.logError(
            "The Hop server did not confirm that it stopped "
                + left
                + " run(s), which may go on there. Look at its status page.");
      }
    }
  }

  private static final class Job {
    private final Path file;
    private final String runConfiguration;
    private final long startedAt = System.currentTimeMillis();
    private final HopExecutionLifecycle lifecycle;
    private final HopRunProgress progress = new HopRunProgress();
    private final AtomicBoolean activeReleased = new AtomicBoolean();
    private volatile long finishedAt;
    private volatile String state = "running";
    private volatile boolean stopRequested;
    private volatile boolean taskStarted;
    private boolean controllerFinished;
    private volatile String terminalState = "failed";
    private volatile FutureTask<Void> task;
    private volatile Map<String, Object> result;
    private volatile Map<String, Object> error;
    private volatile Exception failure;
    private volatile boolean goesOn;

    private Job(HopRunRequest request, Consumer<Job> completion) {
      this.file = request.file();
      this.runConfiguration = request.runConfiguration();
      this.lifecycle = new HopExecutionLifecycle(() -> completion.accept(this));
    }

    private boolean hasEnded() {
      return finishedAt > 0;
    }

    private synchronized void awaitEnd(long deadline) throws InterruptedException {
      while (finishedAt == 0) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) return;
        TimeUnit.NANOSECONDS.timedWait(this, remaining);
      }
    }
  }
}
