package com.github.bazelbuild.rules_jvm_external.maven;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Model;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;
import org.junit.Test;

public class PomGeneratorTest {

  private static final String TEMPLATE =
      "<project>\n"
          + "    <modelVersion>4.0.0</modelVersion>\n"
          + "    <groupId>{groupId}</groupId>\n"
          + "    <artifactId>{artifactId}</artifactId>\n"
          + "    <version>{version}</version>\n"
          + "    <name>${project.artifactId} internal</name>\n"
          + "    <dependencies>\n"
          + "    </dependencies>\n"
          + "</project>\n";

  private static final String BOM_TEMPLATE =
      "<project>\n"
          + "    <modelVersion>4.0.0</modelVersion>\n"
          + "    <packaging>pom</packaging>\n"
          + "    <dependencyManagement>\n"
          + "        <dependencies>\n"
          + "        </dependencies>\n"
          + "    </dependencyManagement>\n"
          + "</project>\n";

  @Test
  public void dependenciesAreMergedIntoTheTemplate() throws Exception {
    String pom =
        PomGenerator.generate(
            "com.example:app:1.0.0",
            TEMPLATE,
            false,
            false,
            List.of(PomGenerator.dependency("com.example:other:2.0.0", "runtime", "")));

    Model model = read(pom);
    assertEquals("com.example", model.getGroupId());
    assertEquals("app", model.getArtifactId());
    assertEquals("1.0.0", model.getVersion());
    assertEquals(1, model.getDependencies().size());
    Dependency dependency = model.getDependencies().get(0);
    assertEquals("com.example", dependency.getGroupId());
    assertEquals("other", dependency.getArtifactId());
    assertEquals("2.0.0", dependency.getVersion());
    assertEquals("runtime", dependency.getScope());
  }

  @Test
  public void theCompileScopeIsOmittedAsMavenDefaultsIt() throws Exception {
    String pom =
        PomGenerator.generate(
            "com.example:app:1.0.0",
            TEMPLATE,
            false,
            false,
            List.of(PomGenerator.dependency("com.example:other:2.0.0", "compile", "")));

    Model model = read(pom);
    assertFalse(model.getDependencies().get(0).toString().contains("scope"));
    assertEquals(null, model.getDependencies().get(0).getScope());
  }

  @Test
  public void classifierTypeAndExclusionsAreWrittenWhenPresent() throws Exception {
    String pom =
        PomGenerator.generate(
            "com.example:app:1.0.0",
            TEMPLATE,
            false,
            false,
            List.of(
                PomGenerator.dependency(
                    "com.example:other:2.0.0:natives@aar",
                    "runtime",
                    "com.google.guava:failureaccess,com.squareup:okhttp")));

    Dependency dependency = read(pom).getDependencies().get(0);
    assertEquals("natives", dependency.getClassifier());
    assertEquals("aar", dependency.getType());
    assertEquals(2, dependency.getExclusions().size());
    assertEquals("com.google.guava", dependency.getExclusions().get(0).getGroupId());
    assertEquals("okhttp", dependency.getExclusions().get(1).getArtifactId());
  }

  @Test
  public void templateMetadataAndTemplateDependenciesAreKept() throws Exception {
    String template =
        "<project>\n"
            + "    <modelVersion>4.0.0</modelVersion>\n"
            + "    <name>{artifactId} extra metadata</name>\n"
            + "    <dependencies>\n"
            + "        <dependency>\n"
            + "            <groupId>hand</groupId>\n"
            + "            <artifactId>written</artifactId>\n"
            + "            <version>1</version>\n"
            + "        </dependency>\n"
            + "    </dependencies>\n"
            + "</project>\n";

    String pom =
        PomGenerator.generate(
            "com.example:app:1.0.0",
            template,
            false,
            false,
            List.of(PomGenerator.dependency("com.example:other:2.0.0", "runtime", "")));

    Model model = read(pom);
    assertEquals("app extra metadata", model.getName());
    assertEquals(2, model.getDependencies().size());
    assertEquals("hand", model.getDependencies().get(0).getGroupId());
    assertEquals("com.example", model.getDependencies().get(1).getGroupId());
  }

