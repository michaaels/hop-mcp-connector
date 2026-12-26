package io.github.michaaels.hop.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hop.core.HopEnvironment;
import org.apache.hop.core.ICheckResult;
import org.apache.hop.core.annotations.Transform;
import org.apache.hop.core.plugins.IPlugin;
import org.apache.hop.core.plugins.PluginRegistry;
import org.apache.hop.core.plugins.TransformPluginType;
import org.apache.hop.core.row.IRowMeta;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.metadata.serializer.memory.MemoryMetadataProvider;
import org.apache.hop.pipeline.PipelineMeta;
import org.apache.hop.pipeline.transform.BaseTransformMeta;
import org.apache.hop.pipeline.transform.ITransform;
import org.apache.hop.pipeline.transform.ITransformData;
import org.apache.hop.pipeline.transform.TransformMeta;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Hop's native check can run code stored in a definition, so it needs both permissions. */
class HopDeepCheckPermissionTest {
  private static final String PLUGIN_ID = "McpCodeRunningCheck";
  private static final AtomicInteger CODE_RUNS = new AtomicInteger();

  @TempDir Path project;

  /** Stands for JavaScript or User Defined Java Class, whose native check runs their code. */
  @Transform(
      id = PLUGIN_ID,
      name = "Code running check",
      description = "Test-only transform",
      categoryDescription = "Test")
  public static final class CodeRunningCheckMeta
      extends BaseTransformMeta<ITransform, ITransformData> {
    @Override
    public void check(
        List<ICheckResult> remarks,
        PipelineMeta pipelineMeta,
        TransformMeta transformMeta,
        IRowMeta prev,
        String[] input,
        String[] output,
        IRowMeta info,
        IVariables variables,
        IHopMetadataProvider metadataProvider) {
      CODE_RUNS.incrementAndGet();
    }
  }

  @BeforeAll
  static void registerPlugin() throws Exception {
    HopEnvironment.init();
    PluginRegistry.getInstance()
        .registerPluginClass(
            CodeRunningCheckMeta.class.getName(), TransformPluginType.class, Transform.class);
  }

  @AfterAll
  static void removePlugin() {
    PluginRegistry registry = PluginRegistry.getInstance();
    IPlugin plugin = registry.findPluginWithId(TransformPluginType.class, PLUGIN_ID);
    if (plugin != null) registry.removePlugin(TransformPluginType.class, plugin);
  }

  @BeforeEach
  void writeDefinition() throws Exception {
    CODE_RUNS.set(0);
    Files.writeString(
        project.resolve("code.hpl"),
        "<pipeline><info><name>code</name></info><transform><name>Code</name><type>"
            + PLUGIN_ID
            + "</type></transform></pipeline>");
  }

  @Test
  void deepCheckPermissionAloneNeverRunsDefinitionCode() throws Exception {
    HopMcpService service = service(true, false);
    try {
      assertFalse(service.isToolEnabled("hop_deep_check"));
      assertThrows(SecurityException.class, () -> service.deepCheck("code.hpl"));
      assertEquals(0, CODE_RUNS.get());
      assertTrue(service.isToolEnabled("hop_test_connection"));
      assertTrue(service.isToolEnabled("hop_schema_compare"));
    } finally {
      service.close();
    }
  }

  @Test
  void executionPermissionAloneDoesNotEnableTheNativeCheck() throws Exception {
    HopMcpService service = service(false, true);
    try {
      assertFalse(service.isToolEnabled("hop_deep_check"));
      assertThrows(SecurityException.class, () -> service.deepCheck("code.hpl"));
      assertEquals(0, CODE_RUNS.get());
    } finally {
      service.close();
    }
  }

  @Test
  void bothPermissionsRunTheNativeCheck() throws Exception {
    HopMcpService service = service(true, true);
    try {
      assertTrue(service.isToolEnabled("hop_deep_check"));
      assertEquals(true, service.deepCheck("code.hpl").get("valid"));
      assertEquals(1, CODE_RUNS.get());
    } finally {
      service.close();
    }
  }

  private HopMcpService service(boolean allowDeepCheck, boolean allowExecution) throws Exception {
    return new HopMcpService(
        new ProjectFiles(project),
        new Variables(),
        new MemoryMetadataProvider(),
        allowDeepCheck,
        allowExecution,
        false,
        false,
        null);
  }
}
