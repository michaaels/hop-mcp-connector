package io.github.michaaels.hop.mcp;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import org.apache.hop.core.parameters.INamedParameterDefinitions;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.pipeline.PipelineHopMeta;
import org.apache.hop.pipeline.PipelineMeta;
import org.apache.hop.pipeline.transform.TransformMeta;
import org.apache.hop.workflow.WorkflowHopMeta;
import org.apache.hop.workflow.WorkflowMeta;
import org.apache.hop.workflow.action.ActionMeta;

/**
 * Applies a deliberately small set of mutations through Hop semantic objects. The caller never
 * supplies XML; Hop owns parsing and serialization.
 */
final class HopDefinitionMutator {
  static final int MAX_OPERATIONS = 50;

  private final ProjectFiles files;
  private final IVariables variables;
  private final IHopMetadataProvider metadataProvider;
  private final HopSemanticEventSink eventSink;
  private final HopComponentAuthoring componentAuthoring;
  private final Consumer<Path> definitionInvalidator;
  private final HopFileTransactions transactions;
  private HopWebProjectWork.Session webWork;

  HopDefinitionMutator(
      ProjectFiles files, IVariables variables, IHopMetadataProvider metadataProvider) {
    this(files, variables, metadataProvider, HopSemanticEventSink.NONE);
  }

  HopDefinitionMutator(
      ProjectFiles files,
      IVariables variables,
      IHopMetadataProvider metadataProvider,
      HopSemanticEventSink eventSink) {
    this(files, variables, metadataProvider, eventSink, ignored -> {});
  }

  HopDefinitionMutator(
      ProjectFiles files,
      IVariables variables,
      IHopMetadataProvider metadataProvider,
      HopSemanticEventSink eventSink,
      Consumer<Path> definitionInvalidator) {
    this(
        files,
        variables,
        metadataProvider,
        eventSink,
        definitionInvalidator,
        new HopFileTransactions(files));
  }

  HopDefinitionMutator(
      ProjectFiles files,
      IVariables variables,
      IHopMetadataProvider metadataProvider,
      HopSemanticEventSink eventSink,
      Consumer<Path> definitionInvalidator,
      HopFileTransactions transactions) {
    this.files = files;
    this.transactions = transactions;
    this.variables = variables;
    this.metadataProvider = metadataProvider;
    this.eventSink = eventSink == null ? HopSemanticEventSink.NONE : eventSink;
    this.componentAuthoring = new HopComponentAuthoring(metadataProvider);
    this.definitionInvalidator =
        definitionInvalidator == null ? ignored -> {} : definitionInvalidator;
  }

  synchronized Map<String, Object> mutate(
      String relative,
      String requestedKind,
      List<Map<String, Object>> operations,
      String expectedSha256,
      boolean apply)
      throws Exception {
    return mutate(relative, requestedKind, operations, expectedSha256, apply, "mutation_applied");
  }

  void webWork(HopWebProjectWork.Session work) {
    webWork = work;
  }

  Path target(String relative) throws IOException {
    return files.resolveForWrite(relative);
  }

  synchronized Map<String, Object> mutate(
      String relative,
      String requestedKind,
      List<Map<String, Object>> operations,
      String expectedSha256,
      boolean apply,
      String eventType)
      throws Exception {
    Path target = target(relative);
    try (var work = apply && webWork != null ? webWork.write(target) : null) {
      return mutateTarget(
          relative, requestedKind, operations, expectedSha256, apply, eventType, target);
    }
  }