  @Test
  public void bomsManageDependenciesInsteadOfDeclaringThem() throws Exception {
    String pom =
        PomGenerator.generate(
            "com.example:bom:1.0.0",
            BOM_TEMPLATE,
            true,
            false,
            List.of(
                PomGenerator.dependency("com.example:app:1.0.0", "compile", ""),
                PomGenerator.dependency("com.example:other:2.0.0@pom", "import", "")));

    Model model = read(pom);
    assertTrue(model.getDependencies().isEmpty());
    List<Dependency> managed = model.getDependencyManagement().getDependencies();
    assertEquals(2, managed.size());
    assertFalse(managed.get(0).toString().contains("scope"));
    assertEquals(null, managed.get(0).getScope());
    assertEquals("pom", managed.get(1).getType());
    assertEquals("import", managed.get(1).getScope());
  }

  @Test
  public void generatedOutputIsStable() throws Exception {
    List<Dependency> deps =
        List.of(
            PomGenerator.dependency("com.example:b:2.0.0", "runtime", ""),
            PomGenerator.dependency("com.example:a:1.0.0", "runtime", ""));
    String first = PomGenerator.generate("com.example:app:1.0.0", TEMPLATE, false, false, deps);
    String second = PomGenerator.generate("com.example:app:1.0.0", TEMPLATE, false, false, deps);
    assertEquals(first, second);
  }

  @Test
  public void aVariableTheCoordinatesDoNotSetIsAnError() throws Exception {
    String template = TEMPLATE.replace("{artifactId}", "{classifier}");

    try {
      PomGenerator.generate("com.example:app:1.0.0", template, false, false, List.of());
      fail("Expected an unset variable to fail");
    } catch (IllegalArgumentException e) {
      assertTrue(
          "Message should name the variable: " + e.getMessage(),
          e.getMessage().contains("{classifier}"));
    }
  }

  @Test
  public void anUnknownVariableIsAnError() throws Exception {
    String template = TEMPLATE.replace("{artifactId}", "{banana}");

    try {
      PomGenerator.generate("com.example:app:1.0.0", template, false, false, List.of());
      fail("Expected an unknown variable to fail");
    } catch (IllegalArgumentException e) {
      assertTrue(
          "Message should list valid variables: " + e.getMessage(),
          e.getMessage().contains("groupId"));
    }
  }

  @Test
  public void mavenStyleExpressionsAreLeftAlone() throws Exception {
    String template = TEMPLATE.replace("${project.artifactId}", "{artifactId}");
    template = template.replace("<name>", "<name>replaced-${project.artifactId} ");

    try {
      // ${project.artifactId} must not be read as the {project.artifactId} variable
      PomGenerator.generate("com.example:app:1.0.0", template, false, false, List.of());
    } catch (IllegalArgumentException e) {
      fail("Maven-style expressions should not be treated as template variables: " + e.getMessage());
    }
  }

  @Test
  public void theLegacyDependenciesPlaceholderIsAnError() throws Exception {
    String template = TEMPLATE.replace("    </dependencies>", "{dependencies}</dependencies>");

    try {
      PomGenerator.generate("com.example:app:1.0.0", template, false, false, List.of());
      fail("Expected the legacy placeholder to fail");
    } catch (IllegalArgumentException e) {
      assertTrue(
          "Message should explain the migration: " + e.getMessage(),
          e.getMessage().contains("legacy"));
    }
  }

  @Test
  public void gradleMetadataAddsTheMarkerGradleLooksFor() throws Exception {
    String pom =
        PomGenerator.generate(
            "com.example:app:1.0.0", TEMPLATE, false, true, List.of());

    assertTrue(pom.contains("<!-- do_not_remove: published-with-gradle-metadata -->"));
    assertTrue(pom.contains("<modelVersion>4.0.0</modelVersion>"));
  }

  private static Model read(String pom) throws Exception {
    return new MavenXpp3Reader().read(new java.io.StringReader(pom));
  }
}
