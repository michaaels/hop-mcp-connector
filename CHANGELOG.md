# Changelog

## Unreleased

- Offer the newest version in Hop's Marketplace. The repository definition named a version, which Hop keeps from the day that you add the repository: it went on installing that one, and never told that there was a newer one. The version is now only in the catalog, which Hop reads every time. Import `marketplace/hop-marketplace-repo.yaml` once more if you added it before.

## 2.7.2 - 2026-12-27

Found by running flows from one machine on a Hop server of another one, small and slow.

- Stop the runs on a Hop server also when the process ends by a signal, as when its terminal window is closed. They went on there.
- Follow a run on a Hop server through a network cut of any length, and repeat a stop until the server gets it. After a minute without an answer the connector gave up: the run went on, and neither `hop_stop_execution` nor the end of the session stopped it. A stop during a cut was also reported as `stopped` though the server never got it. `hop_execution_status` now returns `server_silent_seconds` while the server does not answer, and `hop_execute` returns after a minute with an `operation_id` that goes on with the run.
- Return each error with its reason in `hop_diagnose_execution`. It only had the first line, which often just says "Unexpected error". The diagnosis also finds the definition of a run on a Hop server, counts the errors of its log, recommends what helps next, and no longer takes longer with each audit that the server keeps.
- Say why a run could not start on a Hop server, such as a database that does not answer or a missing JDBC driver, and what to change. The message was cut before it got to that.
- Return the path in the project for a run on a Hop server, instead of the name that Hop gives to the definition in the package that it sends. Return what each action of a workflow returned in `hop_execution_children`, with `action_result`; actions had the status `unavailable`. Say what that status means for a run.
- Say that a Hop server cannot read a password with characters such as `ñ`, instead of only that it is wrong.
- Do not return an `InterruptedException` as the error of a run that was stopped on request.
- Do not leave an error with its trace in the log of a Hop server when its audit location is created.
- Tell in the installation steps to delete the folder of the previous version, which Hop keeps otherwise, and in the guide to start a Hop server on its address in the network instead of on all of them.

## 2.7.1 - 2026-12-27

- Stop the runs on a Hop server when the session ends, as the guide says. `hop_execute` left its run going there, and a run of `hop_start_execution` could go on as well. A session that ends now waits until the server was told, at most 10 seconds. The stop of a workflow is repeated until it holds, also with `hop_stop_execution` and after a time limit.
- List the connector when you search Hop's Marketplace: the repository definition now sets `browse: true`. Before, a search found nothing and it could only be installed by its full coordinate. If you had added the repository, import `marketplace/hop-marketplace-repo.yaml` again.

## 2.7.0 - 2026-12-26

- Configure Hop servers, pipeline and workflow run configurations, execution information locations, data profiles and database connections with `hop_metadata_schema` and `hop_mutate_metadata`, behind the new `--allow-metadata-mutation` option. Changes keep the preview, SHA-256, protected backup, native reload and rollback guarantees. Passwords are accepted only as variables, and values that reach a JDBC URL cannot carry options.
- Run pipelines and workflows on a Hop server with a Remote run configuration, behind the new `--allow-remote-execution` option. `hop_resolve_configuration` says what is missing before a run. The result links to the audit record on the server, timeouts and stops reach the server, and short network cuts do not lose the run. With `--allow-metadata-mutation`, the audit location can be written on the server too.
- Read the stored log of an execution, local or from a Hop server, with `hop_execution_log`. Accept `log_level` in `hop_execute` and `hop_start_execution`. Report stopped runs, their host and their server ID in the execution history.
- Test Hop servers and audit locations with `hop_test_connection`, and say what to change when a test fails, including common database errors. Name the variables without a value instead of contacting anything.
- Read the sample rows of audits kept in a folder or on a Hop server with `hop_data_profile`; only the caching locations worked before. Report apart what Hop's data profiling sampler measured, which was mixed with the rows, and list the fields that the transform has.
- Return the whole execution in `hop_logs` when it gets a channel, with the lines of its transforms and actions, which say why it failed, and start at the end of the log. Before, a session with more than 50 log lines could return an empty page.
- Fix `hop_environment_diff`, which failed whenever the two definitions used different metadata objects.
- Correct the Linux command in the README: Hop 2.20 installs `hop`, not `hop.sh`.

