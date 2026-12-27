package io.github.michaaels.hop.mcp;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The errors in a log text of Hop, each one with its reason and without secrets. Hop writes an
 * error as lines that start with the same date and component. The first one is often as general as
 * "Unexpected error"; the reason comes after it, mixed with a stack trace.
 */
final class HopLogErrors {
  /** Longer than any reason that helps, and short enough to read many of them. */
  static final int MAX_TEXT_LENGTH = 2_000;

  // A component can go on writing in the same second, which looks like more of its error.
  private static final int MAX_LINES = 500;
  private static final int MAX_LINE_LENGTH = 10_000;
  private static final int MAX_COLLECTED_LENGTH = 60_000;

  private static final String DATE = "\\d{4}/\\d{2}/\\d{2} \\d{2}:\\d{2}:\\d{2} - ";
  private static final Pattern DATED = Pattern.compile(DATE);
  private static final DateTimeFormatter DATE_FORMAT =
      DateTimeFormatter.ofPattern("uuuu/MM/dd HH:mm:ss - ");
  private static final Pattern FIRST_LINE =
      Pattern.compile("((?:" + DATE + ")?(.+?) - )?ERROR: (.*)");
  private static final Pattern STACK_FRAME =
      Pattern.compile(
          "\\s*(?:at [\\w.$@/<>-]+\\(.*|\\.\\.\\. \\d+ (?:more|common frames omitted))");
  private static final Pattern EXCEPTION =
      Pattern.compile(
          "(?:(?:Caused by|Suppressed): )?(?:[\\w$]+\\.)+[\\w$]*(?:Exception|Error)(?::\\s*(.*))?");
  // The line that every transform ends with. Its words depend on the language of the server.
  private static final Pattern ROW_COUNTS =
      Pattern.compile(".*\\(I=\\d+, ?O=\\d+, ?R=\\d+, ?W=\\d+, ?U=\\d+, ?E=\\d+.*");

  /**
   * @param prefix the date and the component, as every line of the error starts
   * @param component who reported it, such as {@code Sort.0}, or an empty text
   * @param text what it said, without the stack trace
   */
  record LogError(String prefix, String component, String text) {
    /** As the log has it, with its reason. */
    String dated() {
      return prefix + "ERROR: " + text;
    }

    /** Who said what, for a message. */
    String told(int maxLength) {
      String who = component.isEmpty() ? "" : component + ": ";
      return who + shortened(text, Math.max(16, maxLength - who.length()));
    }
  }

  private HopLogErrors() {}

  static List<LogError> of(String log, int max) {
    List<LogError> errors = new ArrayList<>();
    List<String> lines = log.lines().toList();
    for (int i = 0; i < lines.size() && errors.size() < max; i++) {
      Matcher first = FIRST_LINE.matcher(lines.get(i));
      if (!first.matches()) continue;
      String prefix = first.group(1) == null ? "" : first.group(1);
      List<String> said = new ArrayList<>(List.of(bounded(first.group(3))));
      while (i + 1 < lines.size() && continues(lines.get(i + 1), prefix)) {
        String line = lines.get(++i);
        if (said.size() == MAX_LINES) continue;
        said.add(line.length() < prefix.length() ? "" : bounded(line.substring(prefix.length())));
      }
      errors.add(new LogError(prefix, first.group(2) == null ? "" : first.group(2), reason(said)));
    }
    return errors;
  }

  /** Without its end, so that the name of a secret stays with what is left of it. */
  private static String bounded(String line) {
    return line.length() <= MAX_LINE_LENGTH ? line : line.substring(0, MAX_LINE_LENGTH);
  }

  /** Puts each line apart again. Hop's client joins the lines of an answer of a server. */
  static String apart(String joined) {
    return DATED.matcher(joined).replaceAll("\n$0");
  }

  /** The errors that were written in the last part of a log, by the clock of who wrote it. */
  static List<LogError> since(String log, Duration time) {
    LocalDateTime last = null;
    Matcher dates = DATED.matcher(log);
    while (dates.find()) last = date(dates.group());
    LocalDateTime first = last == null ? null : last.minus(time);
    return of(log, Integer.MAX_VALUE).stream()
        .filter(
            error -> {
              Matcher dated = DATED.matcher(error.prefix());
              LocalDateTime date = dated.lookingAt() ? date(dated.group()) : null;
              return first == null || date == null || !date.isBefore(first);
            })
        .toList();
  }

  private static LocalDateTime date(String text) {
    try {
      return LocalDateTime.parse(text, DATE_FORMAT);
    } catch (DateTimeParseException onlyLooksLikeADate) {
      return null;
    }
  }

  /** An error as {@link LogError#dated()} gives it, without its date. */
  static String undated(String error) {
    return DATED.matcher(error).replaceFirst("").replaceFirst(" - ERROR: ", ": ");
  }

  /** The part of a line that Hop wrote as a log line, from its date on, or null without one. */
  static String dated(String line) {
    Matcher date = DATED.matcher(line);
    return date.find() ? line.substring(date.start()) : null;
  }

  /** What an error says, from the lines of its message, without its stack trace or secrets. */
  static String reason(List<String> lines) {
    StringBuilder text = new StringBuilder(lines.getFirst().strip());
    boolean afterTrace = false;
    for (String raw : lines.subList(1, lines.size())) {
      if (STACK_FRAME.matcher(raw).matches()) {
        afterTrace = true;
        continue;
      }
      String line = raw.strip();
      if (line.isEmpty()) continue;
      Matcher exception = EXCEPTION.matcher(line);
      boolean cause = line.startsWith("Caused by: ") || line.startsWith("Suppressed: ");
      // The component went on with something else, which the log does not separate.
      if (ROW_COUNTS.matcher(line).matches()
          || (afterTrace && !cause)
          || text.length() > MAX_COLLECTED_LENGTH) break;
      afterTrace = false;
      String told = exception.matches() ? exception.group(1) : line;
      // An exception repeats the message of its cause.
      if (told != null && !told.isBlank() && text.indexOf(told.strip()) < 0) {
        text.append('\n').append(line);
      }
    }
    // Before it is shortened, which could leave a part of a secret without the name that tells it.
    return shortened(SensitiveData.redactSensitiveText(text.toString()), MAX_TEXT_LENGTH);
  }

  private static boolean continues(String line, String prefix) {
    if (prefix.isEmpty()) {
      return !DATED.matcher(line).lookingAt() && !line.startsWith("ERROR: ");
    }
    return line.equals(prefix.stripTrailing())
        || (line.startsWith(prefix) && !line.startsWith("ERROR: ", prefix.length()));
  }

  /** The start says what failed, and the end is the innermost reason. */
  static String shortened(String text, int maxLength) {
    if (text.length() <= maxLength) return text;
    int end = maxLength / 3;
    int start = maxLength - end - 3;
    return text.substring(0, start) + "\n…\n" + text.substring(text.length() - end);
  }
}
