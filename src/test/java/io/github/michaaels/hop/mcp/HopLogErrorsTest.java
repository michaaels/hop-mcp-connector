package io.github.michaaels.hop.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** With logs that Hop 2.20 wrote for these failures. */
class HopLogErrorsTest {
  private static final String DATE = "2026/12/27 06:24:27 - ";

  @Test
  void findsTheReasonBehindAGeneralFirstLine() {
    List<HopLogErrors.LogError> errors =
        HopLogErrors.of(
            log(
                "sales - Execution started for pipeline [sales]",
                "Sort.0 - ERROR: Unexpected error",
                "Sort.0 - org.apache.hop.core.exception.HopException: ",
                "Sort.0 - The field missing specified in the \"Sort\" transform is not in the"
                    + " transforms input stream.",
                "Sort.0 - ",
                "Sort.0 - \tat org.apache.hop.pipeline.transforms.sort.SortRows.processRow(SortRows"
                    + ".java:390)",
                "Sort.0 - \tat java.base/java.lang.Thread.run(Thread.java:1583)",
                "Sort.0 - Finished processing (I=0, O=0, R=1, W=0, U=0, E=1)",
                "sales - Pipeline duration : 0.051 seconds [  0.051\" ]"),
            10);
    assertEquals(1, errors.size());
    HopLogErrors.LogError error = errors.getFirst();
    assertEquals("Sort.0", error.component());
    assertEquals(
        "Unexpected error\nThe field missing specified in the \"Sort\" transform is not in the"
            + " transforms input stream.",
        error.text());
    assertTrue(error.dated().startsWith(DATE + "Sort.0 - ERROR: Unexpected error\nThe field"));
  }

  @Test
  void keepsTheReasonsOfTheCausesOnce() {
    HopLogErrors.LogError error =
        HopLogErrors.of(
                log(
                    "Read CSV.0 - ERROR: Unexpected error",
                    "Read CSV.0 - org.apache.hop.core.exception.HopFileException: ",
                    "Read CSV.0 - ",
                    "Read CSV.0 - An error occurred while creating field mapping",
                    "Read CSV.0 - Could not read from \"file:///no/sales.csv\" because it is not a"
                        + " file.",
                    "Read CSV.0 - ",
                    "Read CSV.0 - Could not read from \"file:///no/sales.csv\" because it is not a"
                        + " file.",
                    "Read CSV.0 - \tat"
                        + " org.apache.hop.core.vfs.HopVfs.getInputStream(HopVfs.java:6)",
                    "Read CSV.0 - Caused by: org.apache.commons.vfs2.FileNotFoundException: Could"
                        + " not read from \"file:///no/sales.csv\" because it is not a file.",
                    "Read CSV.0 - \tat"
                        + " org.apache.commons.vfs2.provider.local.LocalFile.a(L.java:1)",
                    "Read CSV.0 - \t... 5 more",
                    "Read CSV.0 - Caused by: java.io.FileNotFoundException: /no/sales.csv (No such"
                        + " file or directory)",
                    "Read CSV.0 - \tat java.base/java.io.FileInputStream.open0(Native Method)",
                    "Read CSV.0 - \t... 10 more",
                    "Read CSV.0 - Another message of the same transform"),
                10)
            .getFirst();
    assertEquals(
        "Unexpected error\n"
            + "An error occurred while creating field mapping\n"
            + "Could not read from \"file:///no/sales.csv\" because it is not a file.\n"
            + "Caused by: java.io.FileNotFoundException: /no/sales.csv (No such file or directory)",
        error.text());
  }

  @Test
  void separatesTheErrorsAndEndsEachOneWhereAnotherComponentSpeaks() {
    List<HopLogErrors.LogError> errors =
        HopLogErrors.of(
            log(
                "Abort.0 - ERROR: Row nr 1 causing abort",
                "Abort.0 - ERROR: Sales are missing",
                "Load - Using run configuration [on server]",
                "Clean - ERROR: An error occurred executing this action : ",
                "Clean - Couldn't execute SQL: DELETE FROM missing",
                "main - Finished action [Clean] (result=[false])"),
            10);
    assertEquals(
        List.of("Abort.0", "Abort.0", "Clean"),
        errors.stream().map(HopLogErrors.LogError::component).toList());
    assertEquals("Sales are missing", errors.get(1).text());
    assertEquals(
        "Clean: An error occurred executing this action :\n"
            + "Couldn't execute SQL: DELETE FROM missing",
        errors.get(2).told(500));
    assertEquals(2, HopLogErrors.of(log("a - ERROR: 1", "a - ERROR: 2", "a - ERROR: 3"), 2).size());
    assertEquals(List.of(), HopLogErrors.of("", 10));
    assertEquals(List.of(), HopLogErrors.of(log("a - No ERROR here"), 10));
  }