  private Map<String, Object> mutateTarget(
      String relative,
      String requestedKind,
      List<Map<String, Object>> operations,
      String expectedSha256,
      boolean apply,
      String eventType,
      Path target)
      throws Exception {
    requireRuntime();
    String kind = kind(relative, requestedKind);
    List<Map<String, Object>> requestedOperations =
        operations == null ? List.of() : List.copyOf(operations);
    if (requestedOperations.size() > MAX_OPERATIONS) {
      throw new IllegalArgumentException("operations cannot exceed " + MAX_OPERATIONS + " entries");
    }

    boolean existed = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
    byte[] previous = existed ? files.readBytes(target) : new byte[0];
    String oldHash = ProjectFiles.sha256(previous);
    verifyPrecondition(existed, oldHash, expectedSha256, apply);

    Definition definition =
        existed ? load(kind, previous, target.toString()) : create(kind, target, relative);
    Map<String, Object> before = definition.summary();
    List<Map<String, Object>> changes = new ArrayList<>();
    for (Map<String, Object> operation : requestedOperations) {
      changes.add(definition.apply(operation));
    }

    byte[] serialized = definition.xml().getBytes(StandardCharsets.UTF_8);
    if (serialized.length > ProjectFiles.MAX_READ_BYTES) {
      throw new IOException("Serialized definition exceeds write limit: " + serialized.length);
    }
    validateSerialized(kind, serialized, target.toString());
    String newHash = ProjectFiles.sha256(serialized);

    Map<String, Object> result = new LinkedHashMap<>();
    result.put("path", relative.replace('\\', '/'));
    result.put("kind", kind);
    result.put("target_exists", existed);
    result.put("preview", !apply);
    result.put("applied", false);
    result.put("changed", !oldHash.equals(newHash));
    result.put("old_sha256", oldHash);
    result.put("new_sha256", newHash);
    result.put("before", before);
    result.put("after", definition.summary());
    result.put("changes", changes);
    result.put("native_reload_valid", true);
    result.put("backup", "");
    result.put("transaction_id", "");
    result.put("rollback_available", false);

    if (!apply || oldHash.equals(newHash)) {
      return result;
    }

    HopFileTransactions.Receipt receipt =
        transactions.commit(
            new HopFileTransactions.Write(
                relative,
                kind,
                "definition",
                target,
                existed ? previous : null,
                serialized,
                file -> validateFile(kind, file),
                definitionInvalidator::accept));
    result.put("atomic_replace_used", receipt.atomicReplaceUsed());
    result.put("applied", true);
    result.put("preview", false);
    result.put("backup", receipt.backedUp() ? "protected" : "");
    result.put("transaction_id", receipt.id());
    result.put("rollback_available", true);
    result.put("expires_at", receipt.expiresAt().toString());
    result.put(
        "semantic_event_published",
        eventType != null
            && publishEvent(
                new HopSemanticEventSink.Event(
                    eventType,
                    relative.replace('\\', '/'),
                    kind,
                    receipt.id(),
                    oldHash,
                    newHash,
                    changes)));
    return result;
  }

  synchronized Map<String, Object> rollback(String transactionId, String expectedSha256)
      throws Exception {
    String relative = transactions.require(transactionId).relative();
    HopFileTransactions.Restored restored;
    try (var work = webWork == null ? null : webWork.write(target(relative))) {
      restored = transactions.rollback(transactionId, expectedSha256);
    }
    Map<String, Object> result = rollbackResult(transactionId, restored);
    result.put(
        "semantic_event_published",
        publishEvent(
            new HopSemanticEventSink.Event(
                "mutation_rolled_back",
                relative.replace('\\', '/'),
                restored.write().kind(),
                transactionId,
                restored.replacedSha256(),
                restored.restoredSha256(),
                List.of())));
    return result;
  }

  static Map<String, Object> rollbackResult(
      String transactionId, HopFileTransactions.Restored restored) {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("transaction_id", transactionId);
    result.put("path", restored.write().relative().replace('\\', '/'));
    result.put("rolled_back", true);
    result.put("restored_existing_file", restored.write().previous() != null);
    result.put("restored_sha256", restored.restoredSha256());
    result.put("atomic_replace_used", restored.atomicReplaceUsed());
    result.put("semantic_event_published", false);
    return result;
  }

  private boolean publishEvent(HopSemanticEventSink.Event event) {
    try {
      return eventSink.publish(event);
    } catch (RuntimeException ignored) {
      return false;
    }
  }

  private void requireRuntime() {
    if (variables == null || metadataProvider == null) {
      throw new IllegalStateException(
          "Native mutation requires an initialized variables space and metadata provider");
    }
  }

  private static void verifyPrecondition(
      boolean existed, String oldHash, String expectedSha256, boolean apply) throws IOException {
    if (!existed && expectedSha256 != null && !expectedSha256.isBlank()) {
      throw new IllegalArgumentException(
          "expected_sha256 must be empty when creating a definition");
    }
    if (existed
        && expectedSha256 != null
        && !expectedSha256.isBlank()
        && !expectedSha256.equalsIgnoreCase(oldHash)) {
      throw McpException.precondition(
          "STALE_SHA256",
          "Definition changed since it was read; refresh its SHA-256 and retry.",
          true);
    }
    if (apply && existed && (expectedSha256 == null || expectedSha256.isBlank())) {
      throw new IllegalArgumentException(
          "expected_sha256 is required when mutating an existing definition");
    }
  }

