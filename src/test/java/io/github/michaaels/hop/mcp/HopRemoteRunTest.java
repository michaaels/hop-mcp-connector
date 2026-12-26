package io.github.michaaels.hop.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ConnectException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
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
  void continuesTheLogAndLivesThroughABriefCut() throws Exception {
    Queue<Object> answers =
        new ArrayDeque<>(
            List.of(
                status("Running", false, 12),
                new ConnectException("refused"),
                new ConnectException("refused"),
                status("Finished", true, 20)));
    List<Integer> asked = new ArrayList<>();
    HopRemoteRun.Outcome outcome =
        follow(
            line -> {
              asked.add(line);
              return answer(answers);
            },
            5_000);
    assertTrue(outcome.ok());
    assertEquals("", outcome.problem());
    assertEquals(List.of(3, 12, 12, 12), asked);
  }

  @Test
  void saysThatTheEndIsNotKnownWhenTheServerStaysSilent() throws Exception {
    HopRemoteRun.Outcome outcome =
        follow(
            line -> {
              throw new ConnectException("refused");
            },
            50);
    assertFalse(outcome.ok());
    assertEquals("connection lost", outcome.status());
    assertEquals(-1, outcome.errors());
    assertTrue(outcome.problem().contains("may still go on there"));
  }

  @Test
  void endsWhenTheServerDoesNotKnowTheRunAnyMore() throws Exception {
    HopRemoteRun.Outcome outcome = follow(line -> status(null, false, 0), 5_000);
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
                1_000,
                lifecycle));
  }

  private static HopRemoteRun.Outcome follow(HopRemoteRun.Source source, long silence)
      throws Exception {
    return HopRemoteRun.follow(
        source, 3, new LogChannel("test"), 0, 1, silence, new HopExecutionLifecycle(() -> {}));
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
