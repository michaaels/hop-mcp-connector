package io.github.michaaels.hop.mcp;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.commons.lang3.StringUtils;
import org.apache.hop.core.Const;
import org.apache.hop.core.config.plugin.ConfigPlugin;
import org.apache.hop.core.config.plugin.IConfigOptions;
import org.apache.hop.core.encryption.Encr;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.logging.HopLogStore;
import org.apache.hop.core.logging.ILogChannel;
import org.apache.hop.core.logging.LogChannel;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.hop.Hop;
import org.apache.hop.hop.plugin.HopCommand;
import org.apache.hop.hop.plugin.IHopCommand;
import org.apache.hop.metadata.api.IHasHopMetadataProvider;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.metadata.serializer.json.JsonMetadataProvider;
import org.apache.hop.metadata.serializer.multi.MultiMetadataProvider;
import picocli.CommandLine;

@CommandLine.Command(
    name = "mcp",
    mixinStandardHelpOptions = true,
    description = "Run the MCP Connector for Apache Hop server (read-only by default)")
@HopCommand(id = "mcp", description = "Run the Apache Hop Model Context Protocol server")
public class HopMcpCommand implements Runnable, IHopCommand, IHasHopMetadataProvider {
  @CommandLine.Option(
      names = {"--root"},
      description = "Project root. Defaults to PROJECT_HOME, then current directory.")
  private String root;

  @CommandLine.Option(
      names = "--remote-ui",
      description =
          "Expose four lightweight tools to connect an agent to Hop Web by URL, without a local project.")
  private boolean remoteUi;

  @CommandLine.Option(
      names = "--remote-ca-certificate",
      description =
          "Optional additional trusted public X.509 certificate for remote Hop Web HTTPS.")
  private Path remoteCaCertificate;

  @CommandLine.Option(
      names = {"--allow-deep-check"},
      description =
          "Enable native connection tests and schema comparison, which contact configured external systems. With --allow-execution, also Hop's native deep check, which can run code in the definition.")
  private boolean allowDeepCheck;

  @CommandLine.Option(
      names = {"--allow-execution"},
      description = "Enable bounded local pipeline/workflow execution requested through MCP.")
  private boolean allowExecution;

  @CommandLine.Option(
      names = {"--allow-mutation"},
      description = "Enable native semantic pipeline/workflow mutations requested through MCP.")
  private boolean allowMutation;

  @CommandLine.Option(
      names = {"--allow-metadata-mutation"},
      description =
          "Enable changes to servers, run configurations, audit locations, data profiles and database connections. A client can point them at any host, so with a check or a run it can send the project's credentials there.")
  private boolean allowMetadataMutation;

  @CommandLine.Option(
      names = {"--allow-remote-execution"},
      description =
          "Enable the Hop servers of the project: with --allow-execution, run there; with --allow-metadata-mutation, set up their audit.")
  private boolean allowRemoteExecution;

  @CommandLine.Option(
      names = {"--allow-web-api"},
      description = "Enable read-only Hop status, pipelineStatus and workflowStatus requests.")
  private boolean allowWebApi;

  @CommandLine.Option(
      names = {"--web-url"},
      description = "Hop Web base URL. Defaults to HOP_MCP_WEB_URL.")
  private String webUrl;

  @CommandLine.Option(
      names = {"--web-timeout-seconds"},
      description = "Hop Web request timeout in seconds (1-120).",
      defaultValue = "30")
  private int webTimeoutSeconds;

  private CommandLine commandLine;
  private IVariables variables;
  private MultiMetadataProvider metadataProvider;
  private ILogChannel log;

  @Override
  public void initialize(
      CommandLine commandLine, IVariables variables, MultiMetadataProvider metadataProvider)
      throws HopException {
    this.commandLine = commandLine;
    this.variables = variables;
    this.metadataProvider = metadataProvider;
    this.log = new LogChannel("ApacheHopMCP");
    Hop.addMixinPlugins(commandLine, ConfigPlugin.CATEGORY_RUN);
  }

  @Override
  public void run() {
    PrintStream protocolOut = System.out;
    ClassLoader previousContextClassLoader = Thread.currentThread().getContextClassLoader();

    // This CLI owns stdout for the lifetime of the process. Native pipeline workers
    // can emit final logs after STDIO EOF, cancellation, or a startup/shutdown failure.
    // Only the transport retains the protocol stream; never restore it for logging.
    HopLogStore.OriginalSystemOut = HopLogStore.OriginalSystemErr;
    System.setOut(System.err);
    HopStdioLogging.redirectConsoleAppenders();
    Thread.currentThread().setContextClassLoader(getClass().getClassLoader());

    try {
      System.setProperty(Const.HOP_PLATFORM_RUNTIME, "MCP");
      if (!remoteUi && remoteCaCertificate != null) {
        throw new IllegalArgumentException("--remote-ca-certificate requires --remote-ui");
      }
      if (remoteUi) {
        if (StringUtils.isNotBlank(root)
            || allowDeepCheck
            || allowExecution
            || allowMutation
            || allowMetadataMutation
            || allowRemoteExecution
            || allowWebApi) {
          throw new IllegalArgumentException(
              "--remote-ui does not accept a local project or local permission flags");
        }
        try (var server = new HopWebAgentServer(System.in, protocolOut, remoteCaCertificate)) {
          server.awaitEof();
        }
        return;
      }
      handleMixinActions();

      Path projectRoot = determineProjectRoot();
      variables.setVariable("PROJECT_HOME", projectRoot.toString());
      ensureProjectMetadataProvider(projectRoot);

      ProjectFiles files = new ProjectFiles(projectRoot);
      HopWebClient webClient = createWebClient();
      if (allowWebApi && webClient == null) {
        throw new IllegalArgumentException("--allow-web-api requires --web-url or HOP_MCP_WEB_URL");
      }

      HopLiveUiEventBroker liveUiEventBroker = new HopLiveUiEventBroker(files.root());
      HopMcpService service =
          new HopMcpService(
              files,
              variables,
              metadataProvider,
              new HopMcpPermissions(
                  allowDeepCheck,
                  allowExecution,
                  allowMutation,
                  allowWebApi,
                  allowMetadataMutation,
                  allowRemoteExecution),
              webClient,
              liveUiEventBroker);

      logStartup(files, webClient, liveUiEventBroker);
      // A client closes the input to end this process, but it also can end by a signal, as when
      // its terminal is closed. Then only this can still stop the runs on a Hop server.
      Thread onExit = new Thread(service::close, "hop-mcp-connector-exit");
      Runtime.getRuntime().addShutdownHook(onExit);
      try (HopMcpServer server = new HopMcpServer(service, System.in, protocolOut)) {
        server.awaitEof();
      } finally {
        forget(onExit);
      }
    } catch (Exception e) {
      log.logError("MCP Connector for Apache Hop failed", e);
      throw new RuntimeException(e);
    } finally {
      Thread.currentThread().setContextClassLoader(previousContextClassLoader);
    }
  }