  private Definition create(String kind, Path target, String relative) {
    String defaultName = target.getFileName().toString();
    int dot = defaultName.lastIndexOf('.');
    if (dot > 0) defaultName = defaultName.substring(0, dot);
    if ("pipeline".equals(kind)) {
      PipelineMeta meta = new PipelineMeta();
      meta.setFilename(target.toString());
      meta.setNameSynchronizedWithFilename(false);
      meta.setName(defaultName);
      return new PipelineDefinition(meta);
    }
    WorkflowMeta meta = new WorkflowMeta();
    meta.setFilename(target.toString());
    meta.setNameSynchronizedWithFilename(false);
    meta.setName(defaultName);
    return new WorkflowDefinition(meta);
  }

  private Definition load(String kind, byte[] content, String filename) throws Exception {
    String xml = new String(content, StandardCharsets.UTF_8);
    HopXml.parse(xml);
    if ("pipeline".equals(kind)) {
      return new PipelineDefinition(
          new PipelineMeta(new ByteArrayInputStream(content), metadataProvider, variables));
    }
    return new WorkflowDefinition(
        new WorkflowMeta(new ByteArrayInputStream(content), metadataProvider, variables));
  }

  private void validateSerialized(String kind, byte[] content, String filename) throws Exception {
    load(kind, content, filename);
  }

  private void validateFile(String kind, Path target) throws Exception {
    byte[] content = files.readBytes(target);
    validateSerialized(kind, content, target.toString());
  }

  private static String kind(String relative, String requestedKind) {
    if (relative == null || relative.isBlank()) {
      throw new IllegalArgumentException("path is required");
    }
    String lower = relative.toLowerCase(Locale.ROOT);
    String inferred =
        lower.endsWith(".hpl") ? "pipeline" : lower.endsWith(".hwf") ? "workflow" : null;
    if (inferred == null) {
      throw new IllegalArgumentException("Native mutation supports .hpl and .hwf definitions only");
    }
    if (requestedKind != null
        && !requestedKind.isBlank()
        && !inferred.equals(requestedKind.toLowerCase(Locale.ROOT))) {
      throw new IllegalArgumentException("kind does not match the definition file extension");
    }
    return inferred;
  }

  record VisualDraft(
      HopGuidedPresentation.Graph baseline,
      HopGuidedPresentation.Graph result,
      HopNativeDraft nativeDraft) {}

  synchronized VisualDraft visualPreview(
      String relative,
      String requestedKind,
      List<Map<String, Object>> operations,
      String expectedSha256)
      throws Exception {
    requireRuntime();
    String kind = kind(relative, requestedKind);
    Path target = files.resolveForWrite(relative);
    boolean existed = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
    byte[] bytes = existed ? files.readBytes(target) : new byte[0];
    if (!ProjectFiles.sha256(bytes).equals(expectedSha256))
      throw McpException.precondition(
          "STALE_SHA256", "The definition changed while preparing its visual preview.", false);
    Definition definition =
        existed ? load(kind, bytes, target.toString()) : create(kind, target, relative);
    var baseline = definition.visual();
    String baselineXml = definition.xml();
    for (var operation : operations) definition.apply(operation);
    return new VisualDraft(
        baseline, definition.visual(), new HopNativeDraft(baselineXml, definition.xml()));
  }

  private interface Definition {
    Map<String, Object> summary();

    Map<String, Object> apply(Map<String, Object> operation) throws Exception;

    String xml() throws Exception;

    HopGuidedPresentation.Graph visual();
  }

  private final class PipelineDefinition implements Definition {
    private final PipelineMeta meta;

    private PipelineDefinition(PipelineMeta meta) {
      this.meta = meta;
    }

    @Override
    public HopGuidedPresentation.Graph visual() {
      return HopGuidedPresentation.graph(meta);
    }

    @Override
    public Map<String, Object> summary() {
      return Map.of(
          "name", value(meta.getName()),
          "description_present", meta.getDescription() != null && !meta.getDescription().isBlank(),
          "component_count", meta.nrTransforms(),
          "hop_count", meta.nrPipelineHops());
    }

