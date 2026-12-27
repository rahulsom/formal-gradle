package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.gradle.api.GradleException;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class TlaToolTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({"quint,Counter.qnt", "apalache,Counter.tla"})
    void selectsIndependentSourcesAndOptsIntoCheck(String name, String filename) throws IOException {
        var project =
                ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var extension = project.getExtensions().getByType(TlaPlusExtension.class);
        var task = (TlaToolTask) project.getTasks().getByName(name);
        var source = Files.createDirectories(directory.resolve("src/main/tlaplus/nested"));
        var selected = Files.writeString(source.resolve(filename), "source");
        var helper = Files.writeString(source.resolve("Helper." + (name.equals("quint") ? "qnt" : "tla")), "helper");
        var excludes = name.equals("quint") ? extension.getQuintExcludes() : extension.getApalacheExcludes();
        excludes.set(List.of("**/Helper.*"));
        assertThat(task.getModules().getFiles())
                .containsExactly(selected.toRealPath().toFile());
        assertThat(task.getSourceFiles().getFiles())
                .contains(helper.toRealPath().toFile());
        var check = project.getTasks().getByName("check");
        assertThat(check.getTaskDependencies().getDependencies(check)).noneMatch(dependency -> dependency == task);
        (name.equals("quint") ? extension.getQuintEnabled() : extension.getApalacheEnabled()).set(true);
        assertThat(check.getTaskDependencies().getDependencies(check)).anyMatch(dependency -> dependency == task);
        assertThat(project.getRepositories()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"quint", "apalache"})
    void protectsSourcesBeforeCleaningReports(String name) throws IOException {
        var project =
                ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var task = (TlaToolTask) project.getTasks().getByName(name);
        var source = Files.createDirectories(directory.resolve("src/main/tlaplus"));
        var model = Files.writeString(source.resolve("Counter." + (name.equals("quint") ? "qnt" : "tla")), "source");
        task.getCommandLine().set(List.of("unused"));
        task.getReportDirectory().set(source.toFile());
        assertThatThrownBy(task::verify).isInstanceOf(GradleException.class).hasMessageContaining("must not overlap");
        assertThat(Files.readString(model)).isEqualTo("source");
    }

    @ParameterizedTest
    @CsvSource({
        "Linux,amd64,linux-amd64",
        "Linux,aarch64,linux-arm64",
        "Mac OS X,aarch64,macos-arm64",
        "Mac OS X,x86_64,macos-amd64",
        "Windows 11,amd64,pc-amd64"
    })
    void selectsQuintPlatform(String os, String arch, String classifier) {
        var distribution = TlaToolDistribution.quint(os, arch);
        assertThat(distribution.classifier()).isEqualTo(classifier);
        assertThat(distribution.dependencyNotation("0.35.1")).contains(":quint:0.35.1:" + classifier);
    }

    @ParameterizedTest
    @ValueSource(strings = {"../escape", "v1/other", ""})
    void rejectsInvalidVersions(String version) {
        assertThatThrownBy(() -> TlaToolDistribution.apalache().dependencyNotation(version))
                .isInstanceOf(GradleException.class);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "http://example.com/releases",
                "https://user:secret@example.com/releases",
                "https://example.com/releases?token=value",
                "https://example.com/releases#fragment",
                "relative/path"
            })
    void rejectsUnsafeRepositoryUrls(String url) {
        assertThatThrownBy(() -> TlaToolDistribution.repositoryUri(url))
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("HTTPS or file");
    }

    @ParameterizedTest
    @ValueSource(strings = {"quint", "apalache"})
    void rejectsOutsideModulesBeforeReplacingReports(String name) throws IOException {
        var project =
                ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var task = (TlaToolTask) project.getTasks().getByName(name);
        Files.createDirectories(directory.resolve("src/main/tlaplus"));
        var outside = Files.writeString(directory.resolve("Outside.tla"), "source");
        var reports = Files.createDirectories(directory.resolve("build/reports/" + name));
        var marker = Files.writeString(reports.resolve("previous.log"), "previous");
        task.getModules().setFrom(outside.toFile());
        task.getCommandLine().set(List.of("unused"));
        assertThatThrownBy(task::verify)
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("outside sourceDirectory");
        assertThat(Files.readString(marker)).isEqualTo("previous");
    }

    @ParameterizedTest
    @ValueSource(strings = {"quint", "apalache"})
    void protectsSourcesFromManagedToolExtraction(String name) throws IOException {
        var project =
                ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var task = (TlaToolTask) project.getTasks().getByName(name);
        var source = Files.createDirectories(directory.resolve("src/main/tlaplus"));
        var model = Files.writeString(source.resolve("Counter.tla"), "source");
        task.getModules().setFrom(model.toFile());
        task.getToolDirectory().set(source.toFile());
        assertThatThrownBy(task::verify).isInstanceOf(GradleException.class).hasMessageContaining("must not overlap");
        assertThat(Files.readString(model)).isEqualTo("source");
    }

    @ParameterizedTest
    @ValueSource(strings = {"quint", "apalache"})
    void mirrorRegistrationAlsoConfiguresChecksumLookup(String name) {
        var project =
                ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var extension = project.getExtensions().getByType(TlaPlusExtension.class);
        var url = "https://artifacts.example/" + name;
        if (name.equals("quint")) extension.quintRepository(url);
        else extension.apalacheRepository(url);
        var task = (TlaToolTask) project.getTasks().getByName(name);
        assertThat(task.getDownloadBaseUrl().get()).isEqualTo(url);
        assertThat(task.getToolSha256().isPresent()).isFalse();
        assertThat(project.getRepositories().getByName(name + "Releases")).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"quint", "apalache"})
    void localLaunchersBypassJavaToolchainResolution(String name) {
        var project =
                ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var extension = project.getExtensions().getByType(TlaPlusExtension.class);
        extension.getApalacheJavaLauncher().set(project.getProviders().provider(() -> {
            throw new AssertionError("Local launchers must not resolve a Java toolchain");
        }));
        var task = (TlaToolTask) project.getTasks().getByName(name);
        task.getCommandLine().set(List.of("local-verifier"));
        assertThat(task.getJavaLauncher().isPresent()).isFalse();
        assertThat(task.getToolFile().isPresent()).isFalse();
    }
}
