package io.github.michaaels.hop.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HopDatabaseHintsTest {
  @Test
  void saysWhatToChangeForTheErrorsOfEachDatabase() {
    Map<String, String> errors = new LinkedHashMap<>();
    // PostgreSQL
    errors.put(
        "Connection to db:5432 refused. Check that the hostname and port", "Nothing accepts");
    errors.put("FATAL: password authentication failed for user \"etl\"", "rejected the user");
    errors.put("FATAL: database \"sales\" does not exist", "check databaseName");
    errors.put(
        "FATAL: no pg_hba.conf entry for host \"10.0.0.5\", user \"etl\", no encryption",
        "pg_hba.conf");
    // MySQL and MariaDB
    errors.put(
        "Access denied for user 'etl'@'10.0.0.5' (using password: YES)", "rejected the user");
    errors.put("Unknown database 'sales'", "check databaseName");
    errors.put("Public Key Retrieval is not allowed", "allowPublicKeyRetrieval");
    errors.put("The server time zone value 'COT' is unrecognized", "serverTimezone");
    // SQL Server
    errors.put("Login failed for user 'etl'.", "rejected the user");
    errors.put(
        "The driver could not establish a secure connection to SQL Server by using Secure Sockets"
            + " Layer (SSL) encryption. PKIX path building failed",
        "trustServerCertificate");
    // Oracle
    errors.put(
        "ORA-12514: Cannot connect to database. Service XE is not registered", "SERVICE_NAME");
    errors.put(
        "ORA-01017: invalid credential or not authorized; logon denied", "rejected the user");
    // The network and the driver
    errors.put("java.net.UnknownHostException: db.invalid", "does not resolve");
    errors.put("java.net.NoRouteToHostException: No route to host", "does not reach the host");
    errors.put("The connection attempt timed out", "did not answer in time");
    errors.put(
        "Driver class 'com.mysql.cj.jdbc.Driver' could not be found, make sure the 'MySQL' driver"
            + " (jar file) is installed.",
        "lib/jdbc");
    errors.forEach(
        (error, expected) -> {
          String hint = HopDatabaseHints.of("Error connecting to database\n" + error);
          assertTrue(hint.contains(expected), error + " -> " + hint);
          assertTrue(hint.length() <= HopConnectionService.MAX_HINT_LENGTH);
        });
  }

  @Test
  void tellsAConnectionThatIsNotThereFromADatabaseThatIsNot() {
    for (String name : new String[] {"sales", "my driver"}) {
      String hint =
          HopDatabaseHints.of(
              "Relational database connection '"
                  + name
                  + "' not found. Please verify the connection name in the transform"
                  + " configuration.");
      assertTrue(hint.contains("no connection with that name"), hint);
    }
  }

  @Test
  void doesNotGuess() {
    assertEquals("", HopDatabaseHints.of("ERROR: syntax error at or near \"SELEC\""));
    assertEquals("", HopDatabaseHints.of(null));
  }
}
