package io.github.michaaels.hop.mcp;

import java.util.List;
import java.util.concurrent.Callable;
import org.apache.hop.core.Const;
import org.apache.hop.core.logging.ILogChannel;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.server.IRemoteCapableRunConfiguration;

/**
 * Follows a run on a Hop server, and stops it there. Hop's engines give up on the first poll that
 * fails, and the one for pipelines then waits forever. This one asks with bounded requests and goes
 * on asking when they fail, as in a cut of the network, because the run goes on there too.
 */
final class HopRemoteRun {
  /** How long a caller waits for a server that does not answer. The run is followed after that. */
  static final long MAX_SILENCE_MS = 60_000;

  private static final long MIN_INTERVAL_MS = 500;
  private static final long MAX_INTERVAL_MS = 30_000;
  private static final long FIRST_STOP_PAUSE_MS = 500;
  private static final int MAX_REFUSED_STOPS = 3;

  /** An engine that runs a definition on a Hop server. */
  interface Engine {
    Outcome run(HopRunProgress progress, HopExecutionLifecycle lifecycle) throws Exception;

    /** Asks the server once to stop the run. False when it did not show that it stops. */
    boolean stopOnServer() throws Exception;

    /** The name of the definition and then the ones of what it has, as the log uses them. */
    List<String> components();
  }

  /**
   * What the server says of a run. The description is null when it does not know the run.
   *
   * @param lastLogLine where the next request continues the log
   */
  record Status(
      String description, boolean ended, boolean ok, long errors, String log, int lastLogLine) {}

  /** How a run ended. The problem says why its end is not known, and is empty when it is. */
  record Outcome(String status, boolean ok, long errors, String problem) {
    private static Outcome unknown(String status, String problem) {
      return new Outcome(status, false, -1, problem);
    }
  }

  @FunctionalInterface
  interface Source {
    Status read(int fromLogLine) throws Exception;
  }

  private HopRemoteRun() {}

  /** {@code fromLogLine} continues the log that the engine already copied while it prepared. */
  static Outcome follow(
      Source source,
      int fromLogLine,
      ILogChannel log,
      IRemoteCapableRunConfiguration configuration,
      IVariables variables,
      HopRunProgress progress,
      HopExecutionLifecycle lifecycle)
      throws InterruptedException {
    long interval = millis(variables.resolve(configuration.getServerPollInterval()), 2_000);
    return follow(
        source,
        fromLogLine,
        log,
        millis(variables.resolve(configuration.getServerPollDelay()), 1_000),
        interval,
        progress,
        lifecycle);
  }

  static Outcome follow(
      Source source,
      int fromLogLine,
      ILogChannel log,
      long delay,
      long interval,
      HopRunProgress progress,
      HopExecutionLifecycle lifecycle)
      throws InterruptedException {
    int line = fromLogLine;
    Thread.sleep(delay);
    while (true) {
      lifecycle.checkCancellation();
      try {
        Status status = source.read(line);
        if (progress.silentMillis() > 0) log.logBasic("The Hop server answers again.");
        progress.serverAnswers();
        if (status.description() == null) {
          return Outcome.unknown(
              "unknown",
              "The Hop server no longer has this run; it may have restarted. Its audit shows how"
                  + " far it got.");
        }
        line = status.lastLogLine();
        copy(status.log(), log);
        if (status.ended()) {
          return new Outcome(status.description(), status.ok(), status.errors(), "");
        }
      } catch (InterruptedException cancelled) {
        throw cancelled;
      } catch (BoundedBody.TooLargeException tooLong) {
        // It would be too long every time, so go on after it.
        log.logBasic("Part of the log is too long to be copied here. The audit has it.");
        line = Integer.MAX_VALUE;
      } catch (Exception failure) {
        if (progress.silentMillis() == 0) {
          log.logBasic("The Hop server does not say how the run goes; asking until it does.");
        }
        progress.serverDoesNotAnswer(failure);
      }
      Thread.sleep(interval);
    }
  }

  /**
   * Tells the server to stop a run as often as it takes, whatever happens to this thread: the run
   * goes on there until the server knows. Ends without that only when this process does.
   *
   * @param request asks the server once; false when it did not show that the run stops
   * @return false when the server answers that it cannot do it
   */
  static boolean stop(Callable<Boolean> request, HopRunProgress progress) {
    boolean interrupted = Thread.interrupted();
    int refused = 0;
    long pause = FIRST_STOP_PAUSE_MS;
    try {
      while (true) {
        try {
          boolean stops = request.call();
          progress.serverAnswers();
          if (stops) return true;
        } catch (Exception failure) {
          progress.serverDoesNotAnswer(failure);
          if (!HopServerFailure.isSilence(failure) && ++refused == MAX_REFUSED_STOPS) return false;
        }
        if (progress.abandoned()) return false;
        try {
          Thread.sleep(pause);
        } catch (InterruptedException again) {
          interrupted = true;
        }
        pause = Math.min(pause * 2, MAX_INTERVAL_MS);
      }
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  // The server sends its lines as one text. One event for each keeps them whole in hop_logs.
  private static void copy(String text, ILogChannel log) {
    if (text == null || text.isBlank()) return;
    text.lines()
        .filter(line -> !line.isBlank())
        .forEach(
            line -> {
              if (line.contains("ERROR")) log.logError(line);
              else log.logBasic(line);
            });
  }

  private static long millis(String value, long fallback) {
    return Math.clamp(Const.toLong(value, fallback), MIN_INTERVAL_MS, MAX_INTERVAL_MS);
  }
}
