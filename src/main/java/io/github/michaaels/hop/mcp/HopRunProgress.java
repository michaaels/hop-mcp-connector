package io.github.michaaels.hop.mcp;

/** What is known of a run while it goes on. */
final class HopRunProgress {
  private volatile String logChannelId;
  private volatile String serverObjectId;
  private volatile boolean onServer;

  void started(String logChannelId) {
    this.logChannelId = logChannelId;
  }

  /** The run is about to be sent to a Hop server, where it does not end with this process. */
  void goesToServer() {
    onServer = true;
  }

  boolean onServer() {
    return onServer;
  }

  /** {@code serverObjectId} is the id that a Hop server gave to the run. */
  void startedOnServer(String logChannelId, String serverObjectId) {
    this.serverObjectId = serverObjectId;
    this.logChannelId = logChannelId;
  }

  String logChannelId() {
    return logChannelId;
  }

  String serverObjectId() {
    return serverObjectId;
  }
}
