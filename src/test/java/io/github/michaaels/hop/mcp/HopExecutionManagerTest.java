package io.github.michaaels.hop.mcp;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.apache.hop.core.variables.Variables;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
class HopExecutionManagerTest {
  private static final HopRunRequest RUN =
      new HopRunRequest(
          Path.of("fixture.hpl"), null, null, "local", Map.of(), 10, null, false, null);

  private static final HopRunRequest REMOTE_RUN =
      new HopRunRequest(
          Path.of("fixture.hpl"), new Variables(), null, "remote", Map.of(), 10, null, true, null);

  @Test
  void stoppedCallersRetainTheirCapacityUntilUninterruptibleNativeWorkersFinish() throws Exception {
    CountDownLatch entered = new CountDownLatch(4);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger lateStarts = new AtomicInteger();
    ExecutorService callers = Executors.newFixedThreadPool(4);
    try (HopExecutionManager manager =
        new HopExecutionManager(
            (request, progress, lifecycle) ->
                blockedNativeCall(lifecycle, entered, release, lateStarts, false),
            callers)) {
      List<String> ids = new ArrayList<>();
      try {
        for (int i = 0; i < 4; i++) ids.add(start(manager));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        for (String id : ids) manager.stop(id);
        for (String id : ids) {
          Map<String, Object> status = awaitState(manager, id, "stopping");
          assertEquals(true, status.get("native_worker_active"));
          assertEquals(4, status.get("active_executions"));
          assertFalse(status.containsKey("finished_at"));
          assertSchemaConforms(status);
        }
        assertThrows(IllegalStateException.class, () -> start(manager));
      } finally {
        release.countDown();
      }
      for (String id : ids) awaitState(manager, id, "stopped");
      assertEquals(0, manager.status(ids.getFirst()).get("active_executions"));
      assertEquals(
          0, lateStarts.get(), "Cancelled workers must not continue to the next native phase");
      String next = start(manager);
      Map<String, Object> completed = awaitState(manager, next, "completed");
      assertEquals(false, completed.get("native_worker_active"));
      assertEquals(0, completed.get("active_executions"));
      assertEquals(1, lateStarts.get());
    } finally {
      release.countDown();
      callers.shutdownNow();
      assertTrue(callers.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  @Test
  void timeoutRemainsStoppingWithItsResultUntilTheNativeWorkerExits() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService callers = Executors.newSingleThreadExecutor();
    try (HopExecutionManager manager =
        new HopExecutionManager(
            (request, progress, lifecycle) ->
                blockedNativeCall(lifecycle, entered, release, new AtomicInteger(), true),
            callers)) {
      String id = start(manager);
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      // Cancellation becomes visible before the controller publishes its timeout result.
      Map<String, Object> pending = awaitState(manager, id, "stopping", "result");
      assertEquals(true, ((Map<?, ?>) pending.get("result")).get("timed_out"));
      assertEquals(true, pending.get("native_worker_active"));
      assertEquals(1, pending.get("active_executions"));
      assertFalse(pending.containsKey("finished_at"));
      release.countDown();
      Map<String, Object> timedOut = awaitState(manager, id, "timed_out");
      assertEquals(false, timedOut.get("native_worker_active"));
      assertEquals(0, timedOut.get("active_executions"));
      assertTrue(timedOut.containsKey("finished_at"));
    } finally {
      release.countDown();
      callers.shutdownNow();
      assertTrue(callers.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  @Test
  void aCancelledQueuedCallerNeverInvokesHopAndReleasesCapacityOnce() throws Exception {
    ExecutorService callers = Executors.newSingleThreadExecutor();
    CountDownLatch occupied = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Future<?> blocker =
        callers.submit(
            () -> {
              occupied.countDown();
              awaitUninterruptibly(release);
            });
    AtomicInteger calls = new AtomicInteger();
    try (HopExecutionManager manager =
        new HopExecutionManager(
            (request, progress, lifecycle) -> {
              calls.incrementAndGet();
              return Map.of();
            },
            callers)) {
      assertTrue(occupied.await(5, TimeUnit.SECONDS));
      String id = start(manager);
      Map<String, Object> stopped = manager.stop(id);
      assertEquals("stopped", stopped.get("state"));
      assertEquals(false, stopped.get("native_worker_active"));
      assertEquals(0, stopped.get("active_executions"));
      manager.stop(id);
      release.countDown();
      blocker.get(5, TimeUnit.SECONDS);
      callers.submit(() -> {}).get(5, TimeUnit.SECONDS);
      assertEquals(0, calls.get());
      assertEquals(0, manager.status(id).get("active_executions"));
    } finally {
      release.countDown();
      callers.shutdownNow();
      assertTrue(callers.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  @Test
  void aCancelledQueuedNativeWorkerDoesNotStartOrHoldCapacity() throws Exception {
    ExecutorService nativePool = Executors.newSingleThreadExecutor();
    CountDownLatch occupied = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger completed = new AtomicInteger();
    AtomicInteger calls = new AtomicInteger();
    HopExecutionLifecycle lifecycle = new HopExecutionLifecycle(completed::incrementAndGet);
    try {
      nativePool.submit(
          () -> {
            occupied.countDown();
            awaitUninterruptibly(release);
          });
      assertTrue(occupied.await(5, TimeUnit.SECONDS));
      Future<Integer> task =
          HopNative.submitExecution(nativePool, lifecycle, calls::incrementAndGet);
      lifecycle.cancel();
      assertTrue(task.cancel(true));
      lifecycle.callerFinished();
      assertFalse(lifecycle.nativeWorkerActive());
      assertEquals(1, completed.get());
      release.countDown();
      nativePool.submit(() -> {}).get(5, TimeUnit.SECONDS);
      assertEquals(0, calls.get());
      assertEquals(1, completed.get());
    } finally {
      release.countDown();
      nativePool.shutdownNow();
      assertTrue(nativePool.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  @Test
  void closingWaitsUntilTheRunsOnAServerWereStopped() throws Exception {
    for (boolean callerWaits : new boolean[] {false, true}) {
      CountDownLatch sending = new CountDownLatch(1);
      AtomicBoolean stopped = new AtomicBoolean();
      ExecutorService callers = Executors.newSingleThreadExecutor();
      HopExecutionManager manager =
          new HopExecutionManager(
              (request, progress, lifecycle) -> {
                progress.goesToServer(null);
                lifecycle.registerWorker();
                Thread worker =
                    new Thread(
                        () -> {
                          lifecycle.workerStarted();
                          sending.countDown();
                          // It only can be stopped once the server knows it.
                          while (!lifecycle.cancellationRequested()) Thread.onSpinWait();
                          LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));
                          stopped.set(true);
                          lifecycle.workerFinished();
                        });
                worker.start();
                new CountDownLatch(1).await();
                return Map.of();
              },
              callers);
      if (callerWaits) {
        new Thread(() -> assertThrows(InterruptedException.class, () -> manager.execute(RUN)))
            .start();
      } else {
        manager.start(RUN);
      }
      assertTrue(sending.await(5, TimeUnit.SECONDS));
      manager.close();
      assertTrue(stopped.get(), "The process ends after this, and the run would go on");
    }
  }

  @Test
  void aCallerDoesNotWaitForAServerThatIsSilentAndTheRunGoesOnAsAnOperation() throws Exception {
    CountDownLatch answers = new CountDownLatch(1);
    try (HopExecutionManager manager =
        new HopExecutionManager(
            (request, progress, lifecycle) -> {
              progress.goesToServer(setup());
              progress.startedOnServer("log", "run-1");
              progress.serverDoesNotAnswer(HopServerFailure.ofStatus(500).exception());
              answers.await();
              progress.serverAnswers();
              return new HashMap<>(Map.of("ok", true));
            },
            Executors.newSingleThreadExecutor(),
            100)) {
      Map<String, Object> early = manager.execute(REMOTE_RUN);
      assertSchemaConforms("hop_execute", early);
      assertEquals(false, early.get("ok"));
      assertEquals("connection lost", early.get("status"));
      Map<?, ?> remote = (Map<?, ?>) early.get("remote");
      assertEquals("mini", remote.get("server"));
      assertEquals("run-1", remote.get("server_object_id"));
      assertTrue(remote.get("problems").toString().contains("may still go on there"));
      assertTrue(remote.get("problems").toString().contains("HTTP 500"));
      String id = (String) early.get("operation_id");
      Map<String, Object> running = manager.status(id);
      assertSchemaConforms(running);
      assertEquals("running", running.get("state"));
      assertEquals(0, running.get("active_executions"));

      answers.countDown();
      assertEquals(Map.of("ok", true), awaitState(manager, id, "completed").get("result"));
      assertFalse(manager.status(id).containsKey("server_silent_seconds"));
    }
  }

  @Test
  void aRunHandedToTheSessionIsStoppedWhenItEnds() throws Exception {
    AtomicBoolean stopped = new AtomicBoolean();
    HopExecutionManager manager =
        new HopExecutionManager(
            (request, progress, lifecycle) -> {
              progress.goesToServer(setup());
              progress.serverDoesNotAnswer(null);
              try {
                new CountDownLatch(1).await();
              } catch (InterruptedException cancelled) {
                stopped.set(true);
                throw cancelled;
              }
              return Map.of();
            },
            Executors.newSingleThreadExecutor(),
            50);
    assertNotNull(manager.execute(REMOTE_RUN).get("operation_id"));
    assertFalse(stopped.get());
    manager.close();
    assertTrue(stopped.get());
  }

  @Test
  void whatWaitsForASilentServerLeavesItsPlaceToOtherRuns() throws Exception {
    AtomicBoolean ends = new AtomicBoolean();
    CountDownLatch silent = new CountDownLatch(4);
    HopExecutionManager.NativeRunner runner =
        (request, progress, lifecycle) -> {
          if (request == RUN) return Map.of();
          progress.goesToServer(setup());
          progress.serverDoesNotAnswer(null);
          progress.startedOnServer("log", "run");
          silent.countDown();
          // As the repeated stop does, this goes on though it is interrupted.
          while (!ends.get()) {
            progress.serverDoesNotAnswer(null);
            LockSupport.parkNanos(1_000_000);
            Thread.interrupted();
          }
          throw new InterruptedException();
        };
    // With the threads that it has in production
    try (HopExecutionManager manager = new HopExecutionManager(runner, 50)) {
      List<String> ids = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        ids.add((String) manager.start(REMOTE_RUN).get("operation_id"));
      }
      assertTrue(silent.await(5, TimeUnit.SECONDS));
      assertThrows(IllegalStateException.class, () -> start(manager), "They still run");
      Thread.sleep(60);
      ids.forEach(manager::stop);
      awaitState(manager, start(manager), "completed");
      assertEquals("stopping", manager.status(ids.getFirst()).get("state"));

      // Not without a limit, because each of them keeps its threads.
      IllegalStateException full =
          assertThrows(
              IllegalStateException.class,
              () -> {
                for (int i = 0; i < 40; i++) {
                  String id = (String) manager.start(REMOTE_RUN).get("operation_id");
                  ids.add(id);
                  awaitState(manager, id, "running", "server_object_id");
                  manager.stop(id);
                  Thread.sleep(60);
                }
              });
      assertTrue(full.getMessage().contains("Maximum concurrent"), full.getMessage());
      assertEquals(16 + 4, ids.size());
      ends.set(true);
      for (String id : ids) awaitState(manager, id, "stopped");
      assertEquals(0, manager.status(ids.getFirst()).get("active_executions"));
    } finally {
      ends.set(true);
    }
  }

  @Test
  void aStopIsNotAnErrorUnlessTheServerCannotDoIt() throws Exception {
    for (boolean refused : new boolean[] {false, true}) {
      CountDownLatch entered = new CountDownLatch(1);
      try (HopExecutionManager manager =
          new HopExecutionManager(
              (request, progress, lifecycle) -> {
                entered.countDown();
                try {
                  new CountDownLatch(1).await();
                } catch (InterruptedException cancelled) {
                  if (refused) {
                    throw McpException.execution(HopExecutionManager.NOT_STOPPED, "It goes on");
                  }
                  throw cancelled;
                }
                return Map.of();
              },
              Executors.newSingleThreadExecutor())) {
        String id = start(manager);
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        manager.stop(id);
        Map<String, Object> status = awaitState(manager, id, refused ? "failed" : "stopped");
        assertSchemaConforms(status);
        assertEquals(true, status.get("stop_requested"));
        assertEquals(refused, status.containsKey("error"), status::toString);
      }
    }
  }

  @Test
  void whoClosesSecondWaitsForTheFirst() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch stopping = new CountDownLatch(1);
    AtomicBoolean stopped = new AtomicBoolean();
    HopExecutionManager manager =
        new HopExecutionManager(
            (request, progress, lifecycle) -> {
              progress.goesToServer(null);
              entered.countDown();
              try {
                new CountDownLatch(1).await();
              } catch (InterruptedException cancelled) {
                stopping.countDown();
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));
                stopped.set(true);
                throw cancelled;
              }
              return Map.of();
            },
            Executors.newSingleThreadExecutor());
    start(manager);
    assertTrue(entered.await(5, TimeUnit.SECONDS));
    Thread first = new Thread(manager::close);
    first.start();
    assertTrue(stopping.await(5, TimeUnit.SECONDS));
    manager.close();
    assertTrue(stopped.get(), "The process ends when its exit hook returns from this");
    first.join();
  }

  @Test
  void aRunThatComesAfterTheSessionEndedDoesNotStart() {
    AtomicInteger starts = new AtomicInteger();
    HopExecutionManager manager =
        new HopExecutionManager(
            (request, progress, lifecycle) -> {
              lifecycle.checkCancellation();
              starts.incrementAndGet();
              return Map.of();
            },
            Executors.newSingleThreadExecutor());
    manager.close();
    assertThrows(InterruptedException.class, () -> manager.execute(RUN));
    assertTrue(Thread.interrupted());
    assertThrows(RejectedExecutionException.class, () -> manager.start(RUN));
    assertEquals(0, starts.get());
  }

  @Test
  void nativeSubmissionFailureDoesNotLeakAnActiveWorker() {
    ExecutorService nativePool = Executors.newSingleThreadExecutor();
    nativePool.shutdown();
    AtomicInteger completed = new AtomicInteger();
    HopExecutionLifecycle lifecycle = new HopExecutionLifecycle(completed::incrementAndGet);
    assertThrows(
        RejectedExecutionException.class,
        () -> HopNative.submitExecution(nativePool, lifecycle, () -> Map.of()));
    lifecycle.callerFinished();
    assertFalse(lifecycle.nativeWorkerActive());
    assertEquals(1, completed.get());
  }

  private static Map<String, Object> blockedNativeCall(
      HopExecutionLifecycle lifecycle,
      CountDownLatch entered,
      CountDownLatch release,
      AtomicInteger lateStarts,
      boolean timeout)
      throws Exception {
    ExecutorService nativePool = Executors.newSingleThreadExecutor();
    Future<Map<String, Object>> task =
        HopNative.submitExecution(
            nativePool,
            lifecycle,
            () -> {
              entered.countDown();
              // Some JDBC metadata/plugin calls ignore interruption. Returning from Future.get or
              // observing Future.isDone must not be treated as evidence that this work has
              // finished.
              awaitUninterruptibly(release);
              lifecycle.checkCancellation();
              lateStarts.incrementAndGet();
              return Map.of("ok", true);
            });
    try {
      return task.get(timeout ? 1 : 10, TimeUnit.SECONDS);
    } catch (TimeoutException expected) {
      lifecycle.cancel();
      return Map.of("timed_out", true);
    } finally {
      task.cancel(true);
      nativePool.shutdownNow();
    }
  }

  private static void awaitUninterruptibly(CountDownLatch release) {
    boolean interrupted = false;
    while (true) {
      try {
        release.await();
        break;
      } catch (InterruptedException expected) {
        interrupted = true;
      }
    }
    if (interrupted) Thread.currentThread().interrupt();
  }

  private static String start(HopExecutionManager manager) {
    return (String) manager.start(RUN).get("operation_id");
  }

  private static Map<String, Object> awaitState(
      HopExecutionManager manager, String id, String state, String... publishedFields)
      throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    Map<String, Object> result;
    do {
      result = manager.status(id);
      if (state.equals(result.get("state"))
          && Arrays.stream(publishedFields).allMatch(result::containsKey)) return result;
      Thread.sleep(10);
    } while (System.nanoTime() < deadline);
    fail("Expected " + state + ": " + result);
    return result;
  }

  private static HopRemoteSetup setup() {
    return new HopRemoteSetup(
        "mini", null, "on server", "audit", true, List.of(), List.of(), List.of(), List.of());
  }

  private static void assertSchemaConforms(Map<String, Object> result) {
    assertSchemaConforms("hop_execution_status", result);
  }

  private static void assertSchemaConforms(String tool, Map<String, Object> result) {
    var validation =
        new io.modelcontextprotocol.json.schema.jackson3.JacksonJsonSchemaValidatorSupplier()
            .get()
            .validate(HopMcpServer.outputSchemaFor(tool), result);
    assertTrue(validation.valid(), validation.errorMessage());
  }
}