## 2.6.1 - 2026-12-26

- Security: require `--allow-execution` as well as `--allow-deep-check` for `hop_deep_check`, and stop advertising it as read-only. Hop's native check runs JavaScript start scripts and User Defined Java Class methods, also in nested pipelines, so versions up to 2.6.0 let a client run code from a definition with `--allow-deep-check` alone. `hop_test_connection` and `hop_schema_compare` still need only `--allow-deep-check`. Clients that use `hop_deep_check` must now start the server with both options.
- List runs launched from another Hop, such as those of a remote run configuration, in `hop_execution_history`. Hop Server records them with a parent that exists only on the client, so they were left out. Report their path as `<exported-package>!<definition>` instead of the server's temporary path. Keep the reads bounded, and signal with `scan_truncated` and `count_complete` when an older one may be missing.
- Stop waiting 50 ms for every transform whose plugin is not installed while indexing definitions. On 300 pipelines with two such transforms each, the first `hop_impact_analysis` call took 32 seconds and now takes less than one.
- Update the MCP Java SDK to 2.2.1. The connector continues to use MCP protocol revision 2025-11-25.

## 2.6.0 - 2026-11-24

- Add Live Sync and Result Only presentation modes, pair Hop Web agents using one-time links issued by the intended window, and revoke each UUID at disconnect. Remove public session discovery and show only the affected file on an edit conflict. Scope Web editor acknowledgements to the originating window.
- Update the MCP Java SDK to 2.2.0. The connector continues to use MCP protocol revision 2025-11-25.

## 2.4.0 - 2026-11-15

- Rewrite the README around local MCP, Desktop Live Sync and Web Live Sync, with an illustrative animation, a reduced-motion alternative and short setup examples. Keep detailed documentation in docs/reference.md.

- Separate Web service availability from a revocable agent connection. Keep the compact icon grey without an agent, black when connected, and pulse only for activity. Show agent identity, operation, elapsed time and last activity. Icon activation disconnects the agent; the menu still shuts down Live Sync. Return bounded project/open-file session choices, require explicit selection on ambiguity, reject occupied/revoked bindings and target Web presentation events to their owning window. Preserve four lightweight agent tools, native mutation safeguards and disabled ETL execution.

- Development 2.3.2: size the native MCP indicator to 16 px and center it in the existing status toolbar height. Reserve only a 24 px control width and preserve the original footer height, activity pulse, tooltip and shutdown behavior.

- Development 2.3.1: show the bundled MCP logo in the native lower-right footer while Live Sync is enabled. Breathe smoothly between solid and translucent during Web requests or native guided playback, settle to solid at rest, show user-facing status/project details, and stop Live Sync on click or keyboard activation. Reserve footer space, preserve dirty tabs and permission gates, and dispose the session's timer/image/control when stopped. Desktop activity reflects native presentation/events; Web also reflects remote requests. No runtime dependency or tool-catalog additions.


- Redact secrets propagated through native run-configuration aliases, including `${...}` and `%%...%%` references. Follow only referenced names within bounded dependency inspection; withhold opaque resolver/hex expressions and values whose dependencies cannot be checked safely. Redact sensitive named-variable values in metadata rows.
- Align `hop_metadata_get` with native nested metadata using finite shared schema definitions. Preserve depth, collection and property bounds, account for the three existing root identity fields, and cover service output and STDIO redaction with regressions.
- Add ordinary Hop 2.20 regression coverage for SSH command timeout round trips, legacy Calculator defaults, MetaInject condition migration and completion callbacks. The additional native plugin dependencies remain test-only.

- Development 2.3.0: connect an agent to a normal Hop Web URL while MCP Live Sync is active. Add a four-tool `--remote-ui` agent profile and a session/project-bound MCP HTTP service inside RAP's existing servlet, with HTTPS, Host/Origin checks, ambiguous-session rejection and bounded requests/concurrency. Activation authorizes native inspection/editing, preserves plans, SHA-256, backups, rollback and guided/instant presentation, and never enables ETL execution/deep checks/proxy tools. Stop access when Live Sync stops; never fall back to a local/shared project. Keep local STDIO behavior and provided RAP/Servlet dependencies. Support an optional additional public certificate for the agent's HTTPS client without weakening TLS or modifying system trust.

