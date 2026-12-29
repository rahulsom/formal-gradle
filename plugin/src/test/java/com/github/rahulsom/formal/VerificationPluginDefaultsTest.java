package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.File;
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

    @Test
    void installsLeanConventionsAndRunsLeanOnSelectedSources() throws IOException {
        write("src/main/lean/Passing.lean");

        project.getPluginManager().apply("io.github.rahulsom.formal.lean");

        var extension = (VerificationExtension) project.getExtensions().getByName("lean");
        var task = (VerificationTask) project.getTasks().getByName("leanCheck");
        var check = project.getTasks().getByName("check");

        assertThat(extension.getSourceDirectory().get())
                .isEqualTo(project.getLayout().getProjectDirectory().dir("src/main/lean"));
        assertThat(extension.getIncludes().get()).containsExactly("**/*.lean");
        assertThat(task.getSpecifications().getFiles())
                .extracting(File::getName)
                .containsExactly("Passing.lean");
        assertThat(task.getTool().get()).isEqualTo(VerificationTask.Tool.LEAN);
        assertThat(task.getJvmArguments().get()).containsExactly("-Xmx512m");
        var lean = (LeanExtension) extension;
        assertThat(lean.getVersion().get()).isEqualTo(LeanDistribution.VERSION);
        assertThat(lean.getDownloadBaseUrl().get()).isEqualTo(LeanDistribution.DEFAULT_DOWNLOAD_BASE_URL);
        assertThat(lean.distribution("4.36.0"))
                .isEqualTo(LeanDistribution.forHost().dependencyNotation("4.36.0"));
        assertThat(VerificationTask.verificationArguments(
                        VerificationTask.Tool.LEAN,
                        projectDirectory.resolve("src/main/lean/Passing.lean"),
                        projectDirectory.resolve("build/reports/lean/Passing.lean"),
                        false))
                .containsExactly(
                        projectDirectory.resolve("src/main/lean/Passing.lean").toString());
        assertThat(check.getTaskDependencies().getDependencies(check)).anyMatch(dependency -> dependency == task);
        var bindings = project.getTasks()
                .named("generateLeanBindings", StateBindingsTask.class)
                .get();
        assertThat(bindings.getFormat().get()).isEqualTo(StateBindings.Format.LEAN);
        assertThat(bindings.getBindingFiles().getFiles()).isEmpty();
        assertThat(bindings.getTaskDependencies().getDependencies(bindings)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        "allium, alliumCheck, *.allium",
        "tlaplus, tlc, *.cfg",
        "alloy, alloyCheck, *.als",
        "lean, leanCheck, *.lean"
    })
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
        if (!language.equals("allium") && !language.equals("lean")) {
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
        for (var language : List.of("allium", "tlaplus", "alloy", "lean")) {
            project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        }
        project.getPluginManager().apply("java");
        assertThat(project.getConfigurations().getByName("testImplementation").getAllDependencies())
                .hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"Analyse,analyse", "Plan,plan", "Parse,parse"})
    void registersIndependentOptInAlliumCommands(String suffix, String command) throws IOException {
        write("src/main/allium/Stock.allium");
        project.getPluginManager().apply("io.github.rahulsom.formal.allium");
        var extension = project.getExtensions().getByType(AlliumExtension.class);
        extension.getCommands().set(List.of("check", "analyse"));
        extension.getExportStates().set(true);
        var task = (VerificationTask) project.getTasks().getByName("allium" + suffix);
        var check = project.getTasks().getByName("check");
        assertThat(task.getAlliumCommands().get()).containsExactly(command);
        assertThat(task.getVerifyAlliumSnapshots().get()).isFalse();
        assertThat(task.getSpecifications().getFiles())
                .extracting(File::getName)
                .containsExactly("Stock.allium");
        assertThat(task.getExportStates().get()).isFalse();
        assertThat(task.getReportDirectory().get().getAsFile().toPath())
                .isEqualTo(projectDirectory.resolve("build/reports/allium" + suffix));
        assertThat(task.getExportDirectory().get().getAsFile().toPath())
                .isEqualTo(projectDirectory.resolve("build/formal/allium" + suffix));
        assertThat(check.getTaskDependencies().getDependencies(check)).noneMatch(dependency -> dependency == task);
    }

    @ParameterizedTest
    @CsvSource({"allium,Allium", "tlaplus,Tlc", "alloy,Alloy"})
    void derivesSchemaPackagesFromTheFinalGroupAndAllowsAnOverride(String language, String suffix) {
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        var extension = (VerificationExtension) project.getExtensions().getByName(language);
        var generation = (StateBindingsTask) project.getTasks().getByName("generate" + suffix + "Bindings");
        assertThat(generation.getBindingPackage().get()).isEqualTo("formal.generated." + language);
        project.setGroup("org.example");
        assertThat(generation.getBindingPackage().get()).isEqualTo("org.example");
        for (var group : List.of(
                "not-a-java.package",
                "org.example.record",
                "org.example.var",
                "org.example.yield",
                "org.example.sealed",
                "org.example.permits")) {
            project.setGroup(group);
            assertThat(generation.getBindingPackage().get())
                    .as("fallback for group %s", group)
                    .isEqualTo("formal.generated." + language);
        }
        extension.getBindingPackage().set("explicit.bindings");
        assertThat(generation.getBindingPackage().get()).isEqualTo("explicit.bindings");
    }

    @ParameterizedTest
    @CsvSource({
        "allium,allium,true", "tlaplus,cfg,true", "alloy,als,true",
        "allium,allium,false", "tlaplus,cfg,false", "alloy,als,false"
    })
    void exportsJavaBindingInputsByDefaultAndAllowsOptingOut(String language, String extension, boolean javaFirst)
            throws IOException {
        write("src/main/" + language + "/Stock." + extension);
        write("src/main/" + language + "/Stock.bindings");
        if (language.equals("tlaplus")) write("src/main/tlaplus/Stock.tla");
        if (!language.equals("tlaplus")) write("src/main/" + language + "/Stock.export");
        if (javaFirst) project.getPluginManager().apply("java");
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        project.getPluginManager().apply("java");
        var configuration = (VerificationExtension) project.getExtensions().getByName(language);
        var testing = project.getTasks().getByName("test");
        assertThat(testing.getTaskDependencies().getDependencies(testing))
                .anySatisfy(task ->
                        assertThat(task.getName()).isEqualTo(language.equals("tlaplus") ? "tlc" : language + "Check"));
        assertThat(configuration.getExportStates().get()).isTrue();
        configuration.getExportStates().set(false);
        assertThat(configuration.getExportStates().get()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"allium,alliumCheck,allium", "tlaplus,tlc,cfg", "alloy,alloyCheck,als"})
    void automaticExportsFollowThePrimaryTasksLauncherAndPreserveOverrides(
            String language, String taskName, String extension) throws IOException {
        write("src/main/" + language + "/Stock." + extension);
        write("src/main/" + language + "/Stock.bindings");
        if (language.equals("tlaplus")) write("src/main/tlaplus/Stock.tla");
        if (!language.equals("tlaplus")) write("src/main/" + language + "/Stock.export");
        project.getPluginManager().apply("java");
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        var configuration = (VerificationExtension) project.getExtensions().getByName(language);
        var verifier = (VerificationTask) project.getTasks().getByName(taskName);
        var testing = project.getTasks().getByName("test");

        verifier.getCommandLine().set(List.of("local-verifier"));
        assertThat(configuration.getExportStates().get()).isFalse();
        assertThat(verifier.getExportStates().get()).isFalse();
        assertThat(testing.getTaskDependencies().getDependencies(testing)).noneMatch(task -> task == verifier);

        configuration.getCommandLine().set(List.of("extension-verifier"));
        verifier.getCommandLine().set(List.of());
        assertThat(configuration.getExportStates().get()).isTrue();
        assertThat(verifier.getExportStates().get()).isTrue();
        assertThat(testing.getTaskDependencies().getDependencies(testing))
                .anySatisfy(task -> assertThat(task).isSameAs(verifier));

        configuration.getExportStates().set(false);
        assertThat(verifier.getExportStates().get()).isFalse();
        verifier.getCommandLine().set(List.of("local-verifier"));
        configuration.getExportStates().set(true);
        assertThat(verifier.getExportStates().get()).isTrue();
        verifier.getExportStates().set(false);
        assertThat(verifier.getExportStates().get()).isFalse();
        assertThat(testing.getTaskDependencies().getDependencies(testing)).noneMatch(task -> task == verifier);
        var arguments = ((org.gradle.api.tasks.testing.Test) testing)
                .getJvmArgumentProviders().stream()
                        .filter(ExportedStatesArguments.class::isInstance)
                        .map(ExportedStatesArguments.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertThat(arguments.asArguments()).isEmpty();

        if (configuration instanceof TlaPlusExtension tlaplus) {
            tlaplus.getExportCounterexamples().set(true);
            verifier.getExportCounterexamples().set(false);
            assertThat(testing.getTaskDependencies().getDependencies(testing)).noneMatch(task -> task == verifier);
            assertThat(arguments.asArguments()).isEmpty();
            tlaplus.getExportCounterexamples().set(false);
            verifier.getExportCounterexamples().set(true);
        } else {
            configuration.getExportStates().set(false);
            verifier.getExportStates().set(true);
        }
        verifier.getExportDirectory()
                .set(project.getLayout().getBuildDirectory().dir("task-exports"));
        assertThat(testing.getTaskDependencies().getDependencies(testing))
                .anySatisfy(task -> assertThat(task).isSameAs(verifier));
        assertThat(arguments.asArguments())
                .containsExactly(
                        "-Dformal." + language + ".exportDirectory=" + projectDirectory.resolve("build/task-exports"));
    }

    @ParameterizedTest
    @CsvSource({
        "allium,allium,no-schema", "tlaplus,cfg,no-schema", "alloy,als,no-schema",
        "allium,allium,no-java", "tlaplus,cfg,no-java", "alloy,als,no-java",
        "allium,allium,custom", "tlaplus,cfg,custom", "alloy,als,custom",
        "allium,allium,disabled", "tlaplus,cfg,disabled", "alloy,als,disabled"
    })
    void keepsUnconsumedAndCustomExportsOptIn(String language, String extension, String mode) throws IOException {
        write("src/main/" + language + "/Stock." + extension);
        if (!mode.equals("no-schema")) write("src/main/" + language + "/Stock.bindings");
        if (language.equals("tlaplus")) write("src/main/tlaplus/Stock.tla");
        if (!language.equals("tlaplus")) write("src/main/" + language + "/Stock.export");
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        if (!mode.equals("no-java")) project.getPluginManager().apply("java");
        var configuration = (VerificationExtension) project.getExtensions().getByName(language);
        if (mode.equals("custom")) configuration.getCommandLine().set(List.of("local-verifier"));
        if (mode.equals("disabled")) configuration.getGenerateBindings().set(false);
        assertThat(configuration.getExportStates().get()).isFalse();
    }

    @Test
    void doesNotAutomaticallyRequireMissingAlliumExportPlans() throws IOException {
        write("src/main/allium/Stock.allium");
        write("src/main/allium/Stock.bindings");
        write("src/main/allium/Stock.export");
        write("src/main/allium/Other.allium");
        project.getPluginManager().apply("java");
        project.getPluginManager().apply("io.github.rahulsom.formal.allium");
        var configuration = project.getExtensions().getByType(AlliumExtension.class);
        assertThat(configuration.getExportStates().get()).isFalse();
        configuration.getExportStates().set(true);
        assertThat(configuration.getExportStates().get()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({
        "tlaplus, https://github.com/tlaplus/tlaplus/releases/download",
        "allium, https://github.com/juxt/allium-tools/releases/download",
        "alloy, https://repo.maven.apache.org/maven2/",
        "lean, https://github.com/leanprover/lean4/releases/download"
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
    @CsvSource({"tlaplus", "allium", "alloy", "lean"})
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
    void leanMirrorAndVersionAreConfigurable() {
        project.getPluginManager().apply("io.github.rahulsom.formal.lean");
        var extension = project.getExtensions().getByType(LeanExtension.class);

        extension.repository("https://artifacts.example.com/lean");
        assertThat(extension.getDownloadBaseUrl().get()).isEqualTo("https://artifacts.example.com/lean");
        extension.getVersion().set("4.36.0");
        assertThat(extension.getVersion().get()).isEqualTo("4.36.0");

        var repository = project.getRepositories().getByName("leanReleases");
        assertThat(repository).isInstanceOf(org.gradle.api.artifacts.repositories.IvyArtifactRepository.class);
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
