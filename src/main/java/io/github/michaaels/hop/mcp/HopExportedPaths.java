package io.github.michaaels.hop.mcp;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.hop.resource.IResourceNaming.FileNamingType;
import org.apache.hop.resource.SimpleResourceNaming;

/**
 * Finds the definition of the project that a Hop server ran. Hop sends it in a package that has no
 * folders and where its name changes: {@code sales/daily-load.hpl} is {@code daily_load.hpl} there.
 */
final class HopExportedPaths {
  static final String PACKAGE = "<exported-package>!";

  private final ProjectFiles files;
  private final String project;
  private Map<String, String> definitions;

  /**
   * @param project the name of this project in Hop, or null when it has none
   */
  HopExportedPaths(ProjectFiles files, String project) {
    this.files = files;
    this.project = project == null ? "" : project;
  }

  /**
   * @param exported the name in the package
   * @param runProject the project of the run, or null when Hop did not record it
   * @return the path in this project, or the marked name when the run is of another project, or
   *     when no definition or more than one can be the one that ran
   */
  String of(String exported, String runProject) {
    boolean ours = project.equals(runProject == null ? "" : runProject);
    String path = ours ? definitions().get(exported) : null;
    return path == null || path.isEmpty() ? PACKAGE + exported : path;
  }

  private Map<String, String> definitions() {
    if (definitions == null) {
      Map<String, String> found = new HashMap<>();
      for (BoundedProjectWalker.ScannedFile file : definitionFiles()) {
        Path path = file.path();
        String exported = exportedName(path.getFileName().toString());
        // An empty path stands for more than one definition with that name.
        if (exported != null) found.merge(exported, files.relative(path), (one, other) -> "");
      }
      definitions = found;
    }
    return definitions;
  }

  private List<BoundedProjectWalker.ScannedFile> definitionFiles() {
    try {
      BoundedProjectWalker.ScanResult scan = files.definitionScan(ProjectFiles.MAX_SCAN_FILES);
      // Without every file, a definition could have another with the same name.
      return scan.scanLimitReached() || scan.resultsTruncated() ? List.of() : scan.files();
    } catch (IOException unreadable) {
      return List.of();
    }
  }

  private static String exportedName(String file) {
    int dot = file.lastIndexOf('.');
    if (dot <= 0) return null;
    String extension = file.substring(dot + 1).toLowerCase(Locale.ROOT);
    FileNamingType type =
        extension.equals("hpl") ? FileNamingType.PIPELINE : FileNamingType.WORKFLOW;
    return new SimpleResourceNaming().nameResource(file, null, extension, type);
  }
}