- Enable guided native-editor presentation in Hop Web/RAP through the existing session bridge. Share Desktop/Web polling, use a 100 ms Web animation timer, and avoid canvas redraws during unchanged holds. Let shell disposal own child cleanup to avoid removing RAP tabs after toolbar images are released. Rename the visible menu/dialog title to `MCP Live Sync`; preserve the CLI command, plugin IDs, authorization and bounds. See the dated RAP validation report for exercised UI cases and remaining checks.

- Target Apache Hop 2.20.x exclusively, compile against 2.20.0, run native component/JDBC tests by default, and replace the 2.19 launcher reflection adapter with the native API. Remove the duplicate snapshot build; restrict Marketplace metadata to 2.20.x.

- Add bounded native `auto_layout` semantic mutations for readable pipeline/workflow canvases: left-to-right stages, separated failure lanes, branch-order refinement and before/after geometric diagnostics. Preserve all routing and execution semantics, preview, SHA-256, protected backup and rollback; introduce no new tool, dependency or authorization.

- Warn when a failed pipeline/workflow/SQL action ends at a terminal DUMMY, including when a notification hop was disabled. Preserve advisory validation, bounds and intentional condition recovery; do not execute or rewrite flows automatically.

- Explicitly guide reusable-definition authoring to declare public named parameters while preserving parent parameter passing.

- Remove obsolete named parameters semantically while preserving the other native definitions, preview, SHA-256 preconditions and rollback. Reject unused properties on parameter creation instead of advertising ignored input.

- Guide authoring toward native components, shared readers, minimal business fields and formatted scripts. Add bounded, source-free advisory formatting warnings for JavaScript transforms/actions; never rewrite scripts automatically.

- Separate bounded schema discovery (200 scalar properties) from mutation input (unchanged: 50). Fix Text File Input's 62-property schema failing SDK output validation; enforce discovery bounds before returning and preserve the 512 KiB response limit and compact catalog.

- Add bounded native named-parameter creation for pipelines and workflows, preserving preview, SHA-256 preconditions, native reload and rollback.
- Expose enum injection key `TYPE` only when its native serialized metadata key is a safe configuration property (for example Checksum `checksumtype`); keep structural type fields protected.

- Preserve interior/trailing empty Data grid cells after tabular native injection, enforce the configured row width and clear transient injection fields before serialization so native reload cannot corrupt catalog rows.
- Advertise native Hop value-type codes as names and validate them before metadata injection. Normalize compatible numeric IDs, preserve Hop 2.19 numeric injection compatibility, and reject unknown/None types instead of silently creating unusable JavaScript/CSV output fields.
- Allow pipeline `add_component` and `update_component` operations to set native `distribute` mode explicitly. Preserve preview, SHA-256 preconditions, native reload and rollback; reject this pipeline-only setting for workflow actions and unrelated operations.
- Reject structurally incomplete Repeat actions (missing filename/run configuration or invalid literal delay) and warn when a child must supply End repeat instead of a stop variable.
- Replace the exponentially expanded component output schema with finite, shared `$defs` references. Keep depth, text, property and array limits and enforce a serialized catalog budget in STDIO tests.
- Resolve project-local dependency paths in the inspected file's native folder context, including pipeline/workflow folder variables and file URIs, while retaining traversal, symlink and internal-path confinement. Distinguish unresolved variables and rejected paths from confirmed missing files.
- Extract definition references from declared file fields instead of descriptions, notes, JavaScript and SQL. Apply the same rules to inspection, dependency, diff and impact-index consumers.
- Redirect Log4j console appenders cached before MCP startup to stderr, so SDK argument-validation warnings cannot corrupt stdout. Cover a cached appender and request/error/recovery sequencing.
- Preserve workflow evaluation/unconditional flags and filter/switch/executor branch labels in inspection and component lineage.
- Validate configured routing destinations and outgoing hops locally, warn about legacy executor target fields and the incorrect imported pipeline-folder variable, and explicitly identify structural validation as non-executing.

