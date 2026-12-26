package io.github.michaaels.hop.mcp;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.google.gson.GsonBuilder;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.apache.hop.core.database.BaseDatabaseMeta;
import org.apache.hop.core.database.DatabaseMeta;
import org.apache.hop.core.database.DatabasePluginType;
import org.apache.hop.core.database.IDatabase;
import org.apache.hop.core.gui.plugin.GuiWidgetElement;
import org.apache.hop.core.plugins.IPlugin;
import org.apache.hop.core.plugins.IPluginType;
import org.apache.hop.core.plugins.PluginRegistry;
import org.apache.hop.core.util.TranslateUtil;
import org.apache.hop.core.variables.DescribedVariable;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.execution.ExecutionInfoLocation;
import org.apache.hop.execution.IExecutionInfoLocation;
import org.apache.hop.execution.plugin.ExecutionInfoLocationPluginType;
import org.apache.hop.execution.profiling.ExecutionDataProfile;
import org.apache.hop.execution.sampler.ExecutionDataSamplerPluginType;
import org.apache.hop.execution.sampler.IExecutionDataSampler;
import org.apache.hop.metadata.api.HopMetadata;
import org.apache.hop.metadata.api.HopMetadataObject;
import org.apache.hop.metadata.api.HopMetadataProperty;
import org.apache.hop.metadata.api.HopMetadataPropertyType;
import org.apache.hop.metadata.api.IHopMetadata;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.metadata.serializer.json.JsonMetadataParser;
import org.apache.hop.metadata.util.ReflectionUtil;
import org.apache.hop.pipeline.config.IPipelineEngineRunConfiguration;
import org.apache.hop.pipeline.config.PipelineRunConfiguration;
import org.apache.hop.pipeline.engine.PipelineEnginePluginType;
import org.apache.hop.server.HopServerMeta;
import org.apache.hop.workflow.config.IWorkflowEngineRunConfiguration;
import org.apache.hop.workflow.config.WorkflowRunConfiguration;
import org.apache.hop.workflow.engine.WorkflowEnginePluginType;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;

