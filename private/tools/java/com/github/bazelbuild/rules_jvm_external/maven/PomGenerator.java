// Copyright 2026 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.github.bazelbuild.rules_jvm_external.maven;

import com.github.bazelbuild.rules_jvm_external.Coordinates;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.DependencyManagement;
import org.apache.maven.model.Exclusion;
import org.apache.maven.model.Model;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;
import org.apache.maven.model.io.xpp3.MavenXpp3Writer;
import org.codehaus.plexus.util.xml.pull.XmlPullParserException;

/**
 * Generates a {@code pom.xml} by merging coordinates and dependencies into a template using
 * Maven's own model reader and writer, so element order, escaping and formatting match what
 * Maven itself produces.
 *
 * <p>The template is a valid {@code pom.xml} skeleton: its coordinates are overwritten with the
 * published ones, and the computed dependencies are appended to any it already declares.
 * Substitution variables may be used anywhere in the template, and are checked before use: an
 * unknown variable, or one the coordinates don't set, is an error rather than a silent
 * substitution.
 *
 * <p>Usage: {@code PomGenerator <coordinates> <template> <output> <is-bom> <gradle-metadata>
 * [<dependency> <scope> <exclusions>]...}, where coordinates are in Gradle's external
 * dependency form, {@code group:artifact[:version[:classifier]][@packaging]} (as produced by
 * Starlark's {@code to_external_form} and parsed by {@link Coordinates#fromExternalForm}), each
 * dependency takes three arguments, and exclusions is a comma-separated list of
 * {@code group:artifact} pairs.
 */
public class PomGenerator {

  /** Gradle reads a module's .module file only if its POM has this comment. */
  private static final String GRADLE_METADATA_MARKER =
      "<!-- do_not_remove: published-with-gradle-metadata -->";

  private static final Pattern VARIABLE = Pattern.compile("(?<!\\$)\\{([A-Za-z][A-Za-z0-9]*)}");

  private static final List<String> VARIABLE_NAMES =
      List.of("groupId", "artifactId", "version", "type", "classifier");

  // Maven omits the scope of a compile dependency, and the classifier and type of a jar:
  // only differences from the defaults are written.
  private static final String DEFAULT_PACKAGING = "jar";
  private static final String DEFAULT_SCOPE = "compile";

  public static void main(String[] args) throws Exception {
    if (args.length < 5 || (args.length - 5) % 3 != 0) {
      throw new IllegalArgumentException(
          "Usage: PomGenerator <coordinates> <template> <output> <is-bom> <gradle-metadata>"
              + " [<dependency> <scope> <exclusions>]...");
    }

    List<Dependency> dependencies = new ArrayList<>();
    for (int i = 5; i < args.length; i += 3) {
      dependencies.add(dependency(args[i], args[i + 1], args[i + 2]));
    }

    String pom =
        generate(
            args[0],
            Files.readString(Path.of(args[1])),
            Boolean.parseBoolean(args[3]),
            Boolean.parseBoolean(args[4]),
            dependencies);
    Files.writeString(Path.of(args[2]), pom);
  }

  static String generate(
      String coordinates,
      String template,
      boolean isBom,
      boolean publishGradleMetadata,
      List<Dependency> dependencies)
      throws IOException {

    Coordinates own = Coordinates.fromExternalForm(coordinates);
    template = substituteVariables(template, own);

    Model model;
    try (Reader reader = new StringReader(template)) {
      model = new MavenXpp3Reader().read(reader);
    } catch (XmlPullParserException e) {
      throw new IllegalArgumentException("Unable to parse the pom template: " + e.getMessage(), e);
    }

    if (model.getModelVersion() == null || model.getModelVersion().isEmpty()) {
      model.setModelVersion("4.0.0");
    }
    model.setGroupId(own.getGroupId());
    model.setArtifactId(own.getArtifactId());
    if (!own.getVersion().isEmpty()) {
      model.setVersion(own.getVersion());
    }
    if (!DEFAULT_PACKAGING.equals(own.getExtension())) {
      model.setPackaging(own.getExtension());
    }

    if (!dependencies.isEmpty()) {
      // A BOM manages its dependencies' versions rather than declaring its own.
      List<Dependency> entries =
          isBom ? managedDependencies(model) : model.getDependencies();
      entries.addAll(dependencies);
    }

    StringWriter out = new StringWriter();
    new MavenXpp3Writer().write(out, model);
    String pom = out.toString();

    if (publishGradleMetadata) {
      int modelVersion = pom.indexOf("<modelVersion>");
      if (modelVersion < 0) {
        throw new IllegalStateException("The written pom has no <modelVersion> to mark.");
      }
      pom = pom.substring(0, modelVersion) + GRADLE_METADATA_MARKER + "\n  " + pom.substring(modelVersion);
    }

    return pom;
  }