- Upgrade the MCP Java SDK to 2.1.0, including its native STDIO concurrent-send fix for `Failed to enqueue message`. Add pipelined success/schema-error regression coverage and bounded timeout diagnostics; keep protocol baseline 2025-11-25.
- Update test-only embedded Tomcat to 11.0.27 and refresh the pinned setup-java, setup-node and artifact Actions. Tomcat is not included in the Marketplace runtime.
- Replace thread-sensitive Java piped streams in STDIO integration tests with NIO pipes. Add a regression for response-writer exit and handoff while retaining timeout and EOF cleanup checks.
- Keep asynchronous execution capacity reserved while a cancelled native worker remains active. Report `native_worker_active`, retain `stopping` until the caller and worker exit, and add cancellation checkpoints between native startup phases. Cover queued cancellation, interruption-resistant workers, timeout and submission rejection.
- Restrict Hop Web reads to native status, pipelineStatus and workflowStatus endpoints before HTTP dispatch. Deny unknown endpoints, mutating GET/HEAD routes including getExecInfo, ambiguous path encodings and routing override headers.
- Preserve native parent IDs while exposing explicit owner/launcher relationships when available in Hop 2.20, without linking the Hop 2.19 artifact to the optional API or guessing the meaning of old records.
- Bound child discovery to one native ID scan, retain cycle/node/depth protection, report scan truncation and identify the traversed parent/launcher edge.
- Extend compatibility verification with test-only Hop 2.20 Watch Files, OpenFormula and Pipeline Executor plugin jars, semantic round trips, XML hardening and JDBC cancellation fixtures. These dependencies are not bundled in the Marketplace ZIP.

## 2.2.6 - 2026-10-01

- Kept command stdout reserved for MCP through process exit, so late native pipeline logs after timeout, EOF or startup failure remain on stderr. Added deterministic late-worker regression tests.
- Restored the README's 2.2.3 compatibility entry and documented the 2.2.4 tag-only attempt alongside the published maintenance releases.

## 2.2.5 - 2026-10-01

- Canonicalized temporary test roots so Windows 8.3 aliases match the connector's real paths without weakening filesystem security checks. The v2.2.4 tag failed Windows verification and produced no release assets.

- Accepted repeatable informational conformance events without relaxing required checks, and preserved existing benchmark evidence when an output directory is rejected.
- Confined project reads and semantic writes against resolved paths and excluded Windows junctions from scans and protected backup directories.
- Made the shared deep-check worker reject new tasks while a cancelled JDBC callable is still running, then recover after its real exit.
- Strengthened installed-JAR native acceptance, conformance report checks, STDIO timeout cleanup, and Hop Web raw-query handling.
- Replaced the fixed benchmark baseline with a published stable ancestor selector and added a manual Windows full-Hop workflow with role-specific evidence.

## 2.2.4 - 2026-10-01 (tag only; no release)

- The tag contained project-path confinement, degraded-worker rejection, installed-JAR acceptance and verification/benchmark hardening. Windows validation failed because test fixtures compared 8.3 temporary-path aliases with canonical paths.
- No GitHub Release or downloadable release assets were published. The tag remains as historical evidence; the corrected changes shipped in 2.2.5.

## 2.2.3 - 2026-09-29

- Reduced initial native extraction work and repeated scan ordering costs without changing typed references, immutable snapshots, invalidation or filesystem change detection. Full-Hop fixture medians improved from 4,236.7 to 3,754.0 ms for first impact queries and from 125.5 to 19.5 ms for hot queries; startup improvement is not claimed.
- Fixed execution output schemas to preserve the `-1` unavailable-error-count sentinel at timeout, including nested asynchronous results, while rejecting lower values.
- Added distribution-only native-reference equivalence and MCP operational acceptance gates (semantic authoring, real row metrics, workflow execution, active cancellation, timeout, SHA-256 preconditions and protected rollback). CI now requires Linux symlink tests to execute without skips.
- Flushed idle SSE GET headers in the test-only conformance adapter, with a bounded regression test. Added a raw-result CI guard so the official runner cannot silently excuse unlisted failures; declared only its missing JSON Schema fixture tool as an additional known application-profile gap.
- Enforced a separate definition-index read budget even when XML parsing fails; failed readers reserve their maximum possible consumption without charging unchanged cached entries.
- Marked filesystem traversal failures as incomplete scans, preserving bounded partial results and existing pagination signals.
- Applied the Hop Web timeout to headers and bounded body reception, with explicit cancellation on timeout or interruption and no blocking body-reader worker.
- Added regression coverage for malformed definitions, failed reads and retries, missing project roots, stalled HTTP bodies, inherited metadata properties, variable references, reference limits, and native-source precedence.
- Added reusable full-Hop benchmark scripts under `scripts/ci`, with Java/Hop/plugin/version checks, alternating fresh processes, cross-version result hashes, and output outside Maven's clean directory.

