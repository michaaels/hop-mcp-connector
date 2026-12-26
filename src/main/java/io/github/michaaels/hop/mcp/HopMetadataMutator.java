package io.github.michaaels.hop.mcp;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.metadata.api.IHopMetadata;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.metadata.serializer.json.JsonMetadataProvider;
import org.apache.hop.metadata.serializer.json.JsonMetadataSerializer;
import org.apache.hop.metadata.serializer.multi.MultiMetadataProvider;
import org.apache.hop.server.HopServerMeta;

/**
 * Creates and changes the metadata files of the project: preview, SHA-256 precondition, protected
 * backup, native reload and rollback, as for pipelines and workflows.
 */
final class HopMetadataMutator {
  static final String NOUN = "metadata";

  /** What was on a Hop server before a change. It stays in memory, as the server keeps no copy. */
  private record ServerWrite(
      String server,
      HopMetadataAuthoring.Type type,
      String name,
      byte[] previous,
      Instant expiresAt) {}

  private final ProjectFiles files;
  private final IVariables variables;
  private final IHopMetadataProvider metadataProvider;
  private final HopMetadataAuthoring authoring;
  private final HopFileTransactions transactions;
  private final Map<String, ServerWrite> serverWrites = new LinkedHashMap<>();

  HopMetadataMutator(
      ProjectFiles files,
      IVariables variables,
      IHopMetadataProvider metadataProvider,
      HopMetadataAuthoring authoring,
      HopFileTransactions transactions) {
    this.files = files;
    this.variables = variables;
    this.metadataProvider = metadataProvider;
    this.authoring = authoring;
    this.transactions = transactions;
  }

  synchronized Map<String, Object> mutate(
      String typeKey,
      String requestedName,
      Map<String, Object> changes,
      String expectedSha256,
      boolean apply)
      throws Exception {
    HopMetadataAuthoring.Type type = HopMetadataAuthoring.Type.of(typeKey);
    String name = HopMetadataRules.requireName(requestedName);
    JsonMetadataProvider projectMetadata = projectMetadata();
    String relative = relativeFile(projectMetadata, type, name);
    Path file = files.root().resolve(relative);
    boolean existed = Files.exists(file, LinkOption.NOFOLLOW_LINKS);
    byte[] previous = existed ? files.readBytes(files.resolveForWrite(relative)) : null;
    String oldSha256 = ProjectFiles.sha256(existed ? previous : new byte[0]);

    byte[] inherited = existed ? null : inherited(type, name);
    HopMetadataAuthoring.Draft draft =
        authoring.draft(
            type, name, existed ? previous : inherited, changes == null ? Map.of() : changes);
    List<String> warnings = new ArrayList<>(draft.warnings());
    if (inherited != null) {
      warnings.add(
          "Another "
              + type.key
              + " named '"
              + name
              + "' comes from outside this project, such as a parent project; this creates a"
              + " complete copy that takes its place here");
    }
    boolean changed = !existed || !draft.differences().isEmpty();
    verifyPrecondition(existed, oldSha256, expectedSha256, apply && changed);
    byte[] content = changed ? draft.content() : previous;

    Map<String, Object> result = new LinkedHashMap<>();
    result.put("type", type.key);
    result.put("name", name);
    result.put("path", relative);
    result.put("target_exists", existed);
    result.put("preview", !apply);
    result.put("applied", false);
    result.put("changed", changed);
    result.put("old_sha256", oldSha256);
    result.put("new_sha256", ProjectFiles.sha256(content));
    result.put("changes", differences(draft));
    result.put("warnings", warnings);
    result.put("unresolved_variables", draft.unresolvedVariables());
    result.put("native_reload_valid", true);
    result.put("backup", "");
    result.put("transaction_id", "");
    result.put("rollback_available", false);
    if (!apply || !changed) return result;

    files.createFolder(relative.substring(0, relative.lastIndexOf('/')));
    HopFileTransactions.Receipt receipt =
        transactions.commit(
            new HopFileTransactions.Write(
                relative,
                type.key,
                NOUN,
                files.resolveForWrite(relative),
                previous,
                content,
                target -> reload(type, name, target),
                target -> {}));
    result.put("applied", true);
    result.put("preview", false);
    result.put("backup", receipt.backedUp() ? "protected" : "");
    result.put("transaction_id", receipt.id());
    result.put("rollback_available", true);
    result.put("expires_at", receipt.expiresAt().toString());
    result.put("atomic_replace_used", receipt.atomicReplaceUsed());
    return result;
  }

