package io.github.michaaels.hop.mcp;

/** What is known of a run while it goes on. */
final class HopRunProgress {
  private volatile String logChannelId;
  private volatile String serverObjectId;

  void started(String logChannelId) {
    this.logChannelId = logChannelId;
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