    @Override
    public Map<String, Object> apply(Map<String, Object> operation) throws Exception {
      String name = operationName(operation);
      if ("auto_layout".equals(name)) HopFlowLayout.validateOptions(operation);
      if (operation.containsKey("distribute")
          && !List.of("add_component", "update_component").contains(name)) {
        throw new IllegalArgumentException(
            "distribute is only supported for pipeline add/update_component");
      }
      return switch (name) {
        case "add_component" -> {
          String componentName = required(operation, "name");
          if (meta.findTransform(componentName, null) != null) {
            throw McpException.conflict(
                "SEMANTIC_ENTITY_EXISTS", "Transform name already exists: " + componentName);
          }
          int x = optionalCoordinate(operation, "x", 50);
          int y = optionalCoordinate(operation, "y", 50);
          TransformMeta transform =
              componentAuthoring.createTransform(
                  required(operation, "plugin_id"),
                  componentName,
                  operation.get("properties"),
                  operation.get("property_groups"),
                  x,
                  y);
          transform.setDistributes(
              optionalBoolean(operation, "distribute", transform.isDistributes()));
          meta.addTransform(transform);
          yield Map.of(
              "operation",
              name,
              "component",
              componentName,
              "plugin_id",
              transform.getPluginId(),
              "distribute",
              transform.isDistributes(),
              "x",
              x,
              "y",
              y,
              "property_count",
              propertyCount(operation.get("properties")),
              "property_group_count",
              propertyCount(operation.get("property_groups")));
        }
        case "update_component" -> {
          String componentName = required(operation, "component");
          requireComponentUpdates(operation);
          TransformMeta transform = requireTransform(meta, componentName);
          componentAuthoring.updateComponent(
              transform.getTransform(),
              operation.get("properties"),
              operation.get("property_groups"));
          if (operation.containsKey("distribute")) {
            transform.setDistributes(booleanValue(operation, "distribute"));
          }
          yield Map.of(
              "operation", name,
              "component", componentName,
              "plugin_id", transform.getPluginId(),
              "distribute", transform.isDistributes(),
              "property_count", propertyCount(operation.get("properties")),
              "property_group_count", propertyCount(operation.get("property_groups")));
        }
        case "add_parameter", "remove_parameter" -> {
          String parameter = required(operation, "name");
          if (name.equals("remove_parameter")) removeParameter(meta, parameter);
          else meta.addParameterDefinition(parameter, stringValue(operation, "value", 8192), "");
          yield Map.of("operation", name, "parameter", parameter);
        }
        case "set_name" -> {
          String next = required(operation, "value");
          String previous = value(meta.getName());
          meta.setNameSynchronizedWithFilename(false);
          meta.setName(next);
          yield change(name, "from", previous, "to", next);
        }
        case "set_description" -> {
          meta.setDescription(stringValue(operation, "value", 8192));
          yield Map.of("operation", name, "description_changed", true);
        }
        case "rename_component" -> {
          String component = required(operation, "component");
          String next = required(operation, "new_name");
          TransformMeta transform = meta.findTransform(component, null);
          if (transform == null)
            throw new IllegalArgumentException("Unknown transform: " + component);
          if (meta.findTransform(next, transform) != null) {
            throw McpException.conflict(
                "SEMANTIC_ENTITY_EXISTS", "Transform name already exists: " + next);
          }
          transform.setName(next);
          yield change(name, "from", component, "to", next);
        }
        case "auto_layout" ->
            HopFlowLayout.arrange(
                meta,
                optionalCoordinate(operation, "x", 80),
                optionalCoordinate(operation, "y", 80));
        case "move_component" -> {
          String component = required(operation, "component");
          TransformMeta transform = requireTransform(meta, component);
          int x = coordinate(operation, "x");
          int y = coordinate(operation, "y");
          transform.setLocation(x, y);
          yield Map.of("operation", name, "component", component, "x", x, "y", y);
        }
        case "add_hop" -> {
          String from = required(operation, "from");
          String to = required(operation, "to");
          TransformMeta fromMeta = requireTransform(meta, from);
          TransformMeta toMeta = requireTransform(meta, to);
          if (fromMeta == toMeta) throw new IllegalArgumentException("A hop cannot target itself");
          if (meta.findPipelineHop(fromMeta, toMeta, true) != null) {
            throw McpException.conflict(
                "SEMANTIC_ENTITY_EXISTS", "Hop already exists: " + from + " -> " + to);
          }
          boolean enabled = optionalBoolean(operation, "enabled", true);
          meta.addPipelineHop(
              meta.nrPipelineHops(), new PipelineHopMeta(fromMeta, toMeta, enabled));
          yield Map.of("operation", name, "from", from, "to", to, "enabled", enabled);
        }
        case "remove_hop" -> {
          String from = required(operation, "from");
          String to = required(operation, "to");
          PipelineHopMeta hop =
              meta.findPipelineHop(requireTransform(meta, from), requireTransform(meta, to), true);
          if (hop == null) throw new IllegalArgumentException("Unknown hop: " + from + " -> " + to);
          meta.removePipelineHop(hop);
          yield Map.of("operation", name, "from", from, "to", to);
        }
        case "set_hop_enabled" -> {
          String from = required(operation, "from");
          String to = required(operation, "to");
          TransformMeta fromMeta = meta.findTransform(from, null);
          TransformMeta toMeta = meta.findTransform(to, null);
          if (fromMeta == null || toMeta == null) {
            throw new IllegalArgumentException("Unknown transform in hop: " + from + " -> " + to);
          }
          PipelineHopMeta hop = meta.findPipelineHop(fromMeta, toMeta, true);
          if (hop == null) throw new IllegalArgumentException("Unknown hop: " + from + " -> " + to);
          boolean enabled = booleanValue(operation, "enabled");
          hop.setEnabled(enabled);
          yield Map.of("operation", name, "from", from, "to", to, "enabled", enabled);
        }
        case "remove_component" -> {
          String component = required(operation, "component");
          TransformMeta transform = requireTransform(meta, component);
          meta.removeTransform(meta.indexOfTransform(transform));
          yield Map.of("operation", name, "component", component);
        }
        default -> throw new IllegalArgumentException("Unsupported pipeline mutation: " + name);
      };
    }

