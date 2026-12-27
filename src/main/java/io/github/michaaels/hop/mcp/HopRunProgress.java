package io.github.michaaels.hop.mcp;

/** What is known of a run while it goes on. */
final class HopRunProgress {
  private volatile String logChannelId;
  private volatile String serverObjectId;
  private volatile HopRemoteSetup setup;
  private volatile boolean onServer;
  private volatile boolean abandoned;
  private volatile boolean silent;
  private volatile String silence = "";
  private volatile long lastAnswer = System.nanoTime();

  void started(String logChannelId) {
    this.logChannelId = logChannelId;
  }

  /** The run is about to be sent to a Hop server, where it does not end with this process. */
  void goesToServer(HopRemoteSetup setup) {
    this.setup = setup;
    serverAnswers();
    onServer = true;
  }

  boolean onServer() {
    return onServer;
  }

  /** Where the run goes to, or null when it runs here. */
  HopRemoteSetup setup() {
    return setup;
  }

  /** {@code serverObjectId} is the id that a Hop server gave to the run. */
  void startedOnServer(String logChannelId, String serverObjectId) {
    this.serverObjectId = serverObjectId;
    this.logChannelId = logChannelId;
  }

  void serverAnswers() {
    lastAnswer = System.nanoTime();
    silent = false;
  }

  /** The server did not say how the run goes, or that it stops it, and why. */
  void serverDoesNotAnswer(Exception why) {
    // Other failures can hold what the server sent.
    silence = why instanceof McpException known ? known.getMessage() : "";
    silent = true;
  }

  /** Why the server does not answer, or an empty text. */
  String silence() {
    return silence;
  }

  /** Since when the Hop server does not answer what it is asked for the run, or 0 while it does. */
  long silentMillis() {
    return silent ? Math.max(1, (System.nanoTime() - lastAnswer) / 1_000_000) : 0;
  }

  /** Nobody waits for this run any more, because this process ends. */
  void abandon() {
    abandoned = true;
  }

  boolean abandoned() {
    return abandoned;
  }

  String logChannelId() {
    return logChannelId;
  }

  String serverObjectId() {
    return serverObjectId;
  }
}