## 2.2.2 - 2026-09-25

- Hardened the shared project-definition index with filesystem attribute reuse, file-key-aware stamps, single-flight refresh, generation-aware mutation invalidation, immutable snapshots, and refresh metrics.
- Separated the 50,000 regular-file examination bound from the 5,000 retained definition bound while preserving traversal, depth, byte, page, and response limits.
- Added typed metadata references from native Hop dependencies and metadata-property annotations, with bounded exact-leaf XML fallback shared by metadata dependency and impact analysis.
- Added a bounded read-only `hop_runtime_metrics` tool for index and deep-check worker counters, including a degraded state while timed-out worker code continues running.
- Restored `DriverManager.loginTimeout` around connection and schema checks and documented its JVM-global concurrency limitation.
- Added a weekly/manual same-runner benchmark comparing `v2.2.1` with the current commit and publishing JSON/CSV artifacts plus a Job Summary; latency is not a pass/fail threshold.

## 2.2.1 - 2026-09-24

- Added a bounded incremental `HopProjectDefinitionIndex` shared by metadata dependency and impact analysis so unchanged pipeline/workflow definitions are reused and only modified definitions are reparsed.
- Removed repeated XML parsing and redundant filesystem round trips from indexed ETL inspection paths; impact-analysis edges are now generated from the affected subgraph instead of consuming the edge budget on unrelated project relationships.
- Optimized native execution-history paging to stop after the requested page is satisfied and defer state reads until path/date filters match.
- Reworked execution diagnosis to reuse one native Execution Information Location session for detail, metrics, and previous-execution evidence.
- Added global profiling budgets of 500,000 field evaluations and 20,000 tracked distinct values per request in addition to the existing row/field bounds.
- Reused a shared bounded daemon worker for explicitly authorized connection and schema deep checks instead of allocating one executor per request.
- Expanded deterministic regression coverage to 87 tests, including incremental index reuse, affected-graph edge selection, bounded execution-history backend reads, and single-session diagnosis.
- Benchmarked `v2.2.0` against `2.2.1` on the same GitHub Actions runner with Java 21.0.12.1, 4 available cores, and ~4 GiB max heap. For a synthetic 5,000-definition project, repeated warm impact analysis improved from 944 ms to 92 ms (~10.3x), and re-analysis after one unrelated file change improved from 942 ms to 98 ms (~9.6x). Cold indexing increased from 959 ms to 1,346 ms because the reusable index is built up front.
- Preserved MCP 2025-11-25 conformance regression gating, clean Apache Hop 2.19 smoke coverage, Apache Hop 2.20 snapshot compatibility, STDIO production transport, security bounds, redaction, Marketplace packaging, SBOMs, checksums, and release attestations.

## 2.2.0 - 2026-09-24

- Added native Apache Hop metadata discovery and inspection through `hop_metadata_types`, `hop_metadata_list`, `hop_metadata_get`, and bounded metadata dependency analysis.
- Added explicitly authorized RDBMS connection testing and table schema comparison, including bounded timeouts and schema-drift reporting for added/removed columns, type, length, precision, scale, and nullability changes.
- Added native run-configuration resolution, semantic definition diff, environment comparison, project impact analysis, native execution history/detail/children/metrics, stored execution-data profiling, and evidence-based execution diagnosis.
- Kept production transport on STDIO while adding the official MCP 2025-11-25 conformance runner as a CI regression gate through a localhost-only test adapter and the runner's official expected-failures baseline.
- Expanded strict MCP output schemas and STDIO integration coverage for the production ETL tool surface; the verified build now runs 84 tests.
- Hardened stored execution-data profiling behind `--allow-execution`, fixed physical-row counting/completeness reporting, and kept sampled values under existing sensitive-data redaction and response bounds.
- Corrected impact analysis to traverse dependent definitions, resolve Hop/project path variables, avoid table-prefix false positives, and restrict returned dependency edges to the affected subgraph.
- Updated development dependencies to JUnit Jupiter 6.1.3, Tomcat 11.0.26, Maven Compiler 3.16.0, Surefire 3.6.0, Exec 3.6.4, Assembly 3.8.0, and CycloneDX 2.9.3 while retaining the established formatter baseline.
- Preserved clean Apache Hop 2.19 installation smoke coverage, Apache Hop 2.20 snapshot compatibility, bounded filesystem/network behavior, transactional mutation, backup/rollback, secret redaction, SBOM generation, checksums, and release attestations.

