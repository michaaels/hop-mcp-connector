package io.github.michaaels.hop.mcp;

import java.util.List;
import java.util.regex.Pattern;

/** What to change when a database refuses a connection, from the text of its error. */
final class HopDatabaseHints {
  private record Hint(Pattern error, String text) {}

  // The first match wins, so the specific errors go before the general ones.
  private static final List<Hint> HINTS =
      List.of(
          hint(
              "database connection .{1,200} not found",
              "The project has no connection with that name: create it, or correct its name in the"
                  + " component."),
          hint(
              "driver.{0,80}(not found|could not be found)|classnotfoundexception|no suitable driver",
              "The JDBC driver is missing: add its jar to lib/jdbc of Hop and restart."),
          hint(
              "public key retrieval is not allowed",
              "Set the attribute EXTRA_OPTION_MYSQL.allowPublicKeyRetrieval to true on a network you"
                  + " trust, or use SSL."),
          hint(
              "server time ?zone value",
              "Set the attribute EXTRA_OPTION_MYSQL.serverTimezone, such as America/Bogota."),
          hint(
              "pkix path|unable to find valid certification path|certificate.{0,40}(unknown|not"
                  + " trusted|verify)",
              "Java does not trust the certificate of the database. Add it to the trust store or,"
                  + " for SQL Server on a network you trust, set the attribute"
                  + " EXTRA_OPTION_MSSQLNATIVE.trustServerCertificate to true."),
          hint(
              "no pg_hba\\.conf entry",
              "PostgreSQL does not accept this user, database or address. Add an entry to"
                  + " pg_hba.conf; when the error says 'no encryption', set the attribute"
                  + " EXTRA_OPTION_POSTGRESQL.sslmode to require."),
          hint(
              "ssl.{0,60}(required|not support|error)|requires? (an? )?(ssl|encrypt|secure)",
              "The database and the connection disagree about encryption: set the SSL option of the"
                  + " database type, such as EXTRA_OPTION_POSTGRESQL.sslmode."),
          hint(
              "ora-12505|ora-12514|ora-12521",
              "Oracle does not know that name. Set connectionType to SID or SERVICE_NAME, whichever"
                  + " databaseName is."),
          hint(
              "password authentication failed|access denied for user|login failed|ora-01017|wrong"
                  + " user ?name or password|28p01|28000|authentication failed|invalid"
                  + " username/password",
              "The database rejected the user or the password: check username and the value of the"
                  + " password variable."),
          hint(
              "unknown database|database .{0,200} (does not exist|not found)|cannot open database|"
                  + "3d000",
              "The server is right but has no database with that name: check databaseName."),
          hint(
              "unknownhost|unknown host|host.{0,80}(unknown|not known)|name or service not known",
              "The host name does not resolve: check hostname, or use the IP address."),
          hint(
              "no route to host|network is unreachable",
              "The network does not reach the host: check that it is on, the network and its"
                  + " firewall."),
          hint(
              "refused",
              "Nothing accepts connections on that host and port: check both, that the database is"
                  + " running and that it accepts connections from other machines."),
          hint(
              "timed? ?out|timeout",
              "The database did not answer in time: check hostname, port, the network and its"
                  + " firewall."));

  private HopDatabaseHints() {}

  static String of(String error) {
    if (error == null) return "";
    for (Hint hint : HINTS) if (hint.error().matcher(error).find()) return hint.text();
    return "";
  }

  private static Hint hint(String error, String text) {
    return new Hint(Pattern.compile(error, Pattern.CASE_INSENSITIVE | Pattern.DOTALL), text);
  }
}
