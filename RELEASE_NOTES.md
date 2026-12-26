# MCP Connector for Apache Hop 2.6.1

Apache Hop 2.20.x · Java 21 · MCP Java SDK 2.2.0 · MCP protocol 2025-11-25

## Security fix

Update if you start `hop mcp` with `--allow-deep-check`. Hop's native deep check can run JavaScript and Java code stored in a pipeline, or in the pipelines it uses. Versions up to 2.6.0 offered `hop_deep_check` with that option alone, so a client without execution permission could still run code from a definition.

- `hop_deep_check` now requires both `--allow-deep-check` and `--allow-execution`, and is no longer announced as read-only. **If you use this tool, start the server with both options.**
- `hop_test_connection` and `hop_schema_compare` still need only `--allow-deep-check`.
- Hop Web connections and servers started without `--allow-deep-check` were not affected.

If you cannot update yet, use `--allow-deep-check` only with projects and clients that you would also allow to run flows.

## Also fixed

- **Remote runs appear in the execution history.** `hop_execution_history` now lists runs launched from another Hop, such as those of a remote run configuration on Hop Server. It reports their definition without the server's temporary path.
- **Faster first analysis.** Projects with transforms whose plugin is not installed no longer wait for each missing plugin. On 300 such pipelines, the first `hop_impact_analysis` call went from 32 seconds to less than one.

## Install or upgrade

Close Hop and the MCP process, or stop Tomcat for Hop Web. Replace the previous plugin with `hop-mcp-connector-2.6.1.zip` extracted at the Hop installation root. For Web, update the server plugin and the plugin used by the agent's `--remote-ui` profile together. Restart Hop or Tomcat, then reconnect the agent with a new link copied from the intended window.

[Quick start](https://github.com/michaaels/hop-mcp-connector/blob/v2.6.1/README.md) · [Español](https://github.com/michaaels/hop-mcp-connector/blob/v2.6.1/README.es.md) · [Security policy](https://github.com/michaaels/hop-mcp-connector/blob/v2.6.1/SECURITY.md) · [Web connection guide](https://github.com/michaaels/hop-mcp-connector/blob/v2.6.1/docs/remote-hop-web.md) · [Previous release 2.6.0](https://github.com/michaaels/hop-mcp-connector/releases/tag/v2.6.0)

The release includes the plugin ZIP, CycloneDX SBOMs in JSON and XML, SHA-256 checksums, and GitHub attestations for the ZIP and its SBOM.
