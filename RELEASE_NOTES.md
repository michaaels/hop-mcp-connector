# MCP Connector for Apache Hop 2.7.2

Apache Hop 2.20.x · Java 21 · MCP Java SDK 2.2.1 · MCP protocol 2025-11-25

Update if you run flows on a Hop Server. This version fixes what we found by running flows from one computer on another, small and slow one.

## No run is left alone on a Hop Server

In 2.7.1 a run could go on there with nobody able to stop it:

- After closing the terminal window of the agent, or ending the process by a signal. Now that stops the run, like any other end of the session.
- After a network cut of more than a minute, because the connector gave up. Now it keeps asking for the run, says for how long the server has not answered, and repeats a stop until the server gets it.

If your computer goes off suddenly, or the network is still down when the session ends, the run goes on. The status page of the server lists it, and you can stop it there.

**Check your Hop Server after updating**, in case one of those runs is still going.

## The diagnosis says why a run failed

`hop_diagnose_execution` returned only the first line of an error, which often is "Unexpected error". It now returns the reason too, such as the field, table or file that does not exist. It also finds the definition in your project and answers in a few seconds however many audits the server keeps.

A run that cannot start on the server says why, for example that its database does not answer or that a JDBC driver is missing there.

The [changelog](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.2/CHANGELOG.md) has the other fixes.

## Install or upgrade

1. Close Hop and the MCP process, or stop Tomcat for Hop Web.
2. Delete the folder `plugins/misc/hop-mcp-connector` of your Hop installation. Otherwise the previous version stays there too, also when you update from Hop's Marketplace.
3. Extract `hop-mcp-connector-2.7.2.zip` at the Hop installation root.
4. For Web, update the server plugin and the plugin used by the agent's `--remote-ui` profile together.
5. Restart Hop or Tomcat, then reconnect the agent. For Web, use a new link copied from the intended window.

**With Hop's Marketplace**, run these two commands in the Hop installation folder instead of step 3. On Windows, use `hop.bat`:

```sh
./hop marketplace repo import https://raw.githubusercontent.com/michaaels/hop-mcp-connector/main/marketplace/hop-marketplace-repo.yaml
./hop marketplace install hop-mcp-connector
```

Import the repository even if you added it before. Hop keeps the version that it had then, and would install that one again. In Hop GUI, use **Import from URL…** on the **Repositories** tab of the Marketplace.

[Quick start](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.2/README.md) · [Español](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.2/README.es.md) · [Security policy](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.2/SECURITY.md) · [Web connection guide](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.2/docs/remote-hop-web.md) · [Remote Hop Server guide](https://github.com/michaaels/hop-mcp-connector/blob/v2.7.2/docs/remote-hop-server.md) · [Previous release 2.7.1](https://github.com/michaaels/hop-mcp-connector/releases/tag/v2.7.1)

The release includes the plugin ZIP, CycloneDX SBOMs in JSON and XML, SHA-256 checksums, and GitHub attestations for the ZIP and its SBOM.
