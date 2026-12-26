# Security policy

## Supported version

The only supported Hop runtime is 2.20.x with Java 21. Maven compiles against Hop 2.20.0, and ordinary verification includes the native component and JDBC tests. Marketplace metadata restricts installation to 2.20.x.

## Design assumptions

Apache Hop pipeline and workflow definitions can contain executable behavior. Treat untrusted `.hpl`, `.hwf`, scripts, SQL, metadata, parameters, and plugin configurations as untrusted code or data. Do not expose the STDIO process directly to untrusted remote users.

Project inspection and structural validation are enabled by default. Native deep checking, execution, semantic authoring/mutation, metadata changes, use of Hop servers, and Hop Web access require their separate command-line authorization flags. Tools for disabled groups are omitted from `tools/list`; service handlers retain server-side authorization checks.

In `hop_config`, `read_only` is true only when every opt-in group is disabled. It becomes false when deep checks, execution, or Hop Web access is enabled as well as when writes are enabled; use `definition_write_enabled` and the individual `allow_*` fields to determine the actual authorization state. `--allow-remote-execution` alone leaves it true, because it only widens execution or metadata changes.

Execution accepts Apache Hop run configurations with the Local engine and, with `--allow-remote-execution`, with the Remote engine. It enforces concurrency, timeout, operation-retention, and output limits. A definition can still access databases, services, files, scripts, and other resources available to the Hop process. Only authorize trusted clients and projects.

Mutation uses native Hop semantic objects and never accepts caller-provided XML replacement. Applying a change to an existing definition requires its expected SHA-256. An existing definition is backed up under `.hop-mcp/backups/<transaction-id>/definition.backup`; responses expose only `backup: "protected"`, not that path. The session retains at most 100 rollback transactions for one hour and the backup store is capped at 32 MiB. Expired backups are pruned during a later mutation or expiry check. Writes use a temporary file and report `atomic_replace_used` so clients can distinguish an atomic filesystem move from the fallback used on filesystems that do not support it. Hop reload validation follows a write; recovery is attempted on failure. Explicit rollback is limited to the same MCP session and requires the current definition hash.

`--allow-metadata-mutation` lets a client create and change Hop servers, run configurations, execution information locations, data profiles and database connections in the project. The client chooses the host of each of them. Combined with a connection check or a run, Hop then sends the values of the project's password variables to that host, so enable this option only for clients you trust with those credentials. A password is accepted only as a variable, other values only as plain text or variables, and JDBC options only from a list that leaves out those that run code, read files or load classes. Changes have the preview, SHA-256, backup, reload and rollback guarantees described above. With `--allow-remote-execution`, an execution information location can also be written in the metadata of a Hop server of the project, with an in-session rollback; nothing else is changed there.

`--allow-remote-execution` allows the use of the Hop servers that the project defines. For each remote run, Hop sends the server the definition, the project's metadata, and all variables with their values, passwords included. With `HOP_IMPORT_ENVIRONMENT_VARIABLES=Y`, those variables include the whole process environment. Use only servers you trust. Unless `sslMode` is on, the server password and the data travel unencrypted; creating such a server returns a warning. Hop's server client replaces the default TLS context of the Java process with one that accepts any certificate; the connector puts the original back, so certificates are still verified.

The audit that Hop stores, in a folder or on a Hop server, holds the definition, the project's metadata, the log and, with a data profile, sample rows. Passwords given as variables appear there by name, unless the workflow itself sets them while it runs. Protect that location. `hop_execution_log` and `hop_data_profile` return part of it, redacted and bounded, and need `--allow-execution`.

Project reads are limited to 4 MiB per file. Scans are bounded to 50,000 visited entries, 5,000 files, depth 64, and 32 MiB for content scanning or catalog hashing. Pages return at most 200 results and a complete tool response is limited to 512 KiB. The text reader redacts before chunking; its offsets count UTF-8 bytes in the redacted view. Search also redacts before matching. The filesystem boundary, secure XML parsing, and secret redaction apply to MCP outputs and diagnostics. Do not add a generic filesystem or arbitrary HTTP proxy surface.

Hop Desktop and Hop Web live synchronization is disabled until a user starts it from the Tools menu. The bridge stores bounded project-local control events under `.hop-mcp/`, protects dirty tabs, and opens no network listener. Subscribed UI sessions trust the same project filesystem.

The Hop Web MCP endpoint uses the existing RAP servlet. A session owner issues a random single-use pairing grant from that editor. Issuing a replacement revokes the previous grant. A grant expires after two minutes and is redeemed during MCP initialization. The public UUID is assigned to the resulting connection and is independent of the revocable credential. Unpaired HTTP requests do not enumerate editors. Conflict responses disclose only the affected file. Pairing proves possession of the copied link. The deployment controls access to Hop Web itself, including any access available through the native UI.

Optional Hop Web access is read-only: only GET and HEAD are accepted. Requests stay under an administrator-configured base URL, redirects are disabled, caller-provided authorization headers are rejected, response reads are limited to 4 MiB, returned bodies to 64 KiB, and sensitive response data is redacted before truncation.

The native deep checker, `hop_deep_check`, requires both `--allow-deep-check` and `--allow-execution`. Hop's native check runs code stored in a definition: it evaluates JavaScript start scripts, and resolving fields calls methods of User Defined Java Class transforms, including those in nested pipelines. It may also contact configured external systems. Versions up to 2.6.0 offered it with `--allow-deep-check` alone; with those versions, enable that option only for projects and clients you would also let run flows. `hop_test_connection`, which also tests Hop servers and audit locations, and `hop_schema_compare` need only `--allow-deep-check`.

The MCP SDK and server declare protocol revision `2025-11-25` over STDIO. This server advertises tools only; it does not implement prompts, resources, completion, sampling, elicitation, or SSE. The official Conformance Suite is wired into CI with an explicit expected-failure baseline; no complete conformance pass is claimed. The current build targets Hop 2.20.0 directly.

## Reporting

For a suspected vulnerability, avoid posting credentials, production configuration, or exploit data in a public issue. Contact the repository owner privately through GitHub first and provide the minimum reproduction needed.