  /**
   * Writes an audit location in the metadata of a Hop server, which needs it there to answer what
   * it recorded. The rest of what a run uses travels with it from this project.
   */
  synchronized Map<String, Object> mutateOnServer(
      String serverName,
      String typeKey,
      String requestedName,
      Map<String, Object> changes,
      String expectedSha256,
      boolean apply)
      throws Exception {
    HopMetadataAuthoring.Type type = HopMetadataAuthoring.Type.of(typeKey);
    if (type != HopMetadataAuthoring.Type.AUDIT) {
      throw new IllegalArgumentException(
          "Only an "
              + HopMetadataAuthoring.Type.AUDIT.key
              + " can be written on a Hop server; the rest goes from this project with each run");
    }
    String name = HopMetadataRules.requireName(requestedName);
    HopServerClient client = client(serverName);
    byte[] previous = stored(client, type, name);
    boolean existed = previous != null;
    String oldSha256 = ProjectFiles.sha256(existed ? previous : new byte[0]);

    HopMetadataAuthoring.Draft draft =
        authoring.draft(type, name, previous, changes == null ? Map.of() : changes);
    boolean changed = !existed || !draft.differences().isEmpty();
    verifyPrecondition(existed, oldSha256, expectedSha256, apply && changed);
    String newSha256 = ProjectFiles.sha256(draft.content());
    List<String> warnings = new ArrayList<>(draft.warnings());
    if (!draft.unresolvedVariables().isEmpty()) {
      warnings.add(
          "The server resolves these variables, so define them there: "
              + String.join(", ", draft.unresolvedVariables()));
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("type", type.key);
    result.put("name", name);
    result.put("server", serverName);
    result.put("path", "");
    result.put("target_exists", existed);
    result.put("preview", !apply);
    result.put("applied", false);
    result.put("changed", changed);
    result.put("old_sha256", oldSha256);
    result.put("new_sha256", newSha256);
    result.put("changes", differences(draft));
    result.put("warnings", warnings);
    result.put("unresolved_variables", List.of());
    result.put("native_reload_valid", true);
    result.put("backup", "");
    result.put("transaction_id", "");
    result.put("rollback_available", false);
    if (!apply || !changed) return result;

    serverWrites.values().removeIf(write -> !Instant.now().isBefore(write.expiresAt()));
    if (serverWrites.size() >= HopFileTransactions.MAX_TRANSACTIONS) {
      throw new IllegalStateException(
          "Mutation transaction limit reached; retry after a transaction expires");
    }
    String id = UUID.randomUUID().toString();
    Instant expiresAt = Instant.now().plus(HopFileTransactions.TRANSACTION_TTL);
    ServerWrite write = new ServerWrite(serverName, type, name, previous, expiresAt);
    // Kept from before the write, so that it can be undone however the write ends.
    serverWrites.put(id, write);
    try {
      client.saveMetadata(type.key, new String(draft.content(), StandardCharsets.UTF_8));
      requireStored(client, type, name, newSha256);
    } catch (Exception failure) {
      throw recovered(client, id, write, failure);
    }
    result.put("applied", true);
    result.put("preview", false);
    result.put("backup", existed ? "protected" : "");
    result.put("transaction_id", id);
    result.put("rollback_available", true);
    result.put("expires_at", expiresAt.toString());
    return result;
  }

  synchronized boolean holds(String transactionId) {
    return serverWrites.containsKey(transactionId)
        || (transactions.holds(transactionId)
            && NOUN.equals(transactions.require(transactionId).noun()));
  }

  synchronized Map<String, Object> rollback(String transactionId, String expectedSha256)
      throws Exception {
    ServerWrite write = serverWrites.get(transactionId);
    return write == null
        ? HopDefinitionMutator.rollbackResult(
            transactionId, transactions.rollback(transactionId, expectedSha256))
        : rollbackOnServer(transactionId, write, expectedSha256);
  }

  private Map<String, Object> rollbackOnServer(
      String transactionId, ServerWrite write, String expectedSha256) throws Exception {
    if (!Instant.now().isBefore(write.expiresAt())) {
      serverWrites.remove(transactionId);
      throw new IllegalArgumentException("Unknown or already rolled back mutation transaction");
    }
    HopServerClient client = client(write.server());
    byte[] current = stored(client, write.type(), write.name());
    if (current == null || !ProjectFiles.sha256(current).equalsIgnoreCase(expectedSha256)) {
      throw McpException.precondition(
          "ROLLBACK_STALE_SHA256",
          "The metadata of the server changed after the mutation; preview it again before"
              + " rollback.",
          true);
    }
    String restoredSha256 = restore(client, write);
    serverWrites.remove(transactionId);
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("transaction_id", transactionId);
    result.put("path", "");
    result.put("rolled_back", true);
    result.put("restored_existing_file", write.previous() != null);
    result.put("restored_sha256", restoredSha256);
    result.put("atomic_replace_used", false);
    result.put("semantic_event_published", false);
    return result;
  }

  /** Puts back what the server had before a write, and returns its SHA-256. */
  private String restore(HopServerClient client, ServerWrite write) throws Exception {
    if (write.previous() == null) {
      client.deleteMetadata(write.type().key, write.name());
      return ProjectFiles.sha256(new byte[0]);
    }
    String sha256 = ProjectFiles.sha256(write.previous());
    client.saveMetadata(write.type().key, new String(write.previous(), StandardCharsets.UTF_8));
    requireStored(client, write.type(), write.name(), sha256);
    return sha256;
  }

  /** Undoes a write that failed or could not be checked, and says how the server was left. */
  private Exception recovered(
      HopServerClient client, String transactionId, ServerWrite write, Exception failure) {
    // A cancelled call must not leave its change on the server either.
    boolean interrupted = Thread.interrupted();
    String outcome;
    try {
      byte[] current = stored(client, write.type(), write.name());
      if (!Arrays.equals(current, write.previous())) restore(client, write);
      serverWrites.remove(transactionId);
      outcome = "The server has what it had before.";
    } catch (Exception unrecovered) {
      failure.addSuppressed(unrecovered);
      outcome =
          "The server may have the change. When it answers, preview the object there and undo the"
              + " change with hop_rollback_mutation and transaction_id "
              + transactionId
              + ".";
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
    if (failure instanceof InterruptedException) return failure;
    return failure instanceof McpException known
        ? known.with(outcome)
        : McpException.execution(
            "HOP_SERVER_ERROR", "The change on the Hop server did not complete. " + outcome);
  }

  private HopServerClient client(String serverName) throws Exception {
    HopServerMeta server = metadataProvider.getSerializer(HopServerMeta.class).load(serverName);
    if (server == null) {
      throw McpException.validation(
          "HOP_SERVER_NOT_DEFINED",
          "There is no server with that name in this project; define it first.");
    }
    List<String> missing = authoring.unresolved(authoring.json(server));
    if (!missing.isEmpty()) {
      throw McpException.precondition(
          "VARIABLES_WITHOUT_VALUE",
          "The server was not contacted, because these variables have no value here: "
              + String.join(", ", missing)
              + ".",
          false);
    }
    return new HopServerClient(server, variables);
  }

  /** What the server has, in the form in which this connector writes it. */
  private byte[] stored(HopServerClient client, HopMetadataAuthoring.Type type, String name)
      throws Exception {
    String json = client.readMetadata(type.key, name);
    return json == null ? null : authoring.normalized(type, json.getBytes(StandardCharsets.UTF_8));
  }

  private void requireStored(
      HopServerClient client, HopMetadataAuthoring.Type type, String name, String sha256)
      throws Exception {
    byte[] stored = stored(client, type, name);
    if (stored == null || !ProjectFiles.sha256(stored).equals(sha256)) {
      throw McpException.execution(
          "HOP_SERVER_STORED_SOMETHING_ELSE",
          "The Hop server accepted the audit location but does not have it as it was sent. Check it"
              + " there; its version or its metadata folder can be the cause.");
    }
  }

  static List<Map<String, Object>> differences(HopMetadataAuthoring.Draft draft) {
    return draft.differences().stream()
        .map(
            difference -> {
              Map<String, Object> row = new LinkedHashMap<>();
              row.put("property", difference.property());
              row.put("from", difference.from());
              row.put("to", difference.to());
              return row;
            })
        .toList();
  }

  static void verifyPrecondition(
      boolean existed, String oldSha256, String expectedSha256, boolean apply) throws McpException {
    boolean given = expectedSha256 != null && !expectedSha256.isBlank();
    if (!existed && given) {
      throw new IllegalArgumentException(
          "expected_sha256 must be empty when creating a metadata object");
    }
    if (existed && given && !expectedSha256.equalsIgnoreCase(oldSha256)) {
      throw McpException.precondition(
          "STALE_SHA256",
          "The metadata object changed since it was read; preview it again and retry.",
          true);
    }
    if (existed && apply && !given) {
      throw new IllegalArgumentException(
          "expected_sha256 is required to change an existing metadata object; use old_sha256 of"
              + " its preview");
    }
  }

  // Load the written file and check that Hop now finds the object by its name.
  private void reload(HopMetadataAuthoring.Type type, String name, Path target) throws Exception {
    authoring.parse(type, files.readBytes(target));
    if (metadataProvider.getSerializer(type.managedClass).load(name) == null) {
      throw new IllegalStateException("Hop does not find the metadata object after writing it");
    }
  }

  private byte[] inherited(HopMetadataAuthoring.Type type, String name) throws Exception {
    if (!metadataProvider.getSerializer(type.managedClass).exists(name)) return null;
    IHopMetadata object = metadataProvider.getSerializer(type.managedClass).load(name);
    return object == null
        ? null
        : authoring.json(object).toJSONString().getBytes(StandardCharsets.UTF_8);
  }

  /** The last provider with a folder in the project: Hop lets it take the place of the others. */
  private JsonMetadataProvider projectMetadata() throws McpException {
    List<IHopMetadataProvider> providers =
        metadataProvider instanceof MultiMetadataProvider multi
            ? multi.getProviders()
            : metadataProvider == null ? List.of() : List.of(metadataProvider);
    for (int i = providers.size() - 1; i >= 0; i--) {
      if (providers.get(i) instanceof JsonMetadataProvider json
          && isInProject(json.getBaseFolder())) return json;
    }
    throw McpException.validation(
        "METADATA_FOLDER_UNAVAILABLE",
        "Hop reads the metadata of this project from a folder outside its root, which cannot be"
            + " changed from here.");
  }

  private boolean isInProject(String folder) {
    Path path = path(folder);
    return path != null && path.startsWith(files.root()) && !path.equals(files.root());
  }

  private String relativeFile(
      JsonMetadataProvider provider, HopMetadataAuthoring.Type type, String name) throws Exception {
    JsonMetadataSerializer<?> serializer =
        (JsonMetadataSerializer<?>) provider.getSerializer(type.managedClass);
    // An object that Hop still keeps under an older name of its type is changed where it is.
    String existing = serializer.findFilename(name);
    Path file = path(existing == null ? serializer.calculateFilename(name) : existing);
    if (file == null || !file.startsWith(files.root())) {
      throw McpException.security(
          "PATH_OUTSIDE_PROJECT", "Path must remain under the configured project root.");
    }
    return files.relative(file);
  }

  private Path path(String location) {
    String resolved = variables == null ? location : variables.resolve(location);
    if (resolved == null || resolved.isBlank()) return null;
    try {
      Path path = resolved.startsWith("file:") ? Path.of(URI.create(resolved)) : Path.of(resolved);
      Path absolute = path.toAbsolutePath().normalize();
      // The root is a real path, and the folder can be reached through a link to the project.
      for (Path parent = absolute; parent != null; parent = parent.getParent()) {
        if (Files.exists(parent)) {
          return parent.toRealPath().resolve(parent.relativize(absolute)).normalize();
        }
      }
      return absolute;
    } catch (InvalidPathException unsupported) {
      throw new IllegalArgumentException(
          "This system cannot name a file like that; use plain letters and digits");
    } catch (Exception notAFile) {
      return null;
    }
  }
}
