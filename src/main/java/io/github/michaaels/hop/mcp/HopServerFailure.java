package io.github.michaaels.hop.mcp;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;

/**
 * Says what went wrong with a Hop server and how to fix it. Hop reports these failures with the
 * address and the request, which are not returned.
 */
record HopServerFailure(String code, String message, String hint, boolean timeout) {
  private static final Pattern HTTP_STATUS = Pattern.compile("HTTP Status (\\d{3})");
  private static final int MAX_CAUSES = 20;
  // With these the server answered, though not with what was asked for.
  private static final Set<String> ANSWERS =
      Set.of("HOP_SERVER_UNAUTHORIZED", "HOP_SERVER_NOT_FOUND", "HOP_SERVER_ERROR");

  /** The failure that Hop's client or this connector met, or null when it is another problem. */
  static HopServerFailure of(Throwable failure) {
    HopServerFailure found = null;
    int depth = 0;
    // Clients wrap the reason in a general connection error, so the innermost one is the precise.
    for (Throwable cause = failure; cause != null && depth < MAX_CAUSES; cause = cause.getCause()) {
      HopServerFailure known = known(cause);
      if (known != null) found = known;
      depth++;
    }
    return found;
  }

  /** Whether a request got no answer, because the server or the network to it is off. */
  static boolean isSilence(Throwable failure) {
    int depth = 0;
    for (Throwable cause = failure; cause != null && depth < MAX_CAUSES; cause = cause.getCause()) {
      if (cause instanceof McpException typed && typed.code().startsWith("HOP_SERVER_")) {
        return !ANSWERS.contains(typed.code());
      }
      depth++;
    }
    HopServerFailure known = of(failure);
    return known != null && !ANSWERS.contains(known.code());
  }

  /** Hop Server reads the user and the password in another encoding than Hop sends them. */
  static HopServerFailure unreadableCredentials() {
    return failure(
        "HOP_SERVER_UNAUTHORIZED",
        "The Hop server rejected the user or the password.",
        "One of them has a character, such as ñ or a letter with an accent, that a Hop server"
            + " reads in another way, so it rejects even the right password. Use a password with"
            + " only unaccented letters, digits and signs, in pwd/hop.pwd of the server and in the"
            + " password variable.");
  }

  /** The connection ended without an answer. */
  static HopServerFailure disconnected() {
    return failure(
        "HOP_SERVER_DISCONNECTED",
        "The connection to the Hop server ended before it answered.",
        "Check that it is running, and ask again: it may be restarting.");
  }

  static HopServerFailure ofStatus(int status) {
    if (status == 401 || status == 403) {
      return failure(
          "HOP_SERVER_UNAUTHORIZED",
          "The Hop server rejected the user or the password.",
          "Check username, and that the password variable holds the password of that user in"
              + " pwd/hop.pwd of the server.");
    }
    if (status == 404) {
      return failure(
          "HOP_SERVER_NOT_FOUND",
          "That address answers, but not as a Hop server.",
          "Check port and webAppName, and that nothing else uses that port.");
    }
    return failure(
        "HOP_SERVER_ERROR",
        "The Hop server could not complete the request (HTTP " + status + ").",
        "The log of the server has the details.");
  }

  McpException exception() {
    String text = message + " " + hint;
    return timeout ? McpException.timeout(code, text) : McpException.precondition(code, text, true);
  }

  private static HopServerFailure known(Throwable cause) {
    if (cause instanceof UnknownHostException || cause instanceof UnresolvedAddressException) {
      return failure(
          "HOP_SERVER_HOST_UNKNOWN",
          "The host name of the Hop server does not resolve.",
          "Check hostname in the server metadata, or use the IP address.");
    }
    // Apache HttpClient reports its connection timeout as a kind of SocketTimeoutException.
    if (cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException) {
      return new HopServerFailure(
          "HOP_SERVER_TIMEOUT",
          "The Hop server did not answer in time.",
          "Check that the machine is on, the network and its firewall.",
          true);
    }
    if (cause instanceof NoRouteToHostException) {
      return failure(
          "HOP_SERVER_UNREACHABLE",
          "The network does not reach the host of the Hop server.",
          "Check that the machine is on and in the same network, and its firewall.");
    }
    if (cause instanceof ConnectException) {
      return failure(
          "HOP_SERVER_REFUSED",
          "Nothing accepts connections on the host and port of the Hop server.",
          "Start hop-server there and check the port. A server started on localhost only accepts"
              + " connections from its own machine; start it on the address that it has in your"
              + " network.");
    }
    if (cause instanceof SSLException) {
      return failure(
          "HOP_SERVER_TLS",
          "The secure connection to the Hop server failed.",
          "Check that sslMode matches the server, and that Java trusts its certificate.");
    }
    Matcher status = HTTP_STATUS.matcher(String.valueOf(cause.getMessage()));
    return status.find() ? ofStatus(Integer.parseInt(status.group(1))) : null;
  }

  private static HopServerFailure failure(String code, String message, String hint) {
    return new HopServerFailure(code, message, hint, false);
  }
}