## 2.1.0 - 2026-09-23

- Bound project traversal before visiting unbounded trees: at most 50,000 entries, 5,000 files, and depth 64; bounded content scans and catalog hashing to 32 MiB.
- Added stable offset pagination and explicit count-completeness/truncation fields to project listings and searches; capped structured pages at 200 entries and complete MCP responses at 512 KiB.
- Redacted bounded file content before `hop_read_text` chunking and `hop_search` matching, with byte offsets defined against the UTF-8 redacted view.
- Added typed safe error results with stable codes, categories, and retryability, and advertised bounded output schemas for 30 tools.
- Register the complete authorized tool set before starting the STDIO transport, eliminating a startup race that could expose an incomplete `tools/list` response.
- Kept mutation backups inside `.hop-mcp/backups/`, hid their paths from MCP responses, capped the store at 32 MiB and 100 transactions, and made rollback expire after one hour; expired backup files are pruned during a later mutation or expiry check. Added `atomic_replace_used` to distinguish atomic filesystem moves from the replacement fallback.
- Limited Hop Web response reads to 4 MiB and returned redacted bodies to 64 KiB.
- Configured CI to validate the Hop 2.19.0 archive checksum and clean-install STDIO smoke, build the 2.20.0-SNAPSHOT compatibility profile, inspect the ZIP/Jandex metadata, and produce a CycloneDX SBOM. Tag releases validate tag/POM/artifact consistency, attach checksums, and publish archive-provenance and SBOM attestations through GitHub's attestation service.
- Updated operational and security documentation for the current protocol, bounds, backup lifecycle, release gates, and conformance-suite limitations.

## 2.0.0 - 2026-09-22

- Renamed the Maven, Marketplace, plugin installation, ZIP, and MCP server identifiers to `hop-mcp-connector`.
- Changed the Marketplace product name to **MCP Connector for Apache Hop** and clarified independent-project and trademark attribution.
- Replaced the abbreviated license notice with the complete Apache License 2.0 and added a distributable `NOTICE`.
- Switched the STDIO contract test to MCP revision 2025-11-25 and expanded it for tool discovery, hidden authorization-gated tools, invalid input, unknown tools, handler errors, and EOF.
- Omitted deep-check, execution, mutation/authoring, and Hop Web tools from `tools/list` unless their matching opt-in is enabled, while preserving service-layer checks.
- Added MCP tool annotations from the MCP Java SDK 2.0.1.
- Added strict bounded success and error output schemas for eleven core, inspection, validation, execution, and mutation tools; normalized MCP tool errors to stable codes and categories.
- Added bounds and truncation indicators for project inspection and validation diagnostics.
- Replaced commit-message-based releases with explicit version-tag validation.
- Expanded STDIO end-to-end coverage to call native component-schema discovery, synchronous execution, and asynchronous execution status with execution explicitly enabled. Actual `structuredContent` for all eleven output-schema tools is validated against its advertised JSON Schema using the MCP SDK validator.
- Documented that the official MCP Conformance Suite was not run for this release and that installation through the published Hop Marketplace catalog requires post-publication verification.

## 1.0.0 - 2026-09-21

- Promoted the native semantic MCP tool contract to its first stable release.
- Added an in-process STDIO integration test covering initialization, the required initialized notification, configuration discovery, and consecutive validation calls.
- Derived the protocol, configuration, and startup-log version from one Maven-filtered resource instead of duplicated Java literals.
- Hardened correction-plan SHA-256 validation and diagnostics without exposing expected or received digests.
- Added preview coverage for creating a new native Hop definition without writing it.
- Added external-runtime smoke coverage for the MCP handshake and consecutive definition validations.
- Added an explicit, auditable 1.0 release gate for Hop 2.19, the Hop 2.20 compatibility profile, Marketplace packaging, and security invariants.

## 0.9.0 - 2026-09-20