    @Override
    public String xml() throws Exception {
      return meta.getXml(variables);
    }
  }

  private final class WorkflowDefinition implements Definition {
    private final WorkflowMeta meta;

    private WorkflowDefinition(WorkflowMeta meta) {
      this.meta = meta;
    }

    @Override
    public HopGuidedPresentation.Graph visual() {
      return HopGuidedPresentation.graph(meta);
    }

    @Override
    public Map<String, Object> summary() {
      return Map.of(
          "name", value(meta.getName()),
          "description_present", meta.getDescription() != null && !meta.getDescription().isBlank(),
          "component_count", meta.nrActions(),
          "hop_count", meta.nrWorkflowHops());
    }

    @Override
    public Map<String, Object> apply(Map<String, Object> operation) throws Exception {
      String name = operationName(operation);
      if ("auto_layout".equals(name)) HopFlowLayout.validateOptions(operation);
      if (operation.containsKey("distribute")) {
        throw new IllegalArgumentException("distribute is only supported for pipeline components");
      }
      return switch (name) {
        case "add_component" -> {
          String componentName = required(operation, "name");
          if (meta.findAction(componentName) != null) {
            throw McpException.conflict(
                "SEMANTIC_ENTITY_EXISTS", "Action name already exists: " + componentName);
          }
          int x = optionalCoordinate(operation, "x", 50);
          int y = optionalCoordinate(operation, "y", 50);
          ActionMeta action =
              componentAuthoring.createAction(
                  meta,
                  required(operation, "plugin_id"),
                  componentName,
                  operation.get("properties"),
                  operation.get("property_groups"),
                  x,
                  y);
          meta.addAction(action);
          yield Map.of(
              "operation", name,
              "component", componentName,
              "plugin_id", action.getAction().getPluginId(),
              "x", x,
              "y", y,
              "property_count", propertyCount(operation.get("properties")),
              "property_group_count", propertyCount(operation.get("property_groups")));
        }
        case "update_component" -> {
          String componentName = required(operation, "component");
          requireComponentUpdates(operation);
          ActionMeta action = requireAction(meta, componentName);
          componentAuthoring.updateComponent(
              action.getAction(), operation.get("properties"), operation.get("property_groups"));
          yield Map.of(
              "operation", name,
              "component", componentName,
              "plugin_id", action.getAction().getPluginId(),
              "property_count", propertyCount(operation.get("properties")),
              "property_group_count", propertyCount(operation.get("property_groups")));
        }
        case "add_parameter", "remove_parameter" -> {
          String parameter = required(operation, "name");
          if (name.equals("remove_parameter")) removeParameter(meta, parameter);
          else meta.addParameterDefinition(parameter, stringValue(operation, "value", 8192), "");
          yield Map.of("operation", name, "parameter", parameter);
        }
        case "set_name" -> {
          String next = required(operation, "value");
          String previous = value(meta.getName());
          meta.setNameSynchronizedWithFilename(false);
          meta.setName(next);
          yield change(name, "from", previous, "to", next);
        }
        case "set_description" -> {
          meta.setDescription(stringValue(operation, "value", 8192));
          yield Map.of("operation", name, "description_changed", true);
        }
        case "rename_component" -> {
          String component = required(operation, "component");
          String next = required(operation, "new_name");
          ActionMeta action = meta.findAction(component);
          if (action == null) throw new IllegalArgumentException("Unknown action: " + component);
          ActionMeta existing = meta.findAction(next);
          if (existing != null && existing != action) {
            throw McpException.conflict(
                "SEMANTIC_ENTITY_EXISTS", "Action name already exists: " + next);
          }
          action.setName(next);
          yield change(name, "from", component, "to", next);
        }
        case "auto_layout" ->
            HopFlowLayout.arrange(
                meta,
                optionalCoordinate(operation, "x", 80),
                optionalCoordinate(operation, "y", 80));
        case "move_component" -> {
          String component = required(operation, "component");
          ActionMeta action = requireAction(meta, component);
          int x = coordinate(operation, "x");
          int y = coordinate(operation, "y");
          action.setLocation(x, y);
          yield Map.of("operation", name, "component", component, "x", x, "y", y);
        }
        case "add_hop" -> {
          String from = required(operation, "from");
          String to = required(operation, "to");
          ActionMeta fromMeta = requireAction(meta, from);
          ActionMeta toMeta = requireAction(meta, to);
          if (fromMeta == toMeta) throw new IllegalArgumentException("A hop cannot target itself");
          if (meta.findWorkflowHop(fromMeta, toMeta, true) != null) {
            throw new IllegalArgumentException("Hop already exists: " + from + " -> " + to);
          }
          WorkflowHopMeta hop = new WorkflowHopMeta(fromMeta, toMeta);
          hop.setEnabled(optionalBoolean(operation, "enabled", true));
          if (operation.containsKey("unconditional")) {
            hop.setUnconditional(booleanValue(operation, "unconditional"));
          }
          if (operation.containsKey("evaluation")) {
            hop.setEvaluation(booleanValue(operation, "evaluation"));
          }
          meta.addWorkflowHop(meta.nrWorkflowHops(), hop);
          yield Map.of(
              "operation",
              name,
              "from",
              from,
              "to",
              to,
              "enabled",
              hop.isEnabled(),
              "evaluation",
              hop.isEvaluation(),
              "unconditional",
              hop.isUnconditional());
        }
        case "remove_hop" -> {
          String from = required(operation, "from");
          String to = required(operation, "to");
          WorkflowHopMeta hop =
              meta.findWorkflowHop(requireAction(meta, from), requireAction(meta, to), true);
          if (hop == null) throw new IllegalArgumentException("Unknown hop: " + from + " -> " + to);
          meta.removeWorkflowHop(hop);
          yield Map.of("operation", name, "from", from, "to", to);
        }
        case "set_hop_enabled" -> {
          String from = required(operation, "from");
          String to = required(operation, "to");
          ActionMeta fromMeta = meta.findAction(from);
          ActionMeta toMeta = meta.findAction(to);
          if (fromMeta == null || toMeta == null) {
            throw new IllegalArgumentException("Unknown action in hop: " + from + " -> " + to);
          }
          WorkflowHopMeta hop = meta.findWorkflowHop(fromMeta, toMeta, true);
          if (hop == null) throw new IllegalArgumentException("Unknown hop: " + from + " -> " + to);
          boolean enabled = booleanValue(operation, "enabled");
          hop.setEnabled(enabled);
          yield Map.of("operation", name, "from", from, "to", to, "enabled", enabled);
        }
        case "remove_component" -> {
          String component = required(operation, "component");
          ActionMeta action = requireAction(meta, component);
          meta.removeAction(meta.indexOfAction(action));
          yield Map.of("operation", name, "component", component);
        }
        default -> throw new IllegalArgumentException("Unsupported workflow mutation: " + name);
      };
    }