  private static List<Dependency> managedDependencies(Model model) {
    DependencyManagement management = model.getDependencyManagement();
    if (management == null) {
      management = new DependencyManagement();
      model.setDependencyManagement(management);
    }
    return management.getDependencies();
  }

  private static String substituteVariables(String template, Coordinates own) {
    Map<String, String> values = new HashMap<>();
    values.put("groupId", own.getGroupId());
    values.put("artifactId", own.getArtifactId());
    values.put("version", own.getVersion());
    // Packaging always has a value, defaulting to Maven's implicit jar
    values.put("type", own.getExtension());
    if (!own.getClassifier().isEmpty()) {
      values.put("classifier", own.getClassifier());
    }

    Matcher matcher = VARIABLE.matcher(template);
    StringBuffer substituted = new StringBuffer();
    while (matcher.find()) {
      String name = matcher.group(1);
      String value = values.get(name);
      if (value == null) {
        throw new IllegalArgumentException(problem(name));
      }
      matcher.appendReplacement(substituted, Matcher.quoteReplacement(value));
    }
    matcher.appendTail(substituted);
    return substituted.toString();
  }

  private static String problem(String name) {
    if ("dependencies".equals(name) || "parent".equals(name)) {
      return String.format(
          "The pom template uses the legacy {%s} placeholder. Templates are now pom.xml"
              + " skeletons: the generator adds the dependencies, and a parent is declared"
              + " with normal <parent> elements.",
          name);
    }
    if (VARIABLE_NAMES.contains(name)) {
      return String.format(
          "The pom template uses {%s}, but the coordinates don't set it. Remove the placeholder,"
              + " or set it in the coordinates.",
          name);
    }
    return String.format(
        "Unknown pom template variable {%s}. Valid variables are: %s",
        name,
        String.join(", ", VARIABLE_NAMES));
  }

  /** A dependency whose coordinates are parsed by the {@link Coordinates} helper class. */
  static Dependency dependency(String coordinates, String scope, String exclusions) {
    Coordinates coords = Coordinates.fromExternalForm(coordinates);

    Dependency dependency = new Dependency();
    dependency.setGroupId(coords.getGroupId());
    dependency.setArtifactId(coords.getArtifactId());
    if (!coords.getVersion().isEmpty()) {
      dependency.setVersion(coords.getVersion());
    }
    if (!coords.getClassifier().isEmpty()) {
      dependency.setClassifier(coords.getClassifier());
    }
    if (!DEFAULT_PACKAGING.equals(coords.getExtension())) {
      dependency.setType(coords.getExtension());
    }
    if (scope != null && !scope.isEmpty() && !DEFAULT_SCOPE.equals(scope)) {
      dependency.setScope(scope);
    }

    if (exclusions != null && !exclusions.isEmpty()) {
      for (String pair : exclusions.split(",")) {
        Coordinates exclusion = Coordinates.fromExternalForm(pair);
        Exclusion ex = new Exclusion();
        ex.setGroupId(exclusion.getGroupId());
        ex.setArtifactId(exclusion.getArtifactId());
        dependency.addExclusion(ex);
      }
    }

    return dependency;
  }
}