- Added immutable, session-scoped semantic correction plans with native previews.
- Bound each plan to its own SHA-256 and the definition SHA-256 observed during preparation.
- Added explicit single-use plan application through the existing transactional semantic mutator.
- Added bounded per-plan audit events, one-hour expiration and a 100-plan session limit.
- Rejected altered, expired, reused and stale-definition plans without weakening mutation authorization.

## 0.8.0 - 2026-09-15

- Added `hop_test_definition`, a gated structural validation, native deep-check and local execution cycle.
- Added bounded machine-readable diagnostics across validation, checking, execution results and redacted logs.
- Added advisory correction candidates that identify relevant semantic tools without applying changes automatically.
- Prevented later phases from running when structural validation or a requested deep check fails.
- Kept deep checking and execution behind their existing independent server opt-ins.

## 0.7.0 - 2026-09-14

- Added transactional `update_component` support for existing pipeline transforms and workflow actions.
- Added scalar property updates and replacement semantics for requested one-level tabular groups.
- Preserved component identity, canvas position, hops and unspecified configuration during updates.
- Added preview, apply, native reload and rollback coverage for scalar and tabular updates.

## 0.6.0 - 2026-09-14

- Added schema discovery for safe one-level tabular property groups exposed by Apache Hop metadata injection.
- Added bounded `property_groups` support to transactional `add_component` operations.
- Added native Injector-field authoring and reload coverage, including security and invalid-schema rejection tests.
- Kept nested collections, secret-looking fields and unsupported properties outside the semantic mutation surface.

## 0.5.0 - 2026-09-14

- Added filtered, paginated discovery of native pipeline transforms and workflow actions.
- Added per-plugin schemas generated from Apache Hop's metadata-injection model.
- Added transactional `add_component` authoring for pipelines and workflows, composable with hop creation in one mutation.
- Limited component configuration to bounded scalar properties and excluded secret-looking and collection properties.
- Added native reload tests for authored pipelines, workflow actions, injected values, hops, and unsafe-property rejection.

## 0.4.0 - 2026-09-10

- Added opt-in synchronous and asynchronous local pipeline/workflow execution.
- Added bounded execution concurrency, timeouts, status, cancellation, and redacted Hop logs.
- Added previewable native semantic mutation for definition metadata, component names, and hop enabled state.
- Added native component move/removal and hop add/removal operations.
- Added `hop_capabilities` and session-aware live synchronization adapters for Hop Desktop and Hop Web/RAP.
- Added a bounded project event bridge with expiring heartbeats, acknowledgements, atomic event writes, and dirty-tab protection.
- Excluded the internal `.hop-mcp` control directory from project catalog, search, read, and mutation tools.
- Verified the same source against Hop 2.19.0 and the current 2.20.0-SNAPSHOT line.
- Added SHA-256 preconditions, backups, atomic replacement, native reload validation, automatic recovery, and explicit session rollback.
- Kept Hop Web read-only and separated execution and mutation authorization flags.
- Added tests for mutation preview, apply, rollback, traversal protection, operation bounds, and opt-in enforcement.

## 0.3.1 - 2026-09-08

- Added bounded, paginated project cataloging with file metadata and SHA-256 fingerprints.
- Added consolidated definition context and project-relative dependency resolution.
- Added filtered, paginated Apache Hop plugin discovery.
- Added opt-in, bounded Hop Web GET/HEAD access with base-path confinement and secret redaction.
- Made MCP JSON mapper and schema validator selection explicit for Hop's isolated plugin classloader.
- Routed Hop console logging to stderr while STDIO is active so stdout remains JSON-RPC-only.
- Extended error, XML, response-body and response-header secret redaction.

## 0.3.0 - 2026-08-31

- Rebuilt Marketplace runtime in native Java 21.
- Added Apache Hop `@HopCommand` integration as `hop mcp`.
- Added Hop GUI Tools menu integration.
- Replaced Python/Java bridge runtime with direct MCP Java SDK 2.0.1 integration.
- Added 12 read-only MCP tools for inspection, search, lineage, validation and dependencies.
- Added project-root confinement, bounded scanning, secure XML parser and secret redaction.
- Added opt-in Apache Hop native deep checker.
- Added Marketplace GitHub Releases catalog/repository metadata.
- Added Codex/Cloud `AGENTS.md` and AI development guide.
