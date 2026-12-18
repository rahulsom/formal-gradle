package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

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

        assertThat(extension.getSourceDirectory().get())
                .isEqualTo(project.getLayout().getProjectDirectory().dir("src/main/" + language));
        assertThat(extension.getIncludes().get()).isEqualTo(List.of("**/" + pattern));
        assertThat(extension.getCommandLine().get()).isEqualTo(List.of());
        assertThat(extension.getExcludes().get()).isEmpty();
        assertThat(extension.getJvmArguments().get()).containsExactly("-Xmx512m");
        assertThat(extension.getArguments().get())
                .isEqualTo(language.equals("tlaplus") ? TlcDistribution.ARGUMENTS : List.of());
        assertThat(extension.getExportStates().get()).isFalse();
        assertThat(extension.getGenerateBindings().get()).isTrue();
        assertThat(extension.getBindingPackage().isPresent()).isFalse();
        assertThat(extension.getRequireExpectations().get()).isFalse();
        assertThat(extension.getExportDirectory().get())
                .isEqualTo(project.getLayout()
                        .getBuildDirectory()
                        .dir("formal/" + language)
                        .get());
        assertThat(task.getToolDirectory().get())
                .isEqualTo(project.getLayout()
                        .getBuildDirectory()
                        .dir("tools/" + language)
                        .get());
        if (extension instanceof TlaPlusExtension tlaplus) {
            assertThat(tlaplus.getExportCounterexamples().get()).isFalse();
        }
        if (extension instanceof AlliumExtension allium) {
            assertThat(allium.getCommands().get()).containsExactly("check");
            assertThat(allium.getDownloadBaseUrl().get()).isEqualTo(AlliumDistribution.DEFAULT_DOWNLOAD_BASE_URL);
        }

        assertThat(task.getReportDirectory().get())
                .isEqualTo(project.getLayout()
                        .getBuildDirectory()
                        .dir("reports/" + language)
                        .get());
        assertThat(check.getTaskDependencies().getDependencies(check))
                .anySatisfy(dependency -> assertThat(dependency).isSameAs(task));
        var distribution = project.getConfigurations().getByName(language + "Tool");
        assertThat(distribution.isCanBeResolved()).isTrue();
        assertThat(distribution.isCanBeConsumed()).isFalse();
        assertThat(project.getRepositories()).isEmpty();
        assertThat(distribution
                        .getAttributes()
                        .getAttribute(Category.CATEGORY_ATTRIBUTE)
                        .getName())
                .isEqualTo(Category.LIBRARY);
        assertThat(distribution
                        .getAttributes()
                        .getAttribute(Usage.USAGE_ATTRIBUTE)
                        .getName())
                .isEqualTo(Usage.JAVA_RUNTIME);
        if (!language.equals("allium")) {
            assertThat(distribution
                            .getAttributes()
                            .getAttribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE)
                            .getName())
                    .isEqualTo(LibraryElements.JAR);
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
        assertThat(project.getPluginManager().hasPlugin("java")).isEqualTo(javaFirst);
        project.getPluginManager().apply("java");
        var dependencies =
                project.getConfigurations().getByName("testImplementation").getAllDependencies();
        assertThat(dependencies).hasSize(1);
        var support = (ExternalModuleDependency) dependencies.iterator().next();
        assertThat(support.getGroup()).isEqualTo("io.github.rahulsom");
        assertThat(support.getName()).isEqualTo("formal-verification-support");
        assertThat(support.getVersionConstraint().getPreferredVersion())
                .isEqualTo(System.getProperty("formalGradleVersion"));
        assertThat(support.getVersionConstraint().getRequiredVersion()).isEmpty();
    }

    @Test
    void installsSupportOnlyOnceWhenSeveralVerifierPluginsAreApplied() {
        for (var language : List.of("allium", "tlaplus", "alloy")) {
            project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        }
        project.getPluginManager().apply("java");
        assertThat(project.getConfigurations().getByName("testImplementation").getAllDependencies())
                .hasSize(1);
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
        assertThat(actual.toString()).isEqualTo(upstream);
    }

    @ParameterizedTest
    @CsvSource({"tlaplus", "allium", "alloy"})
    void rejectsHttpMirrorsBeforeRegisteringARepository(String language) {
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        var extension = (VerificationExtension) project.getExtensions().getByName(language);
        var error = catchThrowable(() -> extension.repository("http://artifacts.example.com/releases"));
        assertThat(error).isInstanceOf(GradleException.class);
        assertThat(error.getMessage()).contains("HTTPS or file");
        assertThat(project.getRepositories()).isEmpty();
    }

    @Test
    void alliumMirrorAlsoProvidesChecksumsAndAllowsAnOverride() {
        project.getPluginManager().apply("io.github.rahulsom.formal.allium");
        var extension = project.getExtensions().getByType(AlliumExtension.class);
        extension.repository("https://artifacts.example.com/allium");
        assertThat(extension.getDownloadBaseUrl().get()).isEqualTo("https://artifacts.example.com/allium");
        extension.getDownloadBaseUrl().set("https://checksums.example.com/allium");
        assertThat(extension.getDownloadBaseUrl().get()).isEqualTo("https://checksums.example.com/allium");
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

        assertThat(matching.getFiles()).isEqualTo(Set.of(selected.toFile()));
    }

    @Test
    void onlyTlcConfigurationsWithASiblingModuleRequireTheJar() throws IOException {
        write("models/nested/Counter.cfg");
        write("models/Counter.tla");
        assertThat(needsTlcJar()).isFalse();

        write("models/nested/Counter.tla");
        assertThat(needsTlcJar()).isTrue();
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
