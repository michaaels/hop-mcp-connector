package io.github.michaaels.hop.mcp;

import org.apache.hop.core.Const;
import org.apache.hop.core.logging.ILogChannel;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.server.IRemoteCapableRunConfiguration;

/**
 * Follows a run on a Hop server. Hop's engines give up on the first poll that fails, and the one
 * for pipelines then waits forever; this one asks with bounded requests and lives through a brief
 * cut.
 */
final class HopRemoteRun {
  static final long MAX_SILENCE_MS = 60_000;
  private static final long MIN_INTERVAL_MS = 500;
  private static final long MAX_INTERVAL_MS = 30_000;

  /** An engine that runs a definition on a Hop server. */
  interface Engine {
    Outcome run(HopRunProgress progress, HopExecutionLifecycle lifecycle) throws Exception;

    /** Asks the server to stop the run. False when the server could not be told. */
    boolean stopOnServer();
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
      HopExecutionLifecycle lifecycle)
      throws InterruptedException {
    long interval = millis(variables.resolve(configuration.getServerPollInterval()), 2_000);
    return follow(
        source,
        fromLogLine,
        log,
        millis(variables.resolve(configuration.getServerPollDelay()), 1_000),
        interval,
        MAX_SILENCE_MS,
        lifecycle);
  }

  static Outcome follow(
      Source source,
      int fromLogLine,
      ILogChannel log,
      long delay,
      long interval,
      long maxSilence,
      HopExecutionLifecycle lifecycle)
      throws InterruptedException {
    int line = fromLogLine;
    long answered = System.nanoTime();
    Thread.sleep(delay);
    while (true) {
      lifecycle.checkCancellation();
      try {
        Status status = source.read(line);
        if (status.description() == null) {
          return Outcome.unknown(
              "unknown",
              "The Hop server no longer has this run; it may have restarted. Its audit shows how far"
                  + " it got.");
        }
        answered = System.nanoTime();
        line = status.lastLogLine();
        copy(status.log(), log);
        if (status.ended()) {
          return new Outcome(status.description(), status.ok(), status.errors(), "");
        }
      } catch (InterruptedException cancelled) {
        throw cancelled;
      } catch (Exception failure) {
        if ((System.nanoTime() - answered) / 1_000_000 >= maxSilence) {
          HopServerFailure known = HopServerFailure.of(failure);
          return Outcome.unknown(
              "connection lost",
              "The Hop server stopped answering, so the end of the run is not known; it may still go"
                  + " on there. "
                  + (known == null ? "" : known.message() + " ")
                  + "Read its audit when the server answers again.");
        }
        log.logBasic("The Hop server does not answer; asking again.");
      }
      Thread.sleep(interval);
    }
  }

  // The server sends its lines as one text. One event for each keeps them whole in hop_logs.
  private static void copy(String text, ILogChannel log) {
    if (text == null || text.isBlank()) return;
    text.lines()
        .filter(line -> !line.isBlank())
        .forEach(
            line -> {
              if (isError(line)) log.logError(line);
              else log.logBasic(line);
            });
  }

  /** Whether a line of Hop's log text is an error: the text has no other mark for its level. */
  static boolean isError(String line) {
    return line.contains("ERROR");
  }

  private static long millis(String value, long fallback) {
    return Math.clamp(Const.toLong(value, fallback), MIN_INTERVAL_MS, MAX_INTERVAL_MS);
  }
}
