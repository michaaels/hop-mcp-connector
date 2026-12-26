package io.github.michaaels.hop.mcp;

/**
 * What the person who starts the server lets a client do. Everything is off by default.
 *
 * @param mutation change pipelines and workflows of the project
 * @param metadataMutation change servers, run configurations, audit locations, data profiles and
 *     database connections. A connection can be pointed at any host, so together with a check or a
 *     run it can send the credentials of the project there.
 * @param remoteExecution use the Hop servers of the project: run there, with {@code execution}, and
 *     set up their audit, with {@code metadataMutation}
 */
record HopMcpPermissions(
    boolean deepCheck,
    boolean execution,
    boolean mutation,
    boolean webApi,
    boolean metadataMutation,
    boolean remoteExecution) {
  /** {@code remoteExecution} only widens what another permission reaches. */
  boolean readOnly() {
    return !(deepCheck || execution || mutation || webApi || metadataMutation);
  }
}
