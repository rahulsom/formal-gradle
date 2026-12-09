package com.github.rahulsom.formal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.gradle.api.Project;
import org.gradle.api.artifacts.ExternalModuleDependency;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class VerificationPluginDefaultsTest {
    @TempDir
    Path projectDirectory;

    private Project project;

    @BeforeEach
    void createProject() throws IOException {
        projectDirectory = projectDirectory.toRealPath();
        project = ProjectBuilder.builder()
                .withProjectDir(projectDirectory.toFile())
                .build();
    }

    @ParameterizedTest
    @CsvSource({"allium, alliumCheck, *.allium", "tlaplus, tlc, *.cfg", "alloy, alloyCheck, *.als"})
    void installsConventionsAndWiresCheck(String language, String taskName, String pattern) {
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        var extension = (VerificationExtension) project.getExtensions().getByName(language);
        var task = (VerificationTask) project.getTasks().getByName(taskName);
        var check = project.getTasks().getByName("check");

        assertEquals(
                project.getLayout().getProjectDirectory().dir("src/main/" + language),
                extension.getSourceDirectory().get());
        assertEquals(List.of("**/" + pattern), extension.getIncludes().get());
        assertEquals(List.of(), extension.getCommandLine().get());
        assertEquals(
                project.getLayout()
                        .getBuildDirectory()
                        .dir("reports/" + language)
                        .get(),
                task.getReportDirectory().get());
        assertTrue(check.getTaskDependencies().getDependencies(check).contains(task));
        var distribution = project.getConfigurations().getByName(language + "Tool");
        assertTrue(distribution.isCanBeResolved());
        assertFalse(distribution.isCanBeConsumed());
        assertTrue(project.getRepositories().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
        "allium, true",
        "tlaplus, true",
        "alloy, true",
        "test-support, true",
        "allium, false",
        "tlaplus, false",
        "alloy, false",
        "test-support, false"
    })
    void addsSupportAtThePluginVersionRegardlessOfJavaPluginOrder(String language, boolean javaFirst) {
        project.setVersion("unrelated-consumer-version");
        if (javaFirst) {
            project.getPluginManager().apply("java");
        }
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        assertEquals(javaFirst, project.getPluginManager().hasPlugin("java"));
        if (language.equals("test-support")) {
            assertFalse(project.getConfigurations().getNames().stream().anyMatch(name -> name.endsWith("Tool")));
            assertTrue(project.getTasks().withType(VerificationTask.class).isEmpty());
        }
        project.getPluginManager().apply("java");
        var dependencies =
                project.getConfigurations().getByName("testImplementation").getAllDependencies();
        assertEquals(1, dependencies.size());
        var support = (ExternalModuleDependency) dependencies.iterator().next();
        assertEquals("io.github.rahulsom", support.getGroup());
        assertEquals("formal-verification-support", support.getName());
        assertEquals(
                System.getProperty("formalGradleVersion"),
                support.getVersionConstraint().getPreferredVersion());
        assertTrue(support.getVersionConstraint().getRequiredVersion().isEmpty());
    }

    @Test
    void installsSupportOnlyOnceWhenSeveralVerifierPluginsAreApplied() {
        for (var language : List.of("allium", "tlaplus", "alloy")) {
            project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        }
        project.getPluginManager().apply("java");
        assertEquals(
                1,
                project.getConfigurations()
                        .getByName("testImplementation")
                        .getAllDependencies()
                        .size());
    }

    @Test
    void filtersSourcesByLanguageAndByTheConfiguredPatterns() throws IOException {
        var directory = project.getLayout().getProjectDirectory().dir("models");
        var selected = write("models/selected/Included.als");
        write("models/selected/Ignored.als");
        write("models/selected/Readme.txt");
        write("models/other/Outside.als");

        var matching =
                VerifierSources.matching(directory, "**/*.als", List.of("selected/**"), List.of("**/Ignored.als"));

        assertEquals(Set.of(selected.toFile()), matching.getFiles());
    }

    @Test
    void onlyTlcConfigurationsWithASiblingModuleRequireTheJar() throws IOException {
        write("models/nested/Counter.cfg");
        write("models/Counter.tla");
        assertFalse(needsTlcJar());

        write("models/nested/Counter.tla");
        assertTrue(needsTlcJar());
    }

    private boolean needsTlcJar() {
        return project.getProviders()
                .of(VerifierSources.class, spec -> {
                    var parameters = spec.getParameters();
                    parameters
                            .getDirectory()
                            .set(project.getLayout().getProjectDirectory().dir("models"));
                    parameters.getFilePattern().set("**/*.cfg");
                    parameters.getIncludes().set(List.of("**"));
                    parameters.getExcludes().set(List.of());
                    parameters.getRequiresTlcModule().set(true);
                })
                .get();
    }

    private Path write(String path) throws IOException {
        Path file = projectDirectory.resolve(path);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, "fixture");
    }
}
