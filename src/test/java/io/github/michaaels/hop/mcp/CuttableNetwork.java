package io.github.michaaels.hop.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** A port that leads to another one of this machine, until it is cut. */
final class CuttableNetwork implements AutoCloseable {
  final int port;
  private final int target;
  private final Set<Socket> open = ConcurrentHashMap.newKeySet();
  private ServerSocket listener;

  CuttableNetwork(int target) throws Exception {
    this.target = target;
    this.port = HopServerFixture.freePort();
    restore();
  }

  /** Lets the connections through again. */
  synchronized void restore() throws IOException {
    ServerSocket accepting = new ServerSocket();
    accepting.setReuseAddress(true);
    accepting.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
    listener = accepting;
    background(
        () -> {
          while (true) {
            Socket client = accepting.accept();
            Socket server = new Socket(InetAddress.getLoopbackAddress(), target);
            open.add(client);
            open.add(server);
            background(() -> copy(client, server));
            background(() -> copy(server, client));
          }
        });
  }

  /** Ends the connections and accepts no more. */
  synchronized void cut() throws IOException {
    listener.close();
    for (Socket socket : open) socket.close();
    open.clear();
  }

  @Override
  public void close() throws IOException {
    cut();
  }

  private void copy(Socket from, Socket to) throws IOException {
    try (from;
        to;
        InputStream input = from.getInputStream()) {
      input.transferTo(to.getOutputStream());
    } finally {
      open.remove(from);
      open.remove(to);
    }
  }

  private interface Work {
    void run() throws IOException;
  }

  private static void background(Work work) {
    Thread thread =
        new Thread(
            () -> {
              try {
                work.run();
              } catch (IOException cut) {
                // That is what this is for.
              }
            });
    thread.setDaemon(true);
    thread.start();
  }
}
