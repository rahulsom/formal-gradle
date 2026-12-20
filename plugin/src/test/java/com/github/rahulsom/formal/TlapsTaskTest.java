package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.gradle.api.GradleException;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TlapsTaskTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"src", "src/main/tlaplus", "src/main/tlaplus/reports"})
    void rejectsOverlappingSourceAndReportRootsBeforeCleaning(String reportPath) throws IOException {
        var project =
                ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var task = (TlapsTask) project.getTasks().getByName("tlaps");
        var source = Files.createDirectories(directory.resolve("src/main/tlaplus"));
        var proof = Files.writeString(source.resolve("Proof.tla"), "proof source");
        var reports = Files.createDirectories(directory.resolve(reportPath));
        var marker = Files.writeString(reports.resolve("previous.log"), "previous report");
        task.getSourceDirectory().set(source.toFile());
        task.getModules().setFrom(proof.toFile());
        task.getCommandLine().set(List.of("unused-launcher"));
        task.getReportDirectory().set(reports.toFile());
        assertThatThrownBy(task::prove).isInstanceOf(GradleException.class).hasMessageContaining("must not overlap");
        assertThat(Files.readString(proof)).isEqualTo("proof source");
        assertThat(Files.readString(marker)).isEqualTo("previous report");
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void rejectsSourceSymlinkInsideReportsBeforeCleaning() throws IOException {
        var project =
                ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var task = (TlapsTask) project.getTasks().getByName("tlaps");
        var external = Files.createDirectories(directory.resolve("external"));
        var proof = Files.writeString(external.resolve("Proof.tla"), "proof source");
        var reports = Files.createDirectories(directory.resolve("reports"));
        var source = Files.createSymbolicLink(reports.resolve("sources"), external);
        var marker = Files.writeString(reports.resolve("previous.log"), "previous report");
        task.getSourceDirectory().set(source.toFile());
        task.getModules().setFrom(source.resolve("Proof.tla").toFile());
        task.getCommandLine().set(List.of("unused-launcher"));
        task.getReportDirectory().set(reports.toFile());
        assertThatThrownBy(task::prove).isInstanceOf(GradleException.class).hasMessageContaining("must not overlap");
        assertThat(Files.isSymbolicLink(source)).isTrue();
        assertThat(Files.readString(proof)).isEqualTo("proof source");
        assertThat(Files.readString(marker)).isEqualTo("previous report");
    }

    @Test
    void watchesImportedHelpersWithoutSelectingThemAsProofTargets() throws IOException {
        var project =
                ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var task = (TlapsTask) project.getTasks().getByName("tlaps");
        var source = Files.createDirectories(directory.resolve("custom sources"));
        var proof = Files.writeString(source.resolve("Proof.tla"), "proof source");
        var helper = Files.writeString(source.resolve("Helper.tla"), "imported helper");
        task.getSourceDirectory().set(source.toFile());
        task.getModules().setFrom(proof.toFile());
        task.getCommandLine().set(List.of("unused-launcher"));
        assertThat(task.getModules().getFiles()).containsExactly(proof.toFile());
        assertThat(task.getInputs().getFiles().getFiles()).contains(proof.toFile(), helper.toFile());
    }

    @Test
    void rejectsModulesOutsideTheSourceRootBeforeCleaningReports() throws IOException {
        var project =
                ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var task = (TlapsTask) project.getTasks().getByName("tlaps");
        var source = Files.createDirectories(directory.resolve("src/main/tlaplus"));
        var outside = Files.writeString(directory.resolve("Outside.tla"), "---- MODULE Outside ----\n====\n");
        var reports = Files.createDirectories(directory.resolve("reports"));
        var marker = Files.writeString(reports.resolve("previous.log"), "previous report");
        task.getSourceDirectory().set(source.toFile());
        task.getModules().setFrom(outside.toFile());
        task.getCommandLine().set(List.of("unused-launcher"));
        task.getReportDirectory().set(reports.toFile());
        assertThatThrownBy(task::prove)
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("outside sourceDirectory");
        assertThat(Files.readString(marker)).isEqualTo("previous report");
    }
}
