package io.github.michaaels.hop.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.apache.hop.core.HopClientEnvironment;
import org.apache.hop.core.logging.HopLogStore;
import org.apache.hop.core.logging.LogChannel;
import org.apache.hop.core.logging.LoggingObjectType;
import org.apache.hop.core.logging.LoggingRegistry;
import org.apache.hop.core.logging.SimpleLoggingObject;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.metadata.serializer.memory.MemoryMetadataProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HopSessionLogTest {
  @TempDir Path project;

  @BeforeAll
  static void initializeHop() throws Exception {
    HopClientEnvironment.init();
  }

  @Test
  void pagesTheLogOfARunWithWhatItStarted() throws Exception {
    LogChannel run =
        new LogChannel(new SimpleLoggingObject("run", LoggingObjectType.PIPELINE, null));
    LogChannel transform =
        new LogChannel(
            new SimpleLoggingObject(
                "transform",
                LoggingObjectType.TRANSFORM,
                LoggingRegistry.getInstance().getLoggingObject(run.getLogChannelId())));
    LogChannel other = new LogChannel("another run");
    for (int line = 0; line < 120; line++) {
      (line % 2 == 0 ? run : transform).logBasic("line " + line + ".");
      other.logBasic("of another run");
    }
    other.logBasic("the end of another run");

    try (HopMcpService service =
        new HopMcpService(
            new ProjectFiles(project.toRealPath()),
            new Variables(),
            new MemoryMetadataProvider(),
            new HopMcpPermissions(false, true, false, false, false, false),
            null,
            HopSemanticEventSink.NONE)) {
      String channel = run.getLogChannelId();
      Map<String, Object> end = service.logs(channel, false, -1, 0);
      assertEquals(lines(70, 120), messages(end));
      assertEquals(true, end.get("truncated"));
      Map<String, Object> before = service.logs(channel, false, -1, (int) end.get("from"));
      assertEquals(lines(20, 70), messages(before));
      Map<String, Object> first = service.logs(channel, false, -1, (int) before.get("from"));
      assertEquals(lines(0, 20), messages(first));
      assertEquals(false, first.get("truncated"));

      Map<String, Object> onward = service.logs(channel, false, 0, 0);
      assertEquals(lines(0, 50), messages(onward));
      assertEquals(true, onward.get("truncated"));
      onward = service.logs(channel, false, (int) onward.get("to"), 0);
      assertEquals(lines(50, 100), messages(onward));
      onward = service.logs(channel, false, (int) onward.get("to"), 0);
      assertEquals(lines(100, 120), messages(onward));
      assertEquals(false, onward.get("truncated"));
      assertEquals(HopLogStore.getLastBufferLineNr(), onward.get("to"));

      List<String> everything = messages(service.logs(null, true, -1, 0));
      assertEquals(50, everything.size());
      assertEquals("the end of another run", everything.getLast());
      assertFalse(messages(service.logs(transform.getLogChannelId(), false, -1, 0)).isEmpty());
    }
  }

  private static List<String> lines(int from, int to) {
    return IntStream.range(from, to).mapToObj(line -> "line " + line + ".").toList();
  }

  private static List<String> messages(Map<String, Object> page) {
    return ((List<?>) page.get("events"))
        .stream()
            .map(event -> String.valueOf(((Map<?, ?>) event).get("message")))
            .map(message -> message.substring(message.indexOf(" - ") + 3))
            .toList();
  }
}