    @Override
    public String xml() throws Exception {
      return meta.getXml(variables);
    }
  }

  private static TransformMeta requireTransform(PipelineMeta meta, String name) {
    TransformMeta transform = meta.findTransform(name, null);
    if (transform == null) throw new IllegalArgumentException("Unknown transform: " + name);
    return transform;
  }

  private static ActionMeta requireAction(WorkflowMeta meta, String name) {
    ActionMeta action = meta.findAction(name);
    if (action == null) throw new IllegalArgumentException("Unknown action: " + name);
    return action;
  }

  private static String operationName(Map<String, Object> operation) {
    if (operation == null) throw new IllegalArgumentException("operation cannot be null");
    return required(operation, "operation").toLowerCase(Locale.ROOT);
  }

  private static String required(Map<String, Object> values, String key) {
    String value = stringValue(values, key);
    if (value.isBlank()) throw new IllegalArgumentException(key + " is required");
    return value;
  }

  private static String stringValue(Map<String, Object> values, String key) {
    return stringValue(values, key, 1024);
  }

  private static String stringValue(Map<String, Object> values, String key, int maxLength) {
    Object value = values.get(key);
    if (value == null) throw new IllegalArgumentException(key + " is required");
    String text = String.valueOf(value);
    if (text.length() > maxLength)
      throw new IllegalArgumentException(key + " cannot exceed " + maxLength + " characters");
    return text;
  }

