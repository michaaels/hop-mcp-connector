# MCP Connector for Apache Hop 2.7.0

Apache Hop 2.20.x · Java 21 · MCP Java SDK 2.2.1 · MCP protocol 2025-11-25

## Run flows on a Hop Server

Set up a Hop Server on another machine from your MCP client, run pipelines and workflows there, and read its audit and its log to find and fix failures. The server needs a regular Hop 2.20 installation, without this plugin.

- **Configure** Hop servers, run configurations, audit locations and data profiles. Every change has a preview and can be undone during the session.
- **Run** with a Remote run configuration. The result links to the audit record on the server. Timeouts and stops reach the server, and a short network cut does not lose the run.
- **Read** the stored log, the action or transform that failed, and the sample rows that the audit keeps.
- **Test** the server and each audit location. A failed test says what to change.

See the [remote Hop Server guide](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.0/docs/remote-hop-server.md), in Spanish.

## Create and correct database connections

Create, change and test database connections. Passwords are accepted only as Hop variables. A failed test explains common problems, such as a wrong port, a missing driver or a rejected user.

## New permissions

Both are off by default, so current configurations keep working as they do now.

- `--allow-metadata-mutation` allows changes to servers, run configurations, audit locations, data profiles and database connections. A client can point them at any host, so enable it only for clients you trust with the credentials of the project.
- `--allow-remote-execution` allows the use of the Hop servers of the project, together with `--allow-execution` to run there or `--allow-metadata-mutation` to set up their audit. For each run, Hop sends the server the metadata of the project and all variables with their values, passwords included. Use only servers you trust.

## Also fixed

- **`hop_logs` says why a run failed.** For one execution it now includes the lines of its transforms and actions, and it starts at the end of the log.
- **`hop_data_profile` reads audits kept in a folder or on a Hop server.** Only the caching locations worked before.
- **`hop_environment_diff` compares definitions that use different metadata objects.** It failed before.
- **The README gives the right command for Linux:** `hop`, not `hop.sh`.

## Install or upgrade

Close Hop and the MCP process, or stop Tomcat for Hop Web. Replace the previous plugin with `hop-mcp-connector-2.7.0.zip` extracted at the Hop installation root. For Web, update the server plugin and the plugin used by the agent's `--remote-ui` profile together. Restart Hop or Tomcat, then reconnect the agent with a new link copied from the intended window.

[Quick start](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.0/README.md) · [Español](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.0/README.es.md) · [Security policy](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.0/SECURITY.md) · [Web connection guide](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.0/docs/remote-hop-web.md) · [Previous release 2.6.1](https://github.com/michaaels/hop-mcp-connector/releases/tag/v2.6.1)

The release includes the plugin ZIP, CycloneDX SBOMs in JSON and XML, SHA-256 checksums, and GitHub attestations for the ZIP and its SBOM.