  @Test
  void readsLinesThatHopJoinedAndLinesWithoutADate() {
    String joined =
        "Initialisation failed: "
            + log("Read.0 - ERROR: No connection", "Read.0 - Connection refused", "x - End")
                .replace("\n", "");
    HopLogErrors.LogError error = HopLogErrors.of(HopLogErrors.apart(joined), 10).getFirst();
    assertEquals("No connection\nConnection refused", error.text());
    assertEquals("Read.0", error.component());

    HopLogErrors.LogError plain = HopLogErrors.of("ERROR: one\ntwo\nERROR: three", 10).getFirst();
    assertEquals("one\ntwo", plain.text());
    assertEquals("", plain.component());
    assertEquals("one\ntwo", plain.told(100));
  }

  @Test
  void leavesOutTheErrorsOfEarlierRuns() {
    String log =
        "2026/12/27 06:00:00 - Read.0 - ERROR: Yesterday's problem\n"
            + "2026/12/27 06:24:26 - Read.0 - ERROR: This one\n"
            + "2026/12/27 06:24:30 - General - Something else\n";
    assertEquals(
        List.of("This one"),
        HopLogErrors.since(log, Duration.ofSeconds(10)).stream()
            .map(HopLogErrors.LogError::text)
            .toList());
    assertEquals(2, HopLogErrors.since(log, Duration.ofHours(1)).size());
    assertEquals(1, HopLogErrors.since("ERROR: Without a date", Duration.ZERO).size());
    assertEquals(
        "Read.0: This one\nWhy",
        HopLogErrors.undated("2026/12/27 06:24:26 - Read.0 - ERROR: This one\nWhy"));
  }

  @Test
  void keepsTheStartAndTheInnermostReasonOfALongError() {
    StringBuilder lines = new StringBuilder("a - ERROR: It failed\n");
    for (int i = 0; i < 200; i++) lines.append("a - Reason number ").append(i).append('\n');
    String text = HopLogErrors.of(log(lines.toString().split("\n")), 1).getFirst().text();
    assertTrue(text.length() <= HopLogErrors.MAX_TEXT_LENGTH);
    assertTrue(text.startsWith("It failed\nReason number 0\n"));
    assertTrue(text.endsWith("Reason number 199"));
    assertFalse(text.contains("Reason number 100"));
  }

  @Test
  void hidesASecretThatTheShortenedTextWouldCutInTwo() {
    String secret = "s3cr3t-".repeat(HopLogErrors.MAX_TEXT_LENGTH);
    for (String said :
        List.of(
            "a - ERROR: It failed with token=\"" + secret + "\"",
            // The value on a line of its own, after the date and the component that it starts with
            "a - ERROR: It failed with password:\n" + DATE + "a - " + secret)) {
      HopLogErrors.LogError error = HopLogErrors.of(DATE + said, 1).getFirst();
      assertTrue(error.text().startsWith("It failed with "), error.text());
      assertFalse(error.text().contains("s3cr3t"), error.text());
      assertFalse(error.told(100).contains("s3cr3t"));
      assertFalse(error.dated().contains("s3cr3t"));
    }
  }

  @Test
  @Timeout(5)
  void readsAnErrorThatALotOfLinesFollow() {
    StringBuilder log = new StringBuilder(DATE + "a - ERROR: It failed\n");
    for (int i = 0; i < 60_000; i++) {
      log.append(DATE).append("a - Row ").append(i).append(" of what this component writes\n");
    }
    log.append(DATE).append("b - ERROR: ").append("x".repeat(1_000_000)).append('\n');
    log.append(DATE).append("c - ERROR: The last one\n");
    List<HopLogErrors.LogError> errors = HopLogErrors.of(log.toString(), 10);
    assertEquals(
        List.of("a", "b", "c"), errors.stream().map(HopLogErrors.LogError::component).toList());
    assertTrue(errors.getFirst().text().startsWith("It failed\nRow 0 of"));
    assertEquals("The last one", errors.getLast().text());
  }

  private static String log(String... lines) {
    StringBuilder log = new StringBuilder();
    for (String line : lines) log.append(DATE).append(line).append('\n');
    return log.toString();
  }
}
