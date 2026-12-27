# MCP Connector for Apache Hop 2.7.1

Apache Hop 2.20.x · Java 21 · MCP Java SDK 2.2.1 · MCP protocol 2025-11-25

## Runs on a Hop Server stop when the session ends

Update if you run flows on a Hop Server. The guide says that a run stops when the MCP session closes, but in 2.7.0 it could go on there:

- A run started with `hop_execute` went on every time in our tests.
- A run started with `hop_start_execution` went on some of the times.

A session that ends now waits until the server was told to stop its runs, at most 10 seconds. The stop of a workflow is also more reliable with `hop_stop_execution` and after a time limit.

**Check your Hop Server after updating.** If a session ended during a run with 2.7.0, that run may still be going. The status page of the server lists it, and you can stop it there.

## The Marketplace finds the connector

A search in Hop's Marketplace found nothing, even after adding the repository of the connector. Import its definition, also if you had added it before:

```bash
hop marketplace repo import https://raw.githubusercontent.com/michaaels/hop-mcp-connector/main/marketplace/hop-marketplace-repo.yaml
```

## Install or upgrade

Close Hop and the MCP process, or stop Tomcat for Hop Web. Replace the previous plugin with `hop-mcp-connector-2.7.1.zip` extracted at the Hop installation root. For Web, update the server plugin and the plugin used by the agent's `--remote-ui` profile together. Restart Hop or Tomcat, then reconnect the agent with a new link copied from the intended window.

[Quick start](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.1/README.md) · [Español](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.1/README.es.md) · [Security policy](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.1/SECURITY.md) · [Web connection guide](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.1/docs/remote-hop-web.md) · [Remote Hop Server guide](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.1/docs/remote-hop-server.md) · [Previous release 2.7.0](https://github.com/michaaels/hop-mcp-connector/releases/tag/v2.7.0)

The release includes the plugin ZIP, CycloneDX SBOMs in JSON and XML, SHA-256 checksums, and GitHub attestations for the ZIP and its SBOM.
