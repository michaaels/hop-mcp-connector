package io.github.michaaels.hop.mcp;

import java.util.ArrayList;
import org.apache.hop.core.HopEnvironment;
import org.apache.hop.core.encryption.Encr;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.metadata.serializer.multi.MultiMetadataProvider;
import picocli.CommandLine;

/** {@code hop mcp} in a process of its own, to end it as a terminal does. */
final class HopMcpProcess {
  static final String PASSWORD = "SERVER_PASSWORD";

  private HopMcpProcess() {}

  public static void main(String[] options) throws Exception {
    HopEnvironment.init();
    Variables variables = new Variables();
    variables.initializeFrom(null);
    variables.setVariable(PASSWORD, System.getenv(PASSWORD));
    HopMcpCommand command = new HopMcpCommand();
    CommandLine cli = new CommandLine(command);
    command.initialize(
        cli, variables, new MultiMetadataProvider(Encr.getEncoder(), new ArrayList<>(), variables));
    cli.parseArgs(options);
    command.run();
  }
}
