package com.github.rahulsom.formal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.artifacts.ExternalModuleDependency;
import org.gradle.api.artifacts.repositories.IvyArtifactRepository;
import org.gradle.api.artifacts.repositories.MavenArtifactRepository;
import org.gradle.api.attributes.Category;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.attributes.Usage;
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
        assertEquals(
                Category.LIBRARY,
                distribution
                        .getAttributes()
                        .getAttribute(Category.CATEGORY_ATTRIBUTE)
                        .getName());
        assertEquals(
                Usage.JAVA_RUNTIME,
                distribution.getAttributes().getAttribute(Usage.USAGE_ATTRIBUTE).getName());
        if (!language.equals("allium")) {
            assertEquals(
                    LibraryElements.JAR,
                    distribution
                            .getAttributes()
                            .getAttribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE)
                            .getName());
        }
    }

    @ParameterizedTest
    @CsvSource({"allium, true", "tlaplus, true", "alloy, true", "allium, false", "tlaplus, false", "alloy, false"})
    void addsSupportAtThePluginVersionRegardlessOfJavaPluginOrder(String language, boolean javaFirst) {
        project.setVersion("unrelated-consumer-version");
        if (javaFirst) {
            project.getPluginManager().apply("java");
        }
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        assertEquals(javaFirst, project.getPluginManager().hasPlugin("java"));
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

    @ParameterizedTest
    @CsvSource({
        "tlaplus, https://github.com/tlaplus/tlaplus/releases/download",
        "allium, https://github.com/juxt/allium-tools/releases/download",
        "alloy, https://repo.maven.apache.org/maven2/"
    })
    void configuresUpstreamOrMirrorRepositoriesOnlyWhenRequested(String language, String upstream) {
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        var extension = (VerificationExtension) project.getExtensions().getByName(language);
        extension.repository();
        var repository = project.getRepositories().getByName(language + "Releases");
        var actual = repository instanceof IvyArtifactRepository ivy
                ? ivy.getUrl()
                : ((MavenArtifactRepository) repository).getUrl();
        assertEquals(upstream, actual.toString());
    }

    @ParameterizedTest
    @CsvSource({"tlaplus", "allium", "alloy"})
    void rejectsHttpMirrorsBeforeRegisteringARepository(String language) {
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        var extension = (VerificationExtension) project.getExtensions().getByName(language);
        var error = assertThrows(
                GradleException.class, () -> extension.repository("http://artifacts.example.com/releases"));
        assertTrue(error.getMessage().contains("HTTPS or file"));
        assertTrue(project.getRepositories().isEmpty());
    }

    @Test
    void alliumMirrorAlsoProvidesChecksumsAndAllowsAnOverride() {
        project.getPluginManager().apply("io.github.rahulsom.formal.allium");
        var extension = project.getExtensions().getByType(AlliumExtension.class);
        extension.repository("https://artifacts.example.com/allium");
        assertEquals(
                "https://artifacts.example.com/allium",
                extension.getDownloadBaseUrl().get());
        extension.getDownloadBaseUrl().set("https://checksums.example.com/allium");
        assertEquals(
                "https://checksums.example.com/allium",
                extension.getDownloadBaseUrl().get());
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