  private static boolean booleanValue(Map<String, Object> values, String key) {
    Object value = values.get(key);
    if (value instanceof Boolean bool) return bool;
    if (value instanceof String text
        && ("true".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text))) {
      return Boolean.parseBoolean(text);
    }
    throw new IllegalArgumentException(key + " must be a boolean");
  }

  private static boolean optionalBoolean(Map<String, Object> values, String key, boolean fallback) {
    return values.containsKey(key) ? booleanValue(values, key) : fallback;
  }

  private static int coordinate(Map<String, Object> values, String key) {
    Object value = values.get(key);
    int coordinate;
    if (value instanceof Number number) {
      coordinate = number.intValue();
    } else {
      try {
        coordinate = Integer.parseInt(String.valueOf(value));
      } catch (RuntimeException e) {
        throw new IllegalArgumentException(key + " must be an integer", e);
      }
    }
    if (coordinate < 0 || coordinate > 1_000_000) {
      throw new IllegalArgumentException(key + " must be between 0 and 1000000");
    }
    return coordinate;
  }

  private static int optionalCoordinate(Map<String, Object> values, String key, int fallback) {
    return values.containsKey(key) ? coordinate(values, key) : fallback;
  }

  private static int propertyCount(Object value) {
    return value instanceof Map<?, ?> map ? map.size() : 0;
  }

  private static void requireComponentUpdates(Map<String, Object> operation) {
    if (propertyCount(operation.get("properties")) == 0
        && propertyCount(operation.get("property_groups")) == 0
        && !operation.containsKey("distribute")) {
      throw new IllegalArgumentException(
          "update_component requires properties, property_groups or distribute");
    }
  }

  private static Map<String, Object> change(
      String operation, String firstKey, Object first, String secondKey, Object second) {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("operation", operation);
    result.put(firstKey, first);
    result.put(secondKey, second);
    return result;
  }

  private static void removeParameter(INamedParameterDefinitions meta, String parameter)
      throws Exception {
    record Definition(String name, String defaultValue, String description) {}
    List<Definition> retained = new ArrayList<>();
    boolean found = false;
    for (String name : meta.listParameters()) {
      if (name.equals(parameter)) {
        found = true;
        continue;
      }
      retained.add(
          new Definition(name, meta.getParameterDefault(name), meta.getParameterDescription(name)));
    }
    if (!found) throw new IllegalArgumentException("Unknown parameter: " + parameter);
    meta.removeAllParameters();
    for (Definition definition : retained) {
      meta.addParameterDefinition(
          definition.name(), definition.defaultValue(), definition.description());
    }
  }

  private static String value(String value) {
    return value == null ? "" : value;
  }
}
