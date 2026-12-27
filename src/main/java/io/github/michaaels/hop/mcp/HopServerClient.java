package io.github.michaaels.hop.mcp;

import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;
import org.apache.hop.core.encryption.Encr;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.pipeline.Pipeline;
import org.apache.hop.server.HopServerMeta;
import org.apache.hop.server.ServerConnectionManager;
import org.apache.hop.www.GetPipelineStatusServlet;
import org.apache.hop.www.GetWorkflowStatusServlet;
import org.apache.hop.www.HopServerPipelineStatus;
import org.apache.hop.www.HopServerWorkflowStatus;
import org.apache.hop.www.RemoteHopServer;
import org.apache.hop.www.RemovePipelineServlet;
import org.apache.hop.www.RemoveWorkflowServlet;
import org.apache.hop.www.StopPipelineServlet;
import org.apache.hop.www.StopWorkflowServlet;

/**
 * Requests to a Hop server that end in a bounded time. Hop's own client has no time limit, so a
 * machine that goes off would keep it waiting; it also cannot write metadata, because it sends JSON
 * with a content type that the REST API of the server refuses.
 */
final class HopServerClient {
  static final int MAX_METADATA_BYTES = 1024 * 1024;
  // A status carries the log written since the last one, compressed.
  static final int MAX_STATUS_BYTES = 16 * 1024 * 1024;

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);
  private static final Duration STOP_TIMEOUT = Duration.ofSeconds(5);
  private static final long STOP_CHECK_MS = 100;
  private static final String METADATA_PATH = "/hop/api/v1/metadata/";

  private static boolean verificationKept;

  private record Answer(int status, String body) {}

  private final HopServerMeta server;
  private final IVariables variables;
  private final Duration requestTimeout;

  HopServerClient(HopServerMeta server, IVariables variables) {
    this(server, variables, REQUEST_TIMEOUT);
  }

  HopServerClient(HopServerMeta server, IVariables variables, Duration requestTimeout) {
    this.server = server;
    this.variables = variables;
    this.requestTimeout = requestTimeout;
    keepCertificateVerification();
  }

  /**
   * The first time that Hop talks to a Hop server, it replaces the default TLS context of the JVM
   * with one that accepts any certificate. Let that happen now and put the original back, so that
   * the other connections of this process, such as those of JDBC drivers, are still verified.
   */
  static synchronized void keepCertificateVerification() {
    if (verificationKept) return;
    try {
      SSLContext original = SSLContext.getDefault();
      ServerConnectionManager.getInstance();
      SSLContext.setDefault(original);
      verificationKept = true;
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("The default TLS context is not available", unavailable);
    }
  }

  /**
   * Ends the wait for something that Hop's own client does. Its thread cannot be stopped while it
   * reads, so it is left to end with the connection.
   */
  static <T> T within(Duration limit, Callable<T> work) throws Exception {
    FutureTask<T> task = new FutureTask<>(work);
    Thread thread = new Thread(task, "hop-mcp-connector-server-read");
    thread.setDaemon(true);
    thread.start();
    try {
      return task.get(limit.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException late) {
      throw HopServerFailure.of(new HttpTimeoutException("no answer")).exception();
    } catch (ExecutionException failed) {
      if (failed.getCause() instanceof Exception cause) throw cause;
      throw failed;
    } finally {
      task.cancel(true);
    }
  }

  /** Fails at once when nothing listens there, before Hop's client waits for it. */
  void requireListener(Duration timeout) throws IOException {
    if (!resolve(server.getProxyHostname()).isEmpty()) return;
    String port = resolve(server.getPort()).strip();
    int number = port.isEmpty() ? (server.isSslMode() ? 443 : 80) : number(port);
    try (Socket socket = new Socket()) {
      InetSocketAddress address = new InetSocketAddress(resolve(server.getHostname()), number);
      if (address.isUnresolved()) throw new UnknownHostException();
      socket.connect(address, Math.toIntExact(Math.max(1, timeout.toMillis())));
    }
  }

  // ---- Runs

  HopServerPipelineStatus pipelineStatus(String name, String id, int fromLogLine) throws Exception {
    return HopServerPipelineStatus.fromXml(
        status(GetPipelineStatusServlet.CONTEXT_PATH, name, id, "&from=" + fromLogLine));
  }

  HopServerWorkflowStatus workflowStatus(String name, String id, int fromLogLine) throws Exception {
    return HopServerWorkflowStatus.fromXml(
        status(GetWorkflowStatusServlet.CONTEXT_PATH, name, id, "&from=" + fromLogLine));
  }

  void stopPipeline(String name, String id) throws Exception {
    delivered(() -> status(StopPipelineServlet.CONTEXT_PATH, name, id, ""));
  }

  /**
   * Hop answers that a workflow started a moment before it does, and a workflow that starts forgets
   * that it was stopped. So this repeats the stop until the server shows that it holds.
   *
   * @return false when the server did not show that in time
   */
  boolean stopWorkflow(String name, String id) throws Exception {
    long limit = Math.min(STOP_TIMEOUT.toNanos(), requestTimeout.toNanos());
    return delivered(
        () -> {
          long deadline = System.nanoTime() + limit;
          while (true) {
            status(StopWorkflowServlet.CONTEXT_PATH, name, id, "");
            if (stopHolds(workflowStatus(name, id, Integer.MAX_VALUE))) return true;
            if (System.nanoTime() >= deadline) return false;
            Thread.sleep(STOP_CHECK_MS);
          }
        });
  }

  /** "Stopped" alone is not enough: that is also what a workflow says that did not start yet. */
  private static boolean stopHolds(HopServerWorkflowStatus status) {
    return status.getStatusDescription() == null
        || status.isFinished()
        || status.getExecutionEndDate() != null
        || Pipeline.STRING_HALTING.equalsIgnoreCase(status.getStatusDescription());
  }

  /**
   * Takes a pipeline that did not start off the server. It is stopped first, in case it did start
   * and only the answer was lost: Hop does not stop what it takes off.
   */
  void removePipeline(String name, String id) throws Exception {
    delivered(
        () -> {
          status(StopPipelineServlet.CONTEXT_PATH, name, id, "");
          return status(RemovePipelineServlet.CONTEXT_PATH, name, id, "");
        });
  }

  void removeWorkflow(String name, String id) throws Exception {
    delivered(
        () -> {
          status(StopWorkflowServlet.CONTEXT_PATH, name, id, "");
          return status(RemoveWorkflowServlet.CONTEXT_PATH, name, id, "");
        });
  }

  /**
   * Does what ends a run, and waits for it whatever happens to this thread. A session that ends
   * interrupts the threads of a run more than once, and an interruption takes a request back that
   * is on its way: the run would go on on the server. Each request has its own time limit.
   */
  private static <T> T delivered(Callable<T> work) throws Exception {
    FutureTask<T> task = new FutureTask<>(work);
    Thread thread = new Thread(task, "hop-mcp-connector-server-stop");
    thread.setDaemon(true);
    thread.start();
    boolean interrupted = false;
    try {
      while (true) {
        try {
          return task.get();
        } catch (InterruptedException again) {
          interrupted = true;
        }
      }
    } catch (ExecutionException failed) {
      throw failed.getCause() instanceof Exception cause ? cause : failed;
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  private String status(String path, String name, String id, String more) throws Exception {
    Answer answer =
        send(
            "GET",
            path + "/?name=" + encoded(name) + "&id=" + encoded(id) + "&xml=Y" + more,
            null,
            MAX_STATUS_BYTES);
    require(answer);
    // Hop's client joins the lines of an answer, and its parser of the log counts on that.
    return answer.body().replace("\r", "").replace("\n", "");
  }

  // ---- Metadata

  /** The object as the server stores it, or null when it has none with that name. */
  String readMetadata(String type, String name) throws Exception {
    // To ask for an object that it does not have leaves an error with its trace in its log.
    Answer names = metadata("GET", "list/" + type, null);
    if (names.status() == 404) {
      // A server without this API also answers 404, so ask for something that every one has.
      if (metadata("GET", "types", null).status() == 404) {
        throw McpException.validation(
            "HOP_SERVER_WITHOUT_METADATA_API",
            "This Hop server has no metadata API; it needs Hop 2.20 or later.");
      }
      return null;
    }
    require(names);
    if (!contains(names.body(), name)) return null;
    Answer answer = metadata("GET", type + "/" + encoded(name), null);
    if (answer.status() == 404) return null;
    require(answer);
    return answer.body();
  }

  private static boolean contains(String names, String name) throws IOException {
    for (Object item : new JacksonMcpJsonMapperSupplier().get().readValue(names, List.class)) {
      // Not every file system tells them apart.
      if (name.equalsIgnoreCase(String.valueOf(item))) return true;
    }
    return false;
  }

  void saveMetadata(String type, String json) throws Exception {
    require(metadata("POST", type, json));
  }

  void deleteMetadata(String type, String name) throws Exception {
    require(metadata("DELETE", type + "/" + encoded(name), null));
  }

  private Answer metadata(String method, String path, String json) throws Exception {
    return send(method, METADATA_PATH + path, json, MAX_METADATA_BYTES);
  }

  // ---- HTTP

  private void require(Answer answer) throws McpException {
    if (answer.status() < 200 || answer.status() >= 300) {
      throw explained(HopServerFailure.ofStatus(answer.status())).exception();
    }
  }

  /** The same failure or, for a rejected password that this server cannot read, why that is. */
  HopServerFailure explained(HopServerFailure failure) {
    return failure != null
            && "HOP_SERVER_UNAUTHORIZED".equals(failure.code())
            && !StandardCharsets.US_ASCII.newEncoder().canEncode(credentials())
        ? HopServerFailure.unreadableCredentials()
        : failure;
  }

  /** The user and the password as they are sent, or an empty text without a user. */
  private String credentials() {
    String user = resolve(server.getUsername());
    return user.isEmpty()
        ? ""
        : user + ":" + Encr.decryptPasswordOptionallyEncrypted(resolve(server.getPassword()));
  }

  private Answer send(String method, String path, String json, int maxBytes) throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(
                URI.create(new RemoteHopServer(server).constructUrl(variables, path)))
            .timeout(requestTimeout)
            .method(
                method,
                json == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(json));
    if (json != null) request.header("Content-Type", "application/json");
    String credentials = credentials();
    if (!credentials.isEmpty()) {
      request.header(
          "Authorization",
          "Basic "
              + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8)));
    }
    HttpClient client = client();
    CompletableFuture<HttpResponse<byte[]>> pending =
        client.sendAsync(
            request.build(),
            ignored ->
                new BoundedBody(maxBytes, "The answer of the Hop server exceeds its size limit"));
    try {
      // The timeout of the request ends with the headers; this one covers the body as well.
      HttpResponse<byte[]> response = pending.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
      return new Answer(response.statusCode(), new String(response.body(), StandardCharsets.UTF_8));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw interrupted;
    } catch (TimeoutException late) {
      throw HopServerFailure.of(new HttpTimeoutException("incomplete answer")).exception();
    } catch (ExecutionException failed) {
      Throwable failure = failed.getCause();
      HopServerFailure known = HopServerFailure.of(failure);
      if (known != null) throw known.exception();
      if (failure instanceof BoundedBody.TooLargeException tooLarge) throw tooLarge;
      if (failure instanceof IOException) throw HopServerFailure.disconnected().exception();
      throw new IOException("The request to the Hop server failed", failure);
    } finally {
      pending.cancel(true);
      client.shutdownNow();
    }
  }

  private HttpClient client() {
    HttpClient.Builder client =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER);
    String proxy = resolve(server.getProxyHostname());
    String port = resolve(server.getProxyPort()).strip();
    String direct = resolve(server.getNonProxyHosts());
    if (!proxy.isEmpty()
        && !port.isEmpty()
        && (direct.isEmpty() || !resolve(server.getHostname()).matches(direct))) {
      client.proxy(ProxySelector.of(new InetSocketAddress(proxy, number(port))));
    }
    return client.build();
  }

  private static int number(String port) {
    try {
      int number = Integer.parseInt(port);
      if (number > 0 && number <= 65_535) return number;
    } catch (NumberFormatException invalid) {
      // Reported below, as any other port that is not valid.
    }
    throw new IllegalArgumentException("The port of the Hop server is not from 1 to 65535");
  }

  private static String encoded(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private String resolve(String value) {
    String resolved = value == null ? null : variables.resolve(value);
    return resolved == null ? "" : resolved;
  }
}