/**
 * Describes and edits the metadata that a run on a Hop server, its audit and its data need, through
 * Hop's own classes and serializer.
 *
 * <p>Changes use the shape in which Hop stores an object, such as {@code {"engineRunConfiguration":
 * {"Remote": {"hop_server": "..."}}}}. They are merged into the current object, so a caller sends
 * only what changes.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
final class HopMetadataAuthoring {
  static final int MAX_PROPERTIES = 64;
  static final int MAX_PLUGINS = 100;
  static final int MAX_VARIABLES = 100;
  static final int MAX_SAMPLERS = 10;
  static final int MAX_PROBLEMS = 10;
  static final int MAX_DIFFERENCES = 200;
  static final int MAX_WARNINGS = 50;
  static final int MAX_VALUE_LENGTH = 1_024;
  static final int MAX_OBJECT_BYTES = 256 * 1024;

  private static final String OPTION_PREFIX = BaseDatabaseMeta.ATTRIBUTE_PREFIX_EXTRA_OPTION;

  /** The metadata a client may write; any other type is edited in Hop. */
  enum Type {
    SERVER("server", HopServerMeta.class),
    PIPELINE_RUN("pipeline-run-configuration", PipelineRunConfiguration.class),
    WORKFLOW_RUN("workflow-run-configuration", WorkflowRunConfiguration.class),
    AUDIT("execution-info-location", ExecutionInfoLocation.class),
    DATA_PROFILE("execution-data-profile", ExecutionDataProfile.class),
    DATABASE("rdbms", DatabaseMeta.class);

    final String key;
    final Class<? extends IHopMetadata> managedClass;

    Type(String key, Class<? extends IHopMetadata> managedClass) {
      this.key = key;
      this.managedClass = managedClass;
    }

    static List<String> keys() {
      return Arrays.stream(values()).map(type -> type.key).toList();
    }

    static Type of(String key) {
      for (Type type : values()) if (type.key.equalsIgnoreCase(key)) return type;
      throw new IllegalArgumentException("type must be one of " + keys());
    }
  }

  /** Objects Hop creates from a plugin id, with the plugins a client may choose. */
  private record Family(
      Class<?> contract,
      Class<? extends IPluginType> pluginType,
      Set<String> only,
      Set<String> not) {
    private boolean offers(String id) {
      return (only.isEmpty() || only.contains(id)) && !not.contains(id);
    }
  }

  private static final List<Family> FAMILIES =
      List.of(
          new Family(
              IPipelineEngineRunConfiguration.class,
              PipelineEnginePluginType.class,
              Set.of("Local", "LocalSingle", "Remote"),
              Set.of()),
          new Family(
              IWorkflowEngineRunConfiguration.class,
              WorkflowEnginePluginType.class,
              Set.of("Local", "Remote"),
              Set.of()),
          new Family(
              IExecutionInfoLocation.class,
              ExecutionInfoLocationPluginType.class,
              Set.of(),
              Set.of()),
          new Family(
              IExecutionDataSampler.class,
              ExecutionDataSamplerPluginType.class,
              Set.of(),
              Set.of()),
          // A generic connection is a URL and a driver class, which can run any code.
          new Family(
              IDatabase.class, DatabasePluginType.class, Set.of(), Set.of("GENERIC", "NONE")));

  private enum Rule {
    TEXT("string"),
    NUMBER("integer"),
    HOST("string"),
    PORT("integer"),
    DATABASE("string"),
    SECRET("variable"),
    REFERENCE("reference"),
    FLAG("boolean"),
    CHOICE("choice"),
    PLUGIN("plugin"),
    PLUGINS("plugin_list"),
    VARIABLES("variable_list"),
    ATTRIBUTES("attributes");

    private final String valueType;

    Rule(String valueType) {
      this.valueType = valueType;
    }
  }

  private record Property(
      String key,
      Field field,
      Rule rule,
      List<String> allowed,
      String reference,
      Family family,
      String description) {}

  record Difference(String property, String from, String to) {}

  /** An object as Hop would store it after a change. */
  record Draft(
      byte[] content,
      List<Difference> differences,
      List<String> warnings,
      List<String> unresolvedVariables) {}

  // The name identifies the file, and Hop derives the plugin from the block that holds it.
  private static final Set<String> IDENTITY = Set.of("name", "pluginId", "pluginName");

  // How a server protects itself is not up to a client.
  private static final Set<String> SERVER_KEPT_IN_HOP = Set.of("enableAuth", "sslConfig");

  // Everything else about a connection is left to Hop: a manual URL, SQL to run on connecting, a
  // driver class or a key store can run code or read files.
  private static final Set<String> DATABASE_PROPERTIES =
      Set.of(
          "attributes",
          "connectionType",
          "dataTablespace",
          "databaseName",
          "hostname",
          "indexTablespace",
          "instanceName",
          "password",
          "port",
          "servername",
          "sshTunnelEnabled",
          "sshTunnelHost",
          "sshTunnelPassphrase",
          "sshTunnelPassword",
          "sshTunnelPort",
          "sshTunnelPrivateKeyFile",
          "sshTunnelUsePrivateKey",
          "sshTunnelUsername",
          "useTcps",
          "username",
          "usingIntegratedSecurity",
          "warehouse");

  private static final Set<String> HOSTS =
      Set.of("hostname", "proxyHostname", "servername", "sshTunnelHost");
  private static final Set<String> PORTS = Set.of("port", "proxyPort", "sshTunnelPort");
  private static final Set<String> NUMBERS =
      Set.of(
          "avroValueLimit",
          "binaryValueLimit",
          "dataLoggingDelay",
          "dataLoggingInterval",
          "feedback_size",
          "jsonValueLimit",
          "maxCacheAge",
          "maxCacheSize",
          "persistenceDelay",
          "rowset_size",
          "sampleSize",
          "sample_size",
          "server_poll_delay",
          "server_poll_interval",
          "stringValueLimit",
          "wait_time");
  private static final Set<String> IDENTIFIERS =
      Set.of("dataTablespace", "indexTablespace", "instanceName", "warehouse");

  // A TNS alias or descriptor carries its own address and options.
  private static final List<String> ORACLE_CONNECTION_TYPES =
      List.of("AUTOMATIC", "SID", "SERVICE_NAME");

  private static final Set<String> DATABASE_FLAGS =
      Set.of(
          BaseDatabaseMeta.ATTRIBUTE_QUOTE_ALL_FIELDS,
          BaseDatabaseMeta.ATTRIBUTE_FORCE_IDENTIFIERS_TO_LOWERCASE,
          BaseDatabaseMeta.ATTRIBUTE_FORCE_IDENTIFIERS_TO_UPPERCASE,
          BaseDatabaseMeta.ATTRIBUTE_SUPPORTS_BOOLEAN_DATA_TYPE,
          BaseDatabaseMeta.ATTRIBUTE_SUPPORTS_TIMESTAMP_DATA_TYPE,
          BaseDatabaseMeta.ATTRIBUTE_PRESERVE_RESERVED_WORD_CASE,
          BaseDatabaseMeta.ATTRIBUTE_USE_RESULT_STREAMING);

  // Changing one of these never sends a stored password somewhere else.
  private static final Set<String> NOT_AN_ENDPOINT =
      Set.of("dataTablespace", "description", "indexTablespace", "username", "virtualPath");

  private static final Map<String, String> DESCRIPTIONS =
      Map.ofEntries(
          Map.entry("hostname", "Host name or address"),
          Map.entry("port", "Port"),
          Map.entry("webAppName", "Web application name, when the server runs inside one"),
          Map.entry("username", "User name"),
          Map.entry("password", "Password, as a variable such as ${DB_PASSWORD}"),
          Map.entry("sslMode", "Whether to connect over HTTPS"),
          Map.entry("proxyHostname", "Proxy host name"),
          Map.entry("proxyPort", "Proxy port"),
          Map.entry("nonProxyHosts", "Hosts to reach without the proxy, as a regular expression"),
          Map.entry("description", "Description"),
          Map.entry("virtualPath", "Folder that organizes the object in Hop"),
          Map.entry("executionInfoLocationName", "Audit location that records each run"),
          Map.entry("dataProfile", "Data profile that samples rows of each run"),
          Map.entry("defaultSelection", "Whether Hop proposes this configuration by default"),
          Map.entry("configurationVariables", "Variables to set, as name, value and description"),
          Map.entry("engineRunConfiguration", "Engine: Local, or Remote to run on a Hop server"),
          Map.entry("executionInfoLocation", "Where the audit is stored"),
          Map.entry("dataLoggingDelay", "Milliseconds before the first audit update"),
          Map.entry("dataLoggingInterval", "Milliseconds between audit updates, log included"),
          Map.entry("sampler", "Rows to keep of each transform"),
          Map.entry("rdbms", "Database type and how to connect to it"),
          Map.entry(
              "attributes",
              "PREFERRED_SCHEMA_NAME, Hop flags as Y or N, and JDBC options as"
                  + " EXTRA_OPTION_<type>.<option>"));

  private final IHopMetadataProvider metadataProvider;
  private final IVariables variables;
  private final ProjectFiles files;
  private final PluginRegistry registry = PluginRegistry.getInstance();

  HopMetadataAuthoring(
      ProjectFiles files, IVariables variables, IHopMetadataProvider metadataProvider) {
    this.files = files;
    this.variables = variables;
    this.metadataProvider = metadataProvider;
  }

  /** What a client may set in a type and, given a plugin, in that plugin. */
  Map<String, Object> schema(String typeKey, String pluginId) throws Exception {
    Type type = Type.of(typeKey);
    HopMetadata annotation = type.managedClass.getAnnotation(HopMetadata.class);
    Map<String, Property> properties = properties(type.managedClass);
    Property choice =
        properties.values().stream().filter(item -> item.family() != null).findFirst().orElse(null);
    List<Map<String, Object>> plugins = choice == null ? List.of() : pluginRows(choice.family());
    String chosen = "";
    List<Map<String, Object>> pluginProperties = List.of();
    if (pluginId != null && !pluginId.isBlank()) {
      if (choice == null) throw new IllegalArgumentException(type.key + " has no plugin_id");
      IPlugin plugin = plugin(choice.family(), pluginId);
      if (plugin == null) {
        throw new IllegalArgumentException(
            "plugin_id must be one of " + plugins.stream().map(row -> row.get("id")).toList());
      }
      chosen = plugin.getIds()[0];
      pluginProperties = rows(properties(create(choice.family(), chosen).getClass()));
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("type", type.key);
    result.put("name", TranslateUtil.translate(annotation.name(), type.managedClass));
    result.put("description", TranslateUtil.translate(annotation.description(), type.managedClass));
    result.put("properties", rows(properties));
    result.put("plugin_property", choice == null ? "" : choice.key());
    result.put("plugins", plugins);
    result.put("plugin_id", chosen);
    result.put("plugin_properties", pluginProperties);
    result.put(
        "jdbc_options",
        type == Type.DATABASE
            ? HopMetadataRules.JDBC_OPTIONS.stream().sorted().toList()
            : List.of());
    result.put("example", example(type, chosen));
    return result;
  }

  /** The object after a change. {@code current} is null for a new one. */
  Draft draft(Type type, String name, byte[] current, Map<String, Object> changes)
      throws Exception {
    JSONObject before = current == null ? null : json(parse(type, current));
    JSONObject tree = before == null ? json(create(type, name)) : copy(before);
    List<String> problems = new ArrayList<>();
    merge(type.managedClass, "", tree, changes, problems);
    tree.put("name", name);
    requirePlugin(type, tree, problems);
    checkRun(type, name, tree, problems);
    checkDatabase(type, before, tree, problems);
    checkStoredSecrets(type, before, tree, problems);
    refuse(type, problems);

    // What Hop reads back is what it will use, and it writes it again as its editor does.
    JSONObject after = json(parse(type, tree.toJSONString().getBytes(StandardCharsets.UTF_8)));
    byte[] content = content(after);
    if (content.length > MAX_OBJECT_BYTES) {
      throw new IllegalArgumentException("The object exceeds " + MAX_OBJECT_BYTES + " bytes");
    }
    return new Draft(
        content, differences(type, before, after), warnings(type, after), unresolved(after));
  }

  /** Reads stored content through Hop's parser, as Hop would when it loads the file. */
  IHopMetadata parse(Type type, byte[] content) throws McpException {
    try (JsonParser reader =
        new JsonFactory().createParser(new String(content, StandardCharsets.UTF_8))) {
      reader.nextToken();
      JsonMetadataParser parser = new JsonMetadataParser(type.managedClass, metadataProvider);
      return (IHopMetadata) parser.loadJsonObject(type.managedClass, reader);
    } catch (Exception failure) {
      throw McpException.validation(
          "METADATA_UNREADABLE",
          "Hop cannot read this "
              + type.key
              + " object. Check that its file is valid and that its plugin is installed.");
    }
  }

  /** Stored content as this connector would write it, so that two copies can be compared. */
  byte[] normalized(Type type, byte[] stored) throws Exception {
    return content(json(parse(type, stored)));
  }

  /** The names of the variables in an object that have no value in this process. */
  List<String> unresolved(Map<String, Object> json) {
    Set<String> names = new LinkedHashSet<>();
    collectVariables(json, names);
    return names.stream()
        .filter(name -> variables == null || variables.getVariable(name) == null)
        .limit(MAX_WARNINGS)
        .toList();
  }

  JSONObject json(IHopMetadata object) throws Exception {
    return new JsonMetadataParser(object.getClass(), metadataProvider).getJsonObject(object);
  }

  // Hop writes its metadata files this way.
  private static byte[] content(JSONObject json) {
    return new GsonBuilder()
        .setPrettyPrinting()
        .create()
        .toJson(com.google.gson.JsonParser.parseString(json.toJSONString()))
        .getBytes(StandardCharsets.UTF_8);
  }

  private static void refuse(Type type, List<String> problems) throws McpException {
    if (problems.isEmpty()) return;
    int shown = Math.min(problems.size(), MAX_PROBLEMS);
    String more = problems.size() > shown ? " (and " + (problems.size() - shown) + " more)" : "";
    throw McpException.validation(
        "METADATA_INVALID",
        "Nothing was changed in this "
            + type.key
            + ": "
            + String.join("; ", problems.subList(0, shown))
            + more);
  }

  // ---- What can be set

  private Map<String, Property> properties(Class<?> owner) {
    Map<String, Property> result = new TreeMap<>();
    boolean database = IDatabase.class.isAssignableFrom(owner);
    for (Field field : ReflectionUtil.findAllFields(owner)) {
      HopMetadataProperty annotation = field.getAnnotation(HopMetadataProperty.class);
      if (annotation == null || Modifier.isStatic(field.getModifiers())) continue;
      String key = annotation.key().isEmpty() ? field.getName() : annotation.key();
      if (IDENTITY.contains(key)
          || (owner == HopServerMeta.class && SERVER_KEPT_IN_HOP.contains(key))
          || (database && !DATABASE_PROPERTIES.contains(key))) continue;
      Property property = property(owner, field, annotation, key);
      if (property != null) result.putIfAbsent(key, property);
    }
    return result;
  }

  private Property property(
      Class<?> owner, Field field, HopMetadataProperty annotation, String key) {
    Class<?> type = field.getType();
    String description = describe(owner, field, key);
    Family family = family(type);
    if (family != null) {
      return new Property(key, field, Rule.PLUGIN, List.of(), "", family, description);
    }
    if (List.class.equals(type) && field.getGenericType() instanceof ParameterizedType list) {
      Class<?> element = rawClass(list.getActualTypeArguments()[0]);
      if (DescribedVariable.class.equals(element)) {
        return new Property(key, field, Rule.VARIABLES, List.of(), "", null, description);
      }
      Family elements = family(element);
      return elements == null
          ? null
          : new Property(key, field, Rule.PLUGINS, List.of(), "", elements, description);
    }
    if (Map.class.equals(type)) {
      return IDatabase.class.isAssignableFrom(owner)
          ? new Property(key, field, Rule.ATTRIBUTES, List.of(), "", null, description)
          : null;
    }
    if (boolean.class.equals(type) || Boolean.class.equals(type)) {
      return new Property(key, field, Rule.FLAG, List.of(), "", null, description);
    }
    if (type.isEnum()) {
      List<String> names =
          "connectionType".equals(key)
              ? ORACLE_CONNECTION_TYPES
              : Arrays.stream(type.getEnumConstants()).map(String::valueOf).toList();
      return new Property(key, field, Rule.CHOICE, names, "", null, description);
    }
    if (int.class.equals(type) || long.class.equals(type)) {
      return new Property(key, field, Rule.NUMBER, List.of(), "", null, description);
    }
    if (!String.class.equals(type)) return null;
    if (annotation.password() || SensitiveData.isSensitiveKey(key)) {
      return new Property(key, field, Rule.SECRET, List.of(), "", null, description);
    }
    String reference = referencedType(annotation.hopMetadataPropertyType());
    Rule rule =
        !reference.isEmpty()
            ? Rule.REFERENCE
            : HOSTS.contains(key)
                ? Rule.HOST
                : PORTS.contains(key)
                    ? Rule.PORT
                    : NUMBERS.contains(key)
                        ? Rule.NUMBER
                        : "databaseName".equals(key) ? Rule.DATABASE : Rule.TEXT;
    return new Property(key, field, rule, List.of(), reference, null, description);
  }

  private static Class<?> rawClass(java.lang.reflect.Type type) {
    if (type instanceof Class<?> raw) return raw;
    return type instanceof ParameterizedType generic ? (Class<?>) generic.getRawType() : null;
  }

  private static Family family(Class<?> type) {
    for (Family family : FAMILIES) if (family.contract().equals(type)) return family;
    return null;
  }

  /** The metadata type that a property names, such as the server of a remote run configuration. */
  private String referencedType(HopMetadataPropertyType referenced) {
    if (referenced == null || referenced == HopMetadataPropertyType.NONE) return "";
    for (Type type : Type.values()) {
      HopMetadata annotation = type.managedClass.getAnnotation(HopMetadata.class);
      if (annotation.hopMetadataPropertyType() == referenced) return type.key;
    }
    return "";
  }

  private static String describe(Class<?> owner, Field field, String key) {
    GuiWidgetElement widget = field.getAnnotation(GuiWidgetElement.class);
    String fallback = DESCRIPTIONS.getOrDefault(key, key.replace('_', ' '));
    if (widget == null) return fallback;
    for (String text : List.of(widget.toolTip(), widget.label())) {
      if (text.isBlank()) continue;
      String translated = TranslateUtil.translate(text, owner);
      if (translated != null && !translated.isBlank() && !translated.startsWith("!")) {
        return translated.strip();
      }
    }
    return fallback;
  }

  private List<Map<String, Object>> rows(Map<String, Property> properties) {
    List<Map<String, Object>> rows = new ArrayList<>();
    for (Property property : properties.values()) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("key", property.key());
      row.put("description", property.description());
      row.put("value_type", property.rule().valueType);
      row.put("allowed_values", property.allowed());
      row.put("reference", property.reference());
      rows.add(row);
      if (rows.size() == MAX_PROPERTIES) break;
    }
    return rows;
  }

  private List<Map<String, Object>> pluginRows(Family family) {
    return registry.getPlugins(family.pluginType()).stream()
        .filter(plugin -> family.offers(plugin.getIds()[0]))
        .sorted(Comparator.comparing(plugin -> plugin.getIds()[0], String.CASE_INSENSITIVE_ORDER))
        .limit(MAX_PLUGINS)
        .map(
            plugin -> {
              Map<String, Object> row = new LinkedHashMap<>();
              row.put("id", plugin.getIds()[0]);
              row.put("name", String.valueOf(plugin.getName()));
              return row;
            })
        .toList();
  }

  private static Map<String, Object> example(Type type, String pluginId) {
    return switch (type) {
      case SERVER ->
          Map.of(
              "hostname",
              "192.168.1.50",
              "port",
              "8181",
              "username",
              "cluster",
              "password",
              "${HOP_SERVER_PASSWORD}");
      case PIPELINE_RUN, WORKFLOW_RUN ->
          "Local".equals(pluginId)
              ? Map.of(
                  "engineRunConfiguration",
                  Map.of("Local", Map.of()),
                  "executionInfoLocationName",
                  "<audit location>")
              : Map.of(
                  "engineRunConfiguration",
                  Map.of(
                      "Remote",
                      Map.of(
                          "hop_server",
                          "<server>",
                          "run_config",
                          "<run configuration the server uses>",
                          "export_resources",
                          true)));
      case AUDIT ->
          "remote-location".equals(pluginId)
              ? Map.of(
                  "executionInfoLocation",
                  Map.of(
                      "remote-location",
                      Map.of("server", "<server>", "location", "<audit location on the server>")))
              : Map.of(
                  "executionInfoLocation",
                  Map.of("local-folder", Map.of("rootFolder", "${user.home}/hop-audit")));
      case DATA_PROFILE ->
          Map.of(
              "sampler",
              List.of(Map.of("FirstRowsExecutionDataSampler", Map.of("sampleSize", "100"))));
      case DATABASE ->
          Map.of(
              "rdbms",
              Map.of(
                  pluginId.isEmpty() ? "POSTGRESQL" : pluginId,
                  Map.of(
                      "hostname",
                      "db.example.com",
                      "databaseName",
                      "sales",
                      "username",
                      "etl",
                      "password",
                      "${DB_PASSWORD}")));
    };
  }

  // ---- Merging a change

  private void merge(
      Class<?> owner, String path, JSONObject target, Map<?, ?> changes, List<String> problems)
      throws Exception {
    Map<String, Property> writable = properties(owner);
    for (Map.Entry<?, ?> change : changes.entrySet()) {
      String key = String.valueOf(change.getKey());
      String at = path.isEmpty() ? key : path + "." + key;
      Property property = writable.get(key);
      if (property == null) {
        problems.add(
            isStored(owner, key)
                ? at + " is set in Hop"
                : at + " does not exist; use one of " + writable.keySet());
        continue;
      }
      Object value = change.getValue();
      switch (property.rule()) {
        case PLUGIN -> mergePlugin(property, at, target, value, problems);
        case PLUGINS -> target.put(key, plugins(property, at, value, problems));
        case VARIABLES -> target.put(key, variableList(at, value, problems));
        case ATTRIBUTES -> mergeAttributes(at, target, value, problems);
        default -> target.put(key, scalar(property, at, value, problems));
      }
    }
  }

  private static boolean isStored(Class<?> owner, String key) {
    for (Field field : ReflectionUtil.findAllFields(owner)) {
      HopMetadataProperty annotation = field.getAnnotation(HopMetadataProperty.class);
      if (annotation == null) continue;
      if (key.equals(annotation.key().isEmpty() ? field.getName() : annotation.key())) return true;
    }
    return false;
  }

  private void mergePlugin(
      Property property, String at, JSONObject target, Object value, List<String> problems)
      throws Exception {
    Map.Entry<IPlugin, Map<?, ?>> choice = choice(property.family(), at, value, problems);
    if (choice == null) return;
    String id = choice.getKey().getIds()[0];
    Object instance = create(property.family(), id);
    JSONObject stored = pluginBlock(target.get(property.key()), id);
    JSONObject block = stored == null ? json(property.family(), instance) : stored;
    merge(instance.getClass(), at + "." + id, block, choice.getValue(), problems);
    JSONObject wrapper = new JSONObject();
    wrapper.put(id, block);
    target.put(property.key(), wrapper);
  }

  private JSONArray plugins(Property property, String at, Object value, List<String> problems)
      throws Exception {
    JSONArray result = new JSONArray();
    if (value == null) return result;
    if (!(value instanceof List<?> list) || list.size() > MAX_SAMPLERS) {
      problems.add(at + " must be a list of at most " + MAX_SAMPLERS + " objects");
      return result;
    }
    for (int i = 0; i < list.size(); i++) {
      JSONObject holder = new JSONObject();
      mergePlugin(property, at + "[" + i + "]", holder, list.get(i), problems);
      if (holder.get(property.key()) != null) result.add(holder.get(property.key()));
    }
    return result;
  }

  /** The plugin and its settings in {@code {"Remote": {...}}}. */
  private Map.Entry<IPlugin, Map<?, ?>> choice(
      Family family, String at, Object value, List<String> problems) {
    if (!(value instanceof Map<?, ?> map) || map.size() != 1) {
      problems.add(at + " must be an object with one plugin id, such as " + exampleOf(family));
      return null;
    }
    Map.Entry<?, ?> entry = map.entrySet().iterator().next();
    String id = String.valueOf(entry.getKey());
    IPlugin plugin = plugin(family, id);
    if (plugin == null) {
      problems.add(
          at
              + ": '"
              + (id.length() > 100 ? id.substring(0, 100) : id)
              + (family.offers(id) ? "' is not installed" : "' is set in Hop")
              + "; here use one of "
              + pluginRows(family).stream().map(row -> row.get("id")).toList());
      return null;
    }
    Object settings = entry.getValue();
    if (settings != null && !(settings instanceof Map<?, ?>)) {
      problems.add(at + "." + id + " must be an object");
      return null;
    }
    return Map.entry(plugin, settings == null ? Map.of() : (Map<?, ?>) settings);
  }

  private static String exampleOf(Family family) {
    if (family.contract() == IDatabase.class) return "{\"POSTGRESQL\": {...}}";
    if (family.contract() == IExecutionInfoLocation.class) return "{\"local-folder\": {...}}";
    if (family.contract() == IExecutionDataSampler.class) {
      return "{\"FirstRowsExecutionDataSampler\": {...}}";
    }
    return "{\"Remote\": {...}}";
  }

  private JSONArray variableList(String at, Object value, List<String> problems) {
    JSONArray result = new JSONArray();
    if (value == null) return result;
    if (!(value instanceof List<?> list) || list.size() > MAX_VARIABLES) {
      problems.add(at + " must be a list of at most " + MAX_VARIABLES + " variables");
      return result;
    }
    for (int i = 0; i < list.size(); i++) {
      String item = at + "[" + i + "]";
      if (!(list.get(i) instanceof Map<?, ?> row)
          || !Set.of("name", "value", "description").containsAll(row.keySet())) {
        problems.add(item + " must have only name, value and description");
        continue;
      }
      JSONObject variable = new JSONObject();
      for (String key : List.of("name", "value", "description")) {
        Object raw = row.get(key);
        String text = raw == null ? "" : String.valueOf(raw);
        String problem = HopMetadataRules.textProblem(text);
        if (problem != null) problems.add(item + "." + key + " " + problem);
        variable.put(key, text);
      }
      String name = (String) variable.get("name");
      if (!name.matches("[A-Za-z_][A-Za-z0-9_.-]{0,127}")) {
        problems.add(item + ".name is not a valid variable name");
      } else if (SensitiveData.isSensitiveKey(name)) {
        String problem = HopMetadataRules.secretProblem((String) variable.get("value"));
        if (problem != null) problems.add(item + ".value " + problem);
      }
      result.add(variable);
    }
    return result;
  }

  private void mergeAttributes(String at, JSONObject target, Object value, List<String> problems) {
    if (!(value instanceof Map<?, ?> changes)) {
      problems.add(at + " must be an object");
      return;
    }
    JSONObject attributes =
        target.get("attributes") instanceof JSONObject stored ? stored : new JSONObject();
    for (Map.Entry<?, ?> change : changes.entrySet()) {
      String key = String.valueOf(change.getKey());
      String text =
          change.getValue() instanceof Boolean flag && DATABASE_FLAGS.contains(key)
              ? (flag ? "Y" : "N")
              : change.getValue() == null ? "" : String.valueOf(change.getValue());
      String problem = HopMetadataRules.textProblem(text);
      if (problem == null) problem = attributeProblem(key, text);
      if (problem != null) {
        problems.add(at + "." + key + " " + problem);
      } else if (change.getValue() == null) {
        attributes.remove(key);
      } else {
        attributes.put(key, text);
      }
    }
    target.put("attributes", attributes);
  }

  private static String attributeProblem(String key, String text) {
    if (DATABASE_FLAGS.contains(key)) return text.matches("[YN]?") ? null : "must be Y or N";
    if (BaseDatabaseMeta.ATTRIBUTE_PREFERRED_SCHEMA_NAME.equals(key)) {
      return HopMetadataRules.identifierProblem(text);
    }
    int dot = key.indexOf('.');
    if (key.startsWith(OPTION_PREFIX)
        && dot > 0
        && HopMetadataRules.JDBC_OPTIONS.contains(key.substring(dot + 1))) {
      return HopMetadataRules.optionValueProblem(text);
    }
    return "is set in Hop; hop_metadata_schema lists the options that can be set here";
  }

  private Object scalar(Property property, String at, Object value, List<String> problems) {
    if (property.rule() == Rule.FLAG) {
      if (value instanceof Boolean) return value;
      if ("true".equals(value) || "false".equals(value)) return Boolean.valueOf((String) value);
      problems.add(at + " must be true or false");
      return false;
    }
    if (value instanceof Map<?, ?> || value instanceof Collection<?> || value instanceof Boolean) {
      problems.add(at + " must be a text or a number");
      return "";
    }
    String text = value == null ? "" : text(value);
    if (property.rule() == Rule.CHOICE) {
      for (String allowed : property.allowed()) if (allowed.equalsIgnoreCase(text)) return allowed;
      problems.add(at + " must be one of " + property.allowed());
      return "";
    }
    String problem = HopMetadataRules.textProblem(text);
    if (problem == null) {
      problem =
          switch (property.rule()) {
            case SECRET -> HopMetadataRules.secretProblem(text);
            case HOST -> HopMetadataRules.hostProblem(text);
            case PORT -> HopMetadataRules.portProblem(text);
            case NUMBER -> HopMetadataRules.numberProblem(text);
            case TEXT ->
                IDENTIFIERS.contains(property.key())
                    ? HopMetadataRules.identifierProblem(text)
                    : null;
            default -> null;
          };
    }
    if (problem != null) problems.add(at + " " + problem);
    boolean numeric = !String.class.equals(property.field().getType());
    return numeric && problem == null && text.matches("[0-9]+") ? Long.valueOf(text) : text;
  }

  // JSON numbers can arrive as 8181 or 8181.0.
  private static String text(Object value) {
    if (value instanceof Number number && number.doubleValue() == number.longValue()) {
      return Long.toString(number.longValue());
    }
    return String.valueOf(value);
  }

  // ---- Checks of the whole object

  private void requirePlugin(Type type, JSONObject tree, List<String> problems) {
    for (Property property : properties(type.managedClass).values()) {
      if (property.rule() != Rule.PLUGIN) continue;
      String id = pluginId(tree.get(property.key()));
      boolean reported =
          problems.stream().anyMatch(problem -> problem.startsWith(property.key() + ":"));
      if (!reported && (id.isEmpty() || id.equals("NONE"))) {
        problems.add(property.key() + " is required, such as " + exampleOf(property.family()));
      }
    }
    if (type == Type.SERVER && isEmpty(tree.get("hostname"))) problems.add("hostname is required");
  }

  private static void checkRun(Type type, String name, JSONObject tree, List<String> problems) {
    if (type != Type.PIPELINE_RUN && type != Type.WORKFLOW_RUN) return;
    JSONObject remote = pluginBlock(tree.get("engineRunConfiguration"), "Remote");
    if (remote == null) return;
    for (String key : List.of("hop_server", "run_config")) {
      if (isEmpty(remote.get(key))) {
        problems.add("engineRunConfiguration.Remote." + key + " is required");
      }
    }
    if (name.equals(remote.get("run_config"))) {
      problems.add(
          "engineRunConfiguration.Remote.run_config must be another configuration: the one that"
              + " runs the flow on the server, with the Local engine");
    }
  }

  private void checkDatabase(Type type, JSONObject before, JSONObject tree, List<String> problems) {
    if (type != Type.DATABASE) return;
    String id = pluginId(tree.get("rdbms"));
    JSONObject now = pluginBlock(tree.get("rdbms"), id);
    if (now == null) return;
    JSONObject was = before == null ? null : pluginBlock(before.get("rdbms"), id);
    String database = string(now.get("databaseName"));
    String host = string(now.get("hostname"));
    if (was != null
        && database.equals(string(was.get("databaseName")))
        && host.equals(string(was.get("hostname")))) return;
    String problem = HopMetadataRules.databaseProblem(id, database);
    if (problem == null && host.isEmpty() && HopMetadataRules.isFileDatabase(id)) {
      problem = fileProblem(database);
    }
    if (problem != null) problems.add("rdbms." + id + ".databaseName " + problem);
  }

  /** A database file is created when it is missing, so it has to be inside the project. */
  private String fileProblem(String database) {
    String file = variables == null ? database : variables.resolve(database);
    if (file == null
        || file.isEmpty()
        || !HopMetadataRules.variables(file).isEmpty()
        || file.startsWith("mem:")
        || file.startsWith(":memory:")
        || file.equals("memory")) return null;
    try {
      Path path = Path.of(file);
      if (path.isAbsolute() && path.normalize().startsWith(files.root())) {
        files.resolveForWrite(files.relative(path.normalize()));
        return null;
      }
    } catch (java.nio.file.NoSuchFileException missing) {
      return "is in a folder that does not exist";
    } catch (Exception outside) {
      // Reported below, as any other place outside the project.
    }
    return "must be a file in the project, such as ${PROJECT_HOME}/data/sales, or be reached"
        + " through hostname";
  }

  /**
   * A stored password is never shown, and pointing its connection at another host would send it
   * there. Whoever changes where a connection goes also says which password to use.
   */
  private void checkStoredSecrets(
      Type type, JSONObject before, JSONObject after, List<String> problems) {
    if (before == null) return;
    checkStoredSecrets(type.managedClass, "", before, after, problems);
    for (Property property : properties(type.managedClass).values()) {
      if (property.rule() != Rule.PLUGIN) continue;
      String id = pluginId(after.get(property.key()));
      JSONObject was = pluginBlock(before.get(property.key()), id);
      JSONObject now = pluginBlock(after.get(property.key()), id);
      if (was == null || now == null) continue;
      try {
        Class<?> owner = create(property.family(), id).getClass();
        checkStoredSecrets(owner, property.key() + "." + id + ".", was, now, problems);
      } catch (Exception unavailable) {
        problems.add(property.key() + ": its plugin is not available here");
      }
    }
  }

  private static void checkStoredSecrets(
      Class<?> owner, String path, JSONObject was, JSONObject now, List<String> problems) {
    for (String secret : secretKeys(owner)) {
      String stored = secretValue(was.get(secret));
      if (stored.isEmpty()
          || HopMetadataRules.isOnlyVariables(stored)
          || !stored.equals(secretValue(now.get(secret)))) continue;
      Set<String> keys = new LinkedHashSet<>(was.keySet());
      keys.addAll(now.keySet());
      for (String key : keys) {
        if (key.equals(secret)
            || NOT_AN_ENDPOINT.contains(key)
            || (secret.startsWith("sshTunnel") && !key.startsWith("sshTunnel"))
            || !changesEndpoint(key, was.get(key), now.get(key))) continue;
        problems.add(
            path
                + key
                + " cannot change while "
                + path
                + secret
                + " is stored, because that password would go to the new place; send "
                + secret
                + " too, as a variable such as ${DB_PASSWORD}");
        break;
      }
    }
  }

  private static boolean changesEndpoint(String key, Object was, Object now) {
    if ("attributes".equals(key)) return !options(was).equals(options(now));
    return !string(was).equals(string(now));
  }

  private static Map<String, String> options(Object attributes) {
    Map<String, String> options = new HashMap<>();
    if (attributes instanceof Map<?, ?> map) {
      map.forEach(
          (key, value) -> {
            if (String.valueOf(key).startsWith(OPTION_PREFIX)) {
              options.put(String.valueOf(key), string(value));
            }
          });
    }
    return options;
  }

  private static Set<String> secretKeys(Class<?> owner) {
    Set<String> keys = new LinkedHashSet<>();
    for (Field field : ReflectionUtil.findAllFields(owner)) {
      HopMetadataProperty annotation = field.getAnnotation(HopMetadataProperty.class);
      if (annotation == null || !String.class.equals(field.getType())) continue;
      String key = annotation.key().isEmpty() ? field.getName() : annotation.key();
      if (annotation.password() || SensitiveData.isSensitiveKey(key)) keys.add(key);
    }
    return keys;
  }

  // Hop stores an empty password as its encryption prefix.
  private static String secretValue(Object stored) {
    String value = string(stored);
    return value.strip().equals("Encrypted") ? "" : value;
  }

  // ---- What a change does

  private List<Difference> differences(Type type, JSONObject before, JSONObject after)
      throws Exception {
    Set<String> secrets = new LinkedHashSet<>(secretKeys(type.managedClass));
    for (Property property : properties(type.managedClass).values()) {
      if (property.rule() != Rule.PLUGIN) continue;
      for (JSONObject side : Arrays.asList(before, after)) {
        String id = side == null ? "" : pluginId(side.get(property.key()));
        if (!id.isEmpty()) secrets.addAll(secretKeys(create(property.family(), id).getClass()));
      }
    }
    Map<String, String> was = new TreeMap<>();
    Map<String, String> now = new TreeMap<>();
    if (before != null) flatten("", before, secrets, was);
    flatten("", after, secrets, now);
    Set<String> paths = new java.util.TreeSet<>(was.keySet());
    paths.addAll(now.keySet());
    List<Difference> differences = new ArrayList<>();
    for (String path : paths) {
      String from = was.getOrDefault(path, "");
      String to = now.getOrDefault(path, "");
      if (from.equals(to)) continue;
      if (differences.size() == MAX_DIFFERENCES) break;
      differences.add(new Difference(path, from, to));
    }
    return differences;
  }

  private static void flatten(
      String path, Object value, Set<String> secrets, Map<String, String> result) {
    if (value instanceof Map<?, ?> map) {
      Set<String> inside = new LinkedHashSet<>(secrets);
      // The value of a variable is as secret as its name says.
      if (!path.isEmpty() && SensitiveData.isSensitiveKey(string(map.get("name")))) {
        inside.add("value");
      }
      map.forEach(
          (key, item) -> {
            // The type and name of the object, and the plugin that its block already names.
            boolean identity = path.isEmpty() ? "name".equals(key) : isPluginLabel(key);
            if (!identity) {
              flatten(path.isEmpty() ? "" + key : path + "." + key, item, inside, result);
            }
          });
    } else if (value instanceof List<?> list) {
      for (int i = 0; i < list.size(); i++) {
        flatten(path + "[" + i + "]", list.get(i), secrets, result);
      }
    } else {
      String key = path.substring(path.lastIndexOf('.') + 1);
      String text = secrets.contains(key) ? secretValue(value) : string(value);
      boolean hidden =
          !text.isEmpty()
              && (secrets.contains(key) || SensitiveData.isSensitiveKey(key))
              && !HopMetadataRules.isOnlyVariables(text)
              && !(value instanceof Boolean);
      String shown = hidden ? SensitiveData.REDACTED : SensitiveData.redactSensitiveText(text);
      result.put(
          path, shown.length() > MAX_VALUE_LENGTH ? shown.substring(0, MAX_VALUE_LENGTH) : shown);
    }
  }

  private static boolean isPluginLabel(Object key) {
    return "pluginId".equals(key) || "pluginName".equals(key);
  }

  private List<String> warnings(Type type, JSONObject after) throws Exception {
    List<String> warnings = new ArrayList<>();
    warnOfMissingReferences(type.managedClass, "", after, warnings);
    for (Property property : properties(type.managedClass).values()) {
      if (property.rule() != Rule.PLUGIN) continue;
      String id = pluginId(after.get(property.key()));
      JSONObject block = pluginBlock(after.get(property.key()), id);
      if (block == null) continue;
      warnOfMissingReferences(
          create(property.family(), id).getClass(),
          property.key() + "." + id + ".",
          block,
          warnings);
    }
    if (type == Type.SERVER
        && !Boolean.TRUE.equals(after.get("sslMode"))
        && !secretValue(after.get("password")).isEmpty()) {
      warnings.add(
          "sslMode is off, so the password and the data travel without encryption; use it only on"
              + " a network you trust");
    }
    if (type == Type.DATABASE) {
      JSONObject block = pluginBlock(after.get("rdbms"), pluginId(after.get("rdbms")));
      if (block != null && !isEmpty(block.get("manualUrl"))) {
        warnings.add(
            "This connection has a manual URL, so Hop ignores its host, port, database name and"
                + " options; clear the URL in Hop to use them");
      }
      if (block != null
          && options(block.get("attributes")).entrySet().stream()
              .anyMatch(
                  option ->
                      HopMetadataRules.trustsAnyCertificate(option.getKey(), option.getValue()))) {
        warnings.add(
            "An option accepts any certificate, so another machine could pose as the database and"
                + " receive the password; use it only on a network you trust");
      }
    }
    return warnings;
  }

  private void warnOfMissingReferences(
      Class<?> owner, String path, JSONObject block, List<String> warnings) throws Exception {
    for (Property property : properties(owner).values()) {
      String name = string(block.get(property.key()));
      if (property.rule() != Rule.REFERENCE
          || name.isEmpty()
          || !HopMetadataRules.variables(name).isEmpty()) continue;
      Class<? extends IHopMetadata> referenced = Type.of(property.reference()).managedClass;
      if (!metadataProvider.getSerializer(referenced).exists(name)) {
        warnings.add(
            path
                + property.key()
                + ": there is no "
                + property.reference()
                + " named '"
                + name
                + "' in this project yet");
      }
    }
  }

  private static void collectVariables(Object value, Set<String> names) {
    if (value instanceof Map<?, ?> map) {
      map.values().forEach(item -> collectVariables(item, names));
    } else if (value instanceof List<?> list) {
      list.forEach(item -> collectVariables(item, names));
    } else if (value instanceof String text) {
      names.addAll(HopMetadataRules.variables(text));
    }
  }

  // ---- Hop objects

  private static IHopMetadata create(Type type, String name) throws Exception {
    IHopMetadata object = type.managedClass.getDeclaredConstructor().newInstance();
    object.setName(name);
    // A server can also be started from its metadata, and must not come up without a password.
    if (object instanceof HopServerMeta server) server.setEnableAuth(true);
    return object;
  }

  private IPlugin plugin(Family family, String id) {
    for (IPlugin plugin : registry.getPlugins(family.pluginType())) {
      for (String candidate : plugin.getIds()) {
        if (candidate.equalsIgnoreCase(id)) {
          return family.offers(plugin.getIds()[0]) ? plugin : null;
        }
      }
    }
    return null;
  }

  /** The object Hop creates for a plugin, with the defaults its editor would propose. */
  private Object create(Family family, String id) throws Exception {
    if (family.contract() == IDatabase.class) {
      DatabaseMeta connection = new DatabaseMeta();
      connection.setDatabaseType(id);
      if (connection.getDefaultDatabasePort() > 0) {
        connection.setPort(Integer.toString(connection.getDefaultDatabasePort()));
      }
      connection.addOptions();
      return connection.getIDatabase();
    }
    HopMetadataObject annotation = family.contract().getAnnotation(HopMetadataObject.class);
    Object object =
        annotation.objectFactory().getDeclaredConstructor().newInstance().createObject(id, null);
    if (object instanceof IExecutionInfoLocation location) {
      IPlugin plugin = plugin(family, id);
      location.setPluginId(id);
      location.setPluginName(plugin == null ? id : plugin.getName());
    }
    return object;
  }

  /** The settings of a plugin object, as Hop writes them inside its owner. */
  private JSONObject json(Family family, Object instance) throws Exception {
    for (Type type : Type.values()) {
      for (Field field : ReflectionUtil.findAllFields(type.managedClass)) {
        boolean single = family.contract().equals(field.getType());
        boolean list =
            List.class.equals(field.getType())
                && field.getGenericType() instanceof ParameterizedType generic
                && family.contract().equals(rawClass(generic.getActualTypeArguments()[0]));
        if (!single && !list) continue;
        IHopMetadata owner = create(type, "defaults");
        ReflectionUtil.setFieldValue(
            owner, field.getName(), field.getType(), single ? instance : List.of(instance));
        HopMetadataProperty annotation = field.getAnnotation(HopMetadataProperty.class);
        Object stored =
            json(owner).get(annotation.key().isEmpty() ? field.getName() : annotation.key());
        Object wrapper = stored instanceof List<?> items ? items.get(0) : stored;
        return (JSONObject) ((JSONObject) wrapper).values().iterator().next();
      }
    }
    throw new IllegalStateException("No metadata type holds " + family.contract().getSimpleName());
  }

  private static JSONObject copy(JSONObject json) {
    return (JSONObject) org.json.simple.JSONValue.parse(json.toJSONString());
  }

  static String pluginId(Object wrapper) {
    return wrapper instanceof Map<?, ?> map && map.size() == 1
        ? String.valueOf(map.keySet().iterator().next())
        : "";
  }

  static JSONObject pluginBlock(Object wrapper, String id) {
    if (!(wrapper instanceof Map<?, ?> map)) return null;
    for (Map.Entry<?, ?> entry : map.entrySet()) {
      if (String.valueOf(entry.getKey()).equalsIgnoreCase(id)
          && entry.getValue() instanceof JSONObject block) return block;
    }
    return null;
  }

  private static String string(Object value) {
    return value == null ? "" : String.valueOf(value);
  }

  private static boolean isEmpty(Object value) {
    return string(value).isBlank();
  }
}
