package io.github.michaaels.hop.mcp;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The values a caller may store in metadata.
 *
 * <p>Hop puts the host, port and database name of a connection in its JDBC URL as they are, and a
 * URL option can run code (H2's {@code INIT}, for one). A value is therefore plain text or
 * variables, never an option, and a secret is always a variable, so that it does not pass through
 * the client.
 */
final class HopMetadataRules {
  static final int MAX_NAME_LENGTH = 128;
  static final int MAX_TEXT_LENGTH = 4_096;

  private static final String VARIABLE_NAME = "[A-Za-z_][A-Za-z0-9_.-]{0,127}";
  private static final Pattern VARIABLE =
      Pattern.compile("\\$\\{(" + VARIABLE_NAME + ")}|%%(" + VARIABLE_NAME + ")%%");
  private static final Pattern URL_PASSWORD = Pattern.compile("://[^/\\s:@]*:[^/\\s@]+@");
  private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}&&[^\\n\\t]]");

  private static final Pattern HOST = Pattern.compile("[A-Za-z0-9._:,\\[\\]-]*");
  private static final Pattern DIGITS = Pattern.compile("[0-9]{1,12}");
  private static final Pattern DATABASE = Pattern.compile("[\\p{L}\\p{N} _.$#-]*");
  private static final Pattern ORACLE_DATABASE = Pattern.compile("[/:]?[\\p{L}\\p{N}_.$#-]*");
  private static final Pattern DATABASE_FILE = Pattern.compile("[\\p{L}\\p{N} _.$#:/\\\\-]*");
  private static final Pattern IDENTIFIER = Pattern.compile("[\\p{L}\\p{N}_$#-]*");
  private static final Pattern OPTION_VALUE = Pattern.compile("[A-Za-z0-9_.:/+-]*");

  private static final Set<String> WINDOWS_DEVICES =
      Set.of(
          "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7",
          "COM8", "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");

  /** Databases whose name is a file when they are not reached through a host. */
  static final Set<String> FILE_DATABASES =
      Set.of("H2", "SQLITE", "DUCKDB", "DERBY", "HYPERSONIC", "MSACCESS", "FIREBIRD", "INTERBASE");

  /**
   * JDBC options that fix a connection without letting it run code, read files or load classes. Any
   * other option is set in Hop.
   */
  static final Set<String> JDBC_OPTIONS =
      Set.of(
          "ApplicationName",
          "allowPublicKeyRetrieval",
          "applicationIntent",
          "applicationName",
          "characterEncoding",
          "charSet",
          "charset",
          "connectTimeout",
          "connectionTimeZone",
          "currentSchema",
          "defaultFetchSize",
          "defaultRowFetchSize",
          "encoding",
          "encrypt",
          "forceConnectionTimeZoneToSession",
          "hostNameInCertificate",
          "loginTimeout",
          "multiSubnetFailover",
          "prepareThreshold",
          "reWriteBatchedInserts",
          "requireSSL",
          "rewriteBatchedStatements",
          "role",
          "schema",
          "sendStringParametersAsUnicode",
          "serverTimezone",
          "socketTimeout",
          "sslMode",
          "sslmode",
          "stringtype",
          "targetServerType",
          "tcpKeepAlive",
          "tinyInt1isBit",
          "trustServerCertificate",
          "useCompression",
          "useCursorFetch",
          "useSSL",
          "useUnicode",
          "verifyServerCertificate",
          "zeroDateTimeBehavior");

  private HopMetadataRules() {}

  /** A name Hop can use as a file on any system. Its file stays in the folder of its type. */
  static String requireName(String name) {
    if (name == null || name.isBlank()) throw new IllegalArgumentException("name is required");
    if (name.length() > MAX_NAME_LENGTH) {
      throw new IllegalArgumentException("name exceeds " + MAX_NAME_LENGTH + " characters");
    }
    String base = name.contains(".") ? name.substring(0, name.indexOf('.')) : name;
    if (!name.equals(name.strip())
        || name.startsWith(".")
        || name.endsWith(".")
        || name.matches(".*[\\p{Cntrl}/\\\\:*?\"<>|%$#{}].*")
        || WINDOWS_DEVICES.contains(base.toUpperCase(Locale.ROOT))) {
      throw new IllegalArgumentException(
          "name cannot be a path or a variable, start or end with a dot or space, or contain"
              + " any of / \\ : * ? \" < > | % $ # { }");
    }
    return name;
  }

  static boolean isOnlyVariables(String value) {
    return value != null && !value.isEmpty() && VARIABLE.matcher(value).replaceAll("").isEmpty();
  }

  /** The names of the variables in a value, in order. */
  static List<String> variables(String value) {
    List<String> names = new ArrayList<>();
    if (value == null) return names;
    Matcher matcher = VARIABLE.matcher(value);
    while (matcher.find())
      names.add(matcher.group(1) == null ? matcher.group(2) : matcher.group(1));
    return names;
  }

  /** Why any text cannot be stored, or null when it can. */
  static String textProblem(String value) {
    if (value.length() > MAX_TEXT_LENGTH) return "exceeds " + MAX_TEXT_LENGTH + " characters";
    if (value.contains(SensitiveData.REDACTED)) {
      return "holds the marker shown in place of a secret; leave the property out to keep it";
    }
    if (CONTROL.matcher(value).find()) return "holds control characters";
    if (value.contains("#{") || value.contains("$[")) {
      return "holds a resolver or hexadecimal expression; set those in Hop";
    }
    if (withoutVariables(value).contains("${")) return "holds a variable that is not valid";
    if (URL_PASSWORD.matcher(value).find()) {
      return "holds a password in a URL; use a variable for the whole value";
    }
    return null;
  }

  static String secretProblem(String value) {
    return value.isEmpty() || isOnlyVariables(value)
        ? null
        : "only takes a variable, such as ${DB_PASSWORD}, so that no secret passes through this"
            + " server";
  }

  static String hostProblem(String value) {
    return matches(HOST, value) ? null : "is not a host name, an address or a variable";
  }

  static String portProblem(String value) {
    if (value.isEmpty() || isOnlyVariables(value)) return null;
    if (DIGITS.matcher(value).matches()) {
      long port = Long.parseLong(value);
      if (port >= 1 && port <= 65_535) return null;
    }
    return "is not a port from 1 to 65535 or a variable";
  }

  static String numberProblem(String value) {
    return value.isEmpty() || isOnlyVariables(value) || DIGITS.matcher(value).matches()
        ? null
        : "is not a whole number or a variable";
  }

  static String identifierProblem(String value) {
    return matches(IDENTIFIER, value) ? null : "is not a plain name or a variable";
  }

  static String optionValueProblem(String value) {
    return matches(OPTION_VALUE, value) ? null : "is not a plain value or a variable";
  }

  /** Whether a JDBC option, by its attribute name, turns off the check of the certificate. */
  static boolean trustsAnyCertificate(String attribute, String value) {
    String option = attribute.substring(attribute.indexOf('.') + 1);
    return "trustServerCertificate".equals(option) && "true".equalsIgnoreCase(value)
        || "verifyServerCertificate".equals(option) && "false".equalsIgnoreCase(value);
  }

  static boolean isFileDatabase(String databaseType) {
    return databaseType != null && FILE_DATABASES.contains(databaseType.toUpperCase(Locale.ROOT));
  }

  /** Why a database name cannot be stored: it ends up in the JDBC URL, where options follow it. */
  static String databaseProblem(String databaseType, String value) {
    Pattern allowed =
        isFileDatabase(databaseType)
            ? DATABASE_FILE
            : "ORACLE".equalsIgnoreCase(databaseType) ? ORACLE_DATABASE : DATABASE;
    if (matches(allowed, value) && !value.contains("//")) return null;
    return "is not a plain database name; JDBC options and URLs are set in Hop";
  }

  private static boolean matches(Pattern allowed, String value) {
    return allowed.matcher(withoutVariables(value)).matches();
  }

  private static String withoutVariables(String value) {
    return VARIABLE.matcher(value).replaceAll("");
  }
}