  private static void forget(Thread onExit) {
    try {
      Runtime.getRuntime().removeShutdownHook(onExit);
    } catch (IllegalStateException alreadyEnding) {
      // It runs, and waits for the close that goes on here.
    }
  }

  private Path determineProjectRoot() {
    String configured =
        StringUtils.isNotBlank(root)
            ? variables.resolve(root)
            : variables.getVariable("PROJECT_HOME");
    if (StringUtils.isBlank(configured)) {
      configured = System.getProperty("user.dir");
    }
    return Path.of(configured).toAbsolutePath().normalize();
  }

  private HopWebClient createWebClient() {
    String configuredWebUrl =
        StringUtils.isNotBlank(webUrl)
            ? variables.resolve(webUrl)
            : variables.getVariable("HOP_MCP_WEB_URL");
    if (StringUtils.isBlank(configuredWebUrl)) {
      return null;
    }
    return new HopWebClient(
        configuredWebUrl,
        variables.getVariable("HOP_MCP_WEB_USERNAME"),
        variables.getVariable("HOP_MCP_WEB_PASSWORD"),
        variables.getVariable("HOP_MCP_WEB_BEARER_TOKEN"),
        webTimeoutSeconds);
  }

  private void logStartup(
      ProjectFiles files, HopWebClient webClient, HopLiveUiEventBroker liveUiEventBroker) {
    log.logBasic(
        "MCP Connector for Apache Hop "
            + HopMcpVersion.current()
            + " started (stdio) root="
            + files.root());
    if (allowDeepCheck) {
      log.logBasic(
          "Native connection and schema checks enabled; they can contact configured external systems.");
      log.logBasic(
          allowExecution
              ? "Native deep check enabled; it can run code in the definition."
              : "Native deep check needs --allow-execution too, because it can run code in the definition.");
    }
    if (allowExecution) {
      log.logBasic("Bounded local pipeline/workflow execution enabled.");
    }
    if (allowMutation) {
      log.logBasic(
          "Native semantic mutation enabled with SHA-256 preconditions, backup, validation and rollback.");
    }
    if (allowMetadataMutation) {
      log.logBasic(
          "Metadata changes enabled: servers, run configurations, audit, data profiles and database connections.");
    }
    if (allowRemoteExecution) {
      log.logBasic(
          allowExecution || allowMetadataMutation
              ? "Use of the project's Hop servers enabled."
              : "Use of Hop servers needs --allow-execution or --allow-metadata-mutation too.");
    }
    if (allowWebApi) {
      log.logBasic("Read-only Hop Web REST access enabled for " + webClient.baseUrl());
    }
    if (liveUiEventBroker.isAvailable()) {
      log.logBasic("A live Hop UI session is available for semantic change events.");
    }
  }

  private void ensureProjectMetadataProvider(Path projectRoot) {
    Path metadataFolder = projectRoot.resolve("metadata");
    // Without the folder there is nothing to read, but a first object can create it.
    if (metadataProvider == null
        || !(Files.isDirectory(metadataFolder)
            || (allowMetadataMutation && Files.notExists(metadataFolder)))) {
      return;
    }
    String baseFolder = metadataFolder.toString();
    List<IHopMetadataProvider> providers = new ArrayList<>(metadataProvider.getProviders());
    boolean alreadyConfigured =
        providers.stream()
            .anyMatch(
                provider ->
                    provider instanceof JsonMetadataProvider
                        && provider.getDescription().contains(baseFolder));
    if (!alreadyConfigured) {
      providers.add(new JsonMetadataProvider(Encr.getEncoder(), baseFolder, variables));
      metadataProvider = new MultiMetadataProvider(Encr.getEncoder(), providers, variables);
    }
  }

  private void handleMixinActions() throws HopException {
    for (Map.Entry<String, Object> entry : commandLine.getMixins().entrySet()) {
      if (entry.getValue() instanceof IConfigOptions options) {
        options.handleOption(log, this, variables);
      }
    }
  }

  @Override
  public MultiMetadataProvider getMetadataProvider() {
    return metadataProvider;
  }

  @Override
  public void setMetadataProvider(MultiMetadataProvider metadataProvider) {
    this.metadataProvider = metadataProvider;
  }
}
