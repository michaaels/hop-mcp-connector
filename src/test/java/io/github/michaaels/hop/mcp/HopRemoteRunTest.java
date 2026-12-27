package io.github.michaaels.hop.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.hop.core.HopClientEnvironment;
import org.apache.hop.core.logging.LogChannel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class HopRemoteRunTest {
  @BeforeAll
  static void initializeLogging() throws Exception {
    HopClientEnvironment.init();
  }

  @Test
  void continuesTheLogAndLivesThroughACutOfAnyLength() throws Exception {
    AtomicLong silent = new AtomicLong();
    Queue<Object> answers =
        new ArrayDeque<>(
            List.of(
                status("Running", false, 12),
                new ConnectException("refused"),
                HopServerFailure.ofStatus(500).exception(),
                new HttpTimeoutException("no answer"),
                status("Running", false, 15),
                status("Finished", true, 20)));
    List<Integer> asked = new ArrayList<>();
    HopRunProgress progress = new HopRunProgress();
    HopRemoteRun.Outcome outcome =
        HopRemoteRun.follow(
            line -> {
              asked.add(line);
              silent.accumulateAndGet(progress.silentMillis(), Math::max);
              if (answers.peek() instanceof Exception) Thread.sleep(30);
              return answer(answers);
            },
            3,
            new LogChannel("test"),
            0,
            1,
            progress,
            new HopExecutionLifecycle(() -> {}));
    assertTrue(outcome.ok(), outcome::toString);
    assertEquals("", outcome.problem());
    assertEquals(List.of(3, 12, 12, 12, 12, 15), asked);
    assertTrue(silent.get() >= 60, "It tells for how long: " + silent);
    assertEquals(0, progress.silentMillis());
  }

  @Test
  void goesOnAfterAPartOfTheLogThatIsTooLong() throws Exception {
    List<Integer> asked = new ArrayList<>();
    BoundedBody body = new BoundedBody(1, "too long");
    HopRemoteRun.Outcome outcome =
        follow(
            line -> {
              asked.add(line);
              if (asked.size() == 1) throw tooLong(body);
              return status("Finished", asked.size() == 3, 7);
            });
    assertTrue(outcome.ok());
    assertEquals(List.of(3, Integer.MAX_VALUE, 7), asked);
  }

  private static Exception tooLong(BoundedBody body) throws Exception {
    body.onSubscribe(
        new Flow.Subscription() {
          @Override
          public void request(long n) {}

          @Override
          public void cancel() {}
        });
    body.onNext(List.of(ByteBuffer.wrap(new byte[2])));
    return (Exception)
        assertThrows(ExecutionException.class, () -> body.getBody().toCompletableFuture().get())
            .getCause();
  }

  @Test
  void repeatsAStopUntilTheServerGetsIt() {
    HopRunProgress progress = new HopRunProgress();
    Queue<Object> answers = new ArrayDeque<>(List.of(new ConnectException("refused"), false, true));
    Thread.currentThread().interrupt();
    assertTrue(
        HopRemoteRun.stop(
            () -> {
              assertFalse(Thread.currentThread().isInterrupted(), "It would cut the request short");
              Object answer = answers.remove();
              if (answer instanceof Exception failure) throw failure;
              return (Boolean) answer;
            },
            progress));
    assertTrue(Thread.interrupted());
    assertEquals(0, answers.size());
    assertEquals(0, progress.silentMillis());
  }

  @Test
  void endsAStopThatTheServerRefusesOrThatNobodyWaitsFor() {
    AtomicInteger requests = new AtomicInteger();
    assertFalse(
        HopRemoteRun.stop(
            () -> {
              requests.incrementAndGet();
              throw HopServerFailure.ofStatus(401).exception();
            },
            new HopRunProgress()));
    assertEquals(3, requests.get());

    HopRunProgress abandoned = new HopRunProgress();
    abandoned.abandon();
    assertFalse(
        HopRemoteRun.stop(
            () -> {
              throw new ConnectException("refused");
            },
            abandoned));
    assertTrue(abandoned.silentMillis() > 0);
  }

  @Test
  void endsWhenTheServerDoesNotKnowTheRunAnyMore() throws Exception {
    HopRemoteRun.Outcome outcome = follow(line -> status(null, false, 0));
    assertEquals("unknown", outcome.status());
    assertTrue(outcome.problem().contains("restarted"));
  }

  @Test
  void stopsWhenItIsCancelled() {
    HopExecutionLifecycle lifecycle = new HopExecutionLifecycle(() -> {});
    lifecycle.cancel();
    assertThrows(
        InterruptedException.class,
        () ->
            HopRemoteRun.follow(
                line -> status("Running", false, 0),
                0,
                new LogChannel("test"),
                0,
                1,
                new HopRunProgress(),
                lifecycle));
  }

  private static HopRemoteRun.Outcome follow(HopRemoteRun.Source source) throws Exception {
    return HopRemoteRun.follow(
        source,
        3,
        new LogChannel("test"),
        0,
        1,
        new HopRunProgress(),
        new HopExecutionLifecycle(() -> {}));
  }

  private static HopRemoteRun.Status answer(Queue<Object> answers) throws Exception {
    Object answer = answers.remove();
    if (answer instanceof Exception failure) throw failure;
    return (HopRemoteRun.Status) answer;
  }

  private static HopRemoteRun.Status status(String description, boolean ended, int line) {
    return new HopRemoteRun.Status(description, ended, ended, 0, "one\n\ntwo - ERROR: x\n", line);
  }
}
