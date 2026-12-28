package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import groovy.lang.Closure;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.plugins.JavaApplication;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.testfixtures.ProjectBuilder;
import org.gradle.testfixtures.internal.ProjectBuilderImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class OpenJmlPluginTest {
    @TempDir
    Path directory;

    private Project project;

    @BeforeEach
    void createProject() {
        project = ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
    }

    @AfterEach
    void closeProject() {
        ProjectBuilderImpl.stop(project);
    }

    @Test
    void integratesWithJavaAndApplicationWithoutAddingRepositories() throws IOException {
        project.getPluginManager().apply("io.github.rahulsom.formal.openjml");
        var extension = project.getExtensions().getByType(OpenJmlExtension.class);
        var source = directory.resolve("src/main/java/example/Counter.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "class Counter {}");
        var check = (OpenJmlTask) project.getTasks().getByName("openjmlCheck");
        var compile = (OpenJmlTask) project.getTasks().getByName("openjmlRacCompile");
        var run = (OpenJmlRunTask) project.getTasks().getByName("openjmlRacRun");
        assertThat(check.getSources().getFiles())
                .containsExactly(source.toRealPath().toFile());
        assertThat(check.getMode().get()).isEqualTo(OpenJmlTask.Mode.ESC);
        assertThat(compile.getMode().get()).isEqualTo(OpenJmlTask.Mode.RAC);
        assertThat(compile.getDestinationDirectory().get().getAsFile())
                .isEqualTo(directory.toRealPath().resolve("build/openjml/rac").toFile());
        var lifecycle = project.getTasks().getByName("check");
        assertThat(lifecycle.getTaskDependencies().getDependencies(lifecycle))
                .anyMatch(task -> task == check)
                .noneMatch(task -> task == compile || task == run);
        assertThat(run.getTaskDependencies().getDependencies(run)).anyMatch(task -> task == compile);
        assertThat(project.getRepositories()).isEmpty();
        assertThat(extension.getVersion().get()).isEqualTo("21.0.29");
        extension.getArguments().set(List.of("--progress"));
        assertThat(check.getArguments().get()).containsExactly("--progress");
        project.getPluginManager().apply("application");
        project.getExtensions().getByType(JavaApplication.class).getMainClass().set("example.Counter");
        assertThat(run.getMainClass().get()).isEqualTo("example.Counter");
    }

    @ParameterizedTest
    @CsvSource({
        "provision,runtimeOnly",
        "provision,processedResources",
        "provision,customClasspath",
        "provision,explicitResources",
        "rac,runtimeOnly",
        "rac,processedResources",
        "rac,customClasspath",
        "rac,explicitResources"
    })
    void cleanupPreservesRuntimeInputs(String cleanup, String input) throws IOException {
        project.getPluginManager().apply("io.github.rahulsom.formal.openjml");
        var protectedDirectory = Files.createDirectories(directory.resolve(input));
        var content = Files.writeString(protectedDirectory.resolve("content"), "preserved");
        if (input.equals("runtimeOnly")) {
            project.getDependencies().add("runtimeOnly", project.files(protectedDirectory));
        } else if (input.equals("customClasspath")) {
            ((OpenJmlRunTask) project.getTasks().getByName("openjmlRacRun"))
                    .getClasspath()
                    .from(protectedDirectory);
        } else if (input.equals("explicitResources")) {
            var run = (OpenJmlRunTask) project.getTasks().getByName("openjmlRacRun");
            run.getClasspath().setFrom(project.files());
            run.getResourceDirectories().from(protectedDirectory);
        } else {
            project.getExtensions()
                    .getByType(JavaPluginExtension.class)
                    .getSourceSets()
                    .getByName("main")
                    .getOutput()
                    .setResourcesDir(protectedDirectory.toFile());
        }
        var provision = (OpenJmlProvisionTask) project.getTasks().getByName("provisionOpenjml");
        if (cleanup.equals("provision")) provision.getInstallationDirectory().set(protectedDirectory.toFile());
        provision.getArchiveDirectory().set(directory.resolve("archives").toFile());
        provision.getOffline().set(true);
        var compile = (OpenJmlTask) project.getTasks().getByName("openjmlRacCompile");
        if (cleanup.equals("rac")) compile.getDestinationDirectory().set(protectedDirectory.toFile());
        assertThatThrownBy(() -> {
                    if (cleanup.equals("provision")) provision.provision();
                    else compile.verify();
                })
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("overlap");
        assertThat(Files.readString(content)).isEqualTo("preserved");
        assertThat(provision.getTaskDependencies().getDependencies(provision))
                .noneMatch(task -> task instanceof OpenJmlTask || task instanceof OpenJmlRunTask);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "runtimeOnly",
                "customClasspath",
                "customResources",
                "callableClasspath",
                "closureClasspath",
                "callableResources",
                "closureResources"
            })
    void missingRuntimeDependencyDoesNotPreventProvisioningInputValidation(String input) {
        project.getPluginManager().apply("io.github.rahulsom.formal.openjml");
        if (input.equals("runtimeOnly")) {
            project.getDependencies().add("runtimeOnly", "missing:runtime:0");
        } else {
            var dependencies = project.getConfigurations().create("customRuntime");
            project.getDependencies().add(dependencies.getName(), "missing:runtime:0");
            var run = (OpenJmlRunTask) project.getTasks().getByName("openjmlRacRun");
            var wrapped = switch (input) {
                case "callableClasspath", "callableResources" -> (Callable<Object>) () -> List.of(dependencies);
                case "closureClasspath", "closureResources" ->
                    new Closure<Object>(this) {
                        public Object doCall() {
                            return List.of(dependencies);
                        }
                    };
                default -> dependencies;
            };
            if (input.endsWith("Classpath")) run.getClasspath().from(wrapped);
            else run.getResourceDirectories().from(wrapped);
        }
        var provision = (OpenJmlProvisionTask) project.getTasks().getByName("provisionOpenjml");
        assertThat(provision.getProtectedRuntimePaths().get()).isNotEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        "destination,false", "destination,true", "report,false", "report,true",
        "escReport,false", "escReport,true", "runReport,false", "runReport,true"
    })
    void cleanupPreservesSharedArchives(String output, boolean ancestor) throws IOException {
        project.getPluginManager().apply("io.github.rahulsom.formal.openjml");
        var archives = Files.createDirectories(directory.resolve("shared/runtime-modules/archives"));
        var archive = Files.writeString(archives.resolve("verified.zip"), "verified archive");
        var provision = (OpenJmlProvisionTask) project.getTasks().getByName("provisionOpenjml");
        provision.getArchiveDirectory().set(archives.toFile());
        var cleanup = ancestor ? archives.getParent().getParent() : archives;
        if (output.equals("runReport")) {
            var run = (OpenJmlRunTask) project.getTasks().getByName("openjmlRacRun");
            run.getMainClass().set("Main");
            run.getReportDirectory().set(cleanup.toFile());
            assertThatThrownBy(run::run).isInstanceOf(GradleException.class).hasMessageContaining("overlap");
        } else {
            var compile = (OpenJmlTask)
                    project.getTasks().getByName(output.equals("escReport") ? "openjmlCheck" : "openjmlRacCompile");
            if (output.equals("destination")) compile.getDestinationDirectory().set(cleanup.toFile());
            else compile.getReportDirectory().set(cleanup.toFile());
            assertThatThrownBy(compile::verify)
                    .isInstanceOf(GradleException.class)
                    .hasMessageContaining("overlap");
        }
        assertThat(Files.readString(archive)).isEqualTo("verified archive");
    }

    @ParameterizedTest
    @ValueSource(strings = {"openjmlCheck", "openjmlRacCompile"})
    void provisioningDoesNotRequireOtherCompilerInputs(String requested) {
        project.getPluginManager().apply("io.github.rahulsom.formal.openjml");
        var other = (OpenJmlTask)
                project.getTasks().getByName(requested.equals("openjmlCheck") ? "openjmlRacCompile" : "openjmlCheck");
        var producer = project.getTasks().register("otherSources");
        other.getSources()
                .from(project.files(directory.resolve("other-sources")).builtBy(producer));
        var configuration = project.getConfigurations().create("otherClasspath");
        project.getDependencies().add(configuration.getName(), "missing:other:0");
        other.getClasspath().from(configuration);
        var provision = (OpenJmlProvisionTask) project.getTasks().getByName("provisionOpenjml");
        assertThat(provision.getTaskDependencies().getDependencies(provision))
                .noneMatch(task -> task == producer.get());
        assertThat(provision.getClasspath().getFiles()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void equivalentRacOutputIsNotAProtectedExternalInput(boolean provider, boolean existing) throws IOException {
        project.getPluginManager().apply("io.github.rahulsom.formal.openjml");
        var compile = (OpenJmlTask) project.getTasks().getByName("openjmlRacCompile");
        var run = (OpenJmlRunTask) project.getTasks().getByName("openjmlRacRun");
        if (existing) {
            var output = Files.createDirectories(
                    compile.getDestinationDirectory().get().getAsFile().toPath());
            Files.writeString(output.resolve(OpenJmlExecution.RAC_RECEIPT), "");
            Files.writeString(output.resolve("Application.class"), "instrumented classes");
        }
        if (provider) {
            run.getClasspath()
                    .from(project.provider(
                            () -> compile.getDestinationDirectory().get().getAsFile()));
        } else {
            run.getClasspath().from(directory.resolve("build/openjml/./rac"));
        }
        assertThatThrownBy(compile::verify)
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("launcher does not exist");
    }

    @ParameterizedTest
    @ValueSource(strings = {"openjmlCheck", "openjmlRacCompile"})
    void provisioningPreservesCompilerClasspath(String taskName) throws IOException {
        project.getPluginManager().apply("io.github.rahulsom.formal.openjml");
        var classes = Files.createDirectories(directory.resolve("dependencies"));
        var dependency = Files.writeString(classes.resolve("Dependency.class"), "dependency");
        var compiler = (OpenJmlTask) project.getTasks().getByName(taskName);
        compiler.getClasspath().setFrom(classes);
        var provision = (OpenJmlProvisionTask) project.getTasks().getByName("provisionOpenjml");
        provision.getInstallationDirectory().set(classes.toFile());
        provision.getArchiveDirectory().set(directory.resolve("archives").toFile());
        provision.getOffline().set(true);
        assertThatThrownBy(provision::provision)
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("overlap");
        assertThat(Files.readString(dependency)).isEqualTo("dependency");
    }

    @ParameterizedTest
    @ValueSource(strings = {"openjmlCheck", "openjmlRacCompile"})
    void rejectsOutputOverlappingSourcesBeforeDeletingAnything(String taskName) throws IOException {
        project.getPluginManager().apply("io.github.rahulsom.formal.openjml");
        var source = directory.resolve("src/main/java/Counter.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "class Counter {}");
        var task = (OpenJmlTask) project.getTasks().getByName(taskName);
        task.getReportDirectory().set(source.getParent().toFile());
        assertThatThrownBy(task::verify).isInstanceOf(GradleException.class).hasMessageContaining("overlap");
        assertThat(Files.readString(source)).isEqualTo("class Counter {}");
    }
}
