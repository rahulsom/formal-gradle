package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.gradle.api.GradleException;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class VerificationFailureTest {
    @TempDir
    Path directory;

    @Test
    void isolatesTlcTemporaryFilesBetweenConsumerProjects() throws Exception {
        var temporaryDirectories = new HashSet<Path>();
        for (var consumer : List.of("first consumer", "second consumer")) {
            var task = task(Files.createDirectory(directory.resolve(consumer)));
            var source = task.getSourceDirectory().get().getAsFile().toPath();
            Files.writeString(source.resolve("A.cfg"), "pass");
            Files.writeString(source.resolve("A.tla"), "fixture");
            task.verify();
            var temporaryDirectory = Path.of(Files.readAllLines(report(task, "A.cfg")).stream()
                            .filter(line -> line.startsWith("TMPDIR="))
                            .findFirst()
                            .orElseThrow()
                            .substring("TMPDIR=".length()))
                    .toRealPath();
            assertThat(temporaryDirectory).isDirectory();
            assertThat(temporaryDirectory)
                    .isNotEqualTo(Path.of(System.getProperty("java.io.tmpdir")).toRealPath());
            temporaryDirectories.add(temporaryDirectory);
        }
        assertThat(temporaryDirectories).hasSize(2);
    }

    @ParameterizedTest
    @EnabledOnOs({OS.LINUX, OS.MAC})
    @ValueSource(booleans = {true, false})
    void rejectsSymlinkedReportRootsWithoutAnExportDirectory(boolean custom) throws Exception {
        var task = task();
        task.getExportStates().set(false);
        task.getExportDirectory().unset();
        if (custom) task.getCommandLine().set(List.of("custom-launcher"));
        var target = Files.createDirectory(directory.resolve("target"));
        var reports = Files.createSymbolicLink(directory.resolve("reports"), target);
        var marker = Files.writeString(target.resolve("previous.log"), "previous report");
        task.getReportDirectory().set(reports.toFile());
        assertThatThrownBy(task::verify)
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("reportDirectory")
                .hasMessageContaining("symbolic link");
        assertThat(Files.isSymbolicLink(reports)).isTrue();
        assertThat(Files.readString(marker)).isEqualTo("previous report");
    }

    @ParameterizedTest
    @EnabledOnOs({OS.LINUX, OS.MAC})
    @CsvSource({"exports,true", "reports,true", "exports,false", "reports,false"})
    void rejectsParentAliasesInsideTheOtherCleanupRoot(String linkedOutput, boolean exportStates) throws Exception {
        var task = task();
        task.getExportStates().set(exportStates);
        var container = Files.createDirectory(directory.resolve("container"));
        var target = Files.createDirectory(directory.resolve("target"));
        var alias = Files.createSymbolicLink(container.resolve("alias"), target);
        var indirect = Files.createSymbolicLink(directory.resolve("container-alias"), container);
        var output = indirect.resolve("alias/output");
        var containerMarker = Files.writeString(container.resolve("previous.log"), "previous report");
        var targetMarker = Files.writeString(target.resolve("previous.states.dump"), "previous exports");
        task.getExportDirectory().set((linkedOutput.equals("exports") ? output : container).toFile());
        task.getReportDirectory().set((linkedOutput.equals("reports") ? output : container).toFile());
        assertThatThrownBy(task::verify).isInstanceOf(GradleException.class).hasMessageContaining("must not overlap");
        assertThat(Files.isSymbolicLink(alias)).isTrue();
        assertThat(Files.readString(containerMarker)).isEqualTo("previous report");
        assertThat(Files.readString(targetMarker)).isEqualTo("previous exports");
    }

    @ParameterizedTest
    @EnabledOnOs({OS.LINUX, OS.MAC})
    @ValueSource(booleans = {true, false})
    void supportsSeparateOutputsUnderASymbolicLinkParent(boolean exportStates) throws Exception {
        var task = task();
        task.getExportStates().set(exportStates);
        var physical = Files.createDirectory(directory.resolve("physical"));
        var alias = Files.createSymbolicLink(directory.resolve("alias"), physical);
        var exports = alias.resolve("exports");
        task.getExportDirectory().set(exports.toFile());
        task.getReportDirectory().set(alias.resolve("reports").toFile());
        var source = task.getSourceDirectory().get().getAsFile().toPath();
        Files.writeString(source.resolve("A.cfg"), "pass");
        Files.writeString(source.resolve("A.tla"), "fixture");
        task.verify();
        assertThat(Files.isRegularFile(exports.resolve("A.states.dump"))).isEqualTo(exportStates);
        assertThat(Files.readString(report(task, "A.cfg"))).contains("fixture executed");
    }

    @ParameterizedTest
    @EnabledOnOs({OS.LINUX, OS.MAC})
    @CsvSource({
        "alias/cases,physical,false,true",
        "alias/cases,physical,true,true",
        "physical,alias/reports,true,true",
        "alias/cases,physical,false,false",
        "alias/cases,physical,true,false",
        "physical,alias/reports,true,false"
    })
    void rejectsSymlinkedOverlapBeforeDeletingFiles(
            String exportPath, String reportPath, boolean existingExports, boolean exportStates) throws Exception {
        var task = task();
        task.getExportStates().set(exportStates);
        var physical = Files.createDirectory(directory.resolve("physical"));
        Files.createSymbolicLink(directory.resolve("alias"), physical);
        var exports = directory.resolve(exportPath);
        var reports = Files.createDirectories(directory.resolve(reportPath));
        if (existingExports) Files.createDirectories(exports);
        var marker = Files.writeString(reports.resolve("previous.log"), "previous report");
        task.getExportDirectory().set(exports.toFile());
        task.getReportDirectory().set(reports.toFile());
        var source = task.getSourceDirectory().get().getAsFile().toPath();
        Files.writeString(source.resolve("A.cfg"), "pass");
        Files.writeString(source.resolve("A.tla"), "fixture");
        assertThatThrownBy(task::verify).isInstanceOf(GradleException.class).hasMessageContaining("must not overlap");
        assertThat(Files.readString(marker)).isEqualTo("previous report");
        assertThat(Files.isDirectory(exports)).isEqualTo(existingExports);
    }

    @ParameterizedTest
    @EnabledOnOs({OS.LINUX, OS.MAC})
    @CsvSource({"exports,true", "reports,true", "exports,false", "reports,false"})
    void rejectsSymbolicLinkOutputRootsBeforeDeletingFiles(String linkedOutput, boolean exportStates) throws Exception {
        var task = task();
        task.getExportStates().set(exportStates);
        var container = Files.createDirectory(directory.resolve("container"));
        var target = Files.createDirectory(directory.resolve("target"));
        var link = Files.createSymbolicLink(container.resolve("alias"), target);
        var containerMarker = Files.writeString(container.resolve("previous.log"), "previous report");
        var targetMarker = Files.writeString(target.resolve("previous.states.dump"), "previous exports");
        task.getExportDirectory().set((linkedOutput.equals("exports") ? link : container).toFile());
        task.getReportDirectory().set((linkedOutput.equals("reports") ? link : container).toFile());
        assertThatThrownBy(task::verify)
                .isInstanceOf(GradleException.class)
                .hasMessageContaining(linkedOutput.equals("exports") ? "exportDirectory" : "reportDirectory")
                .hasMessageContaining("symbolic link");
        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(Files.readString(containerMarker)).isEqualTo("previous report");
        assertThat(Files.readString(targetMarker)).isEqualTo("previous exports");
    }

    @ParameterizedTest
    @CsvSource({
        "exports,exports/reports,true",
        "reports/exports,reports,true",
        "shared,shared,true",
        "exports,exports/reports,false",
        "reports/exports,reports,false",
        "shared,shared,false"
    })
    void rejectsOverlappingReportsAndExportsBeforeDeletingFiles(
            String exportPath, String reportPath, boolean exportStates) throws Exception {
        var task = task();
        task.getExportStates().set(exportStates);
        var exports = Files.createDirectories(directory.resolve(exportPath));
        var reports = Files.createDirectories(directory.resolve(reportPath));
        task.getExportDirectory().set(exports.toFile());
        task.getReportDirectory().set(reports.toFile());
        var exportMarker = Files.writeString(exports.resolve("previous.states.dump"), "previous exports");
        var reportMarker = Files.writeString(reports.resolve("previous.log"), "previous report");
        var source = task.getSourceDirectory().get().getAsFile().toPath();
        Files.writeString(source.resolve("A.cfg"), "pass");
        Files.writeString(source.resolve("A.tla"), "fixture");
        assertThatThrownBy(task::verify).isInstanceOf(GradleException.class).hasMessageContaining("must not overlap");
        assertThat(Files.readString(exportMarker)).isEqualTo("previous exports");
        assertThat(Files.readString(reportMarker)).isEqualTo("previous report");
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "true,true"})
    void runsWithoutAnExportDirectoryWhenExportsAreNotManaged(boolean custom, boolean exportStates) throws Exception {
        var task = task();
        task.getExportDirectory().unset();
        task.getExportStates().set(exportStates);
        if (custom) {
            task.getCommandLine()
                    .set(List.of(
                            Path.of(
                                            System.getProperty("java.home"),
                                            "bin",
                                            File.separatorChar == '\\' ? "java.exe" : "java")
                                    .toString(),
                            "-jar",
                            directory.resolve("fixture.jar").toString()));
        }
        var source = task.getSourceDirectory().get().getAsFile().toPath();
        Files.writeString(source.resolve("A.cfg"), "pass");
        Files.writeString(source.resolve("A.tla"), "fixture");
        task.verify();
        assertThat(Files.readString(report(task, "A.cfg"))).contains("fixture executed");
        assertThat(task.getExportDirectory().isPresent()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"malformed", "fail", "invalidScenario"})
    void recordsSpecificationFailuresAndStillRunsLaterSpecifications(String failure) throws Exception {
        var task = task();
        var source = task.getSourceDirectory().get().getAsFile().toPath();
        var name = failure.equals("invalidScenario") ? "A.counterexample.cfg" : "A.cfg";
        Files.writeString(source.resolve(name), failure.equals("invalidScenario") ? "INVARIANTS One Two" : failure);
        Files.writeString(source.resolve(name.replace(".cfg", ".tla")), "fixture");
        Files.writeString(source.resolve("Z.cfg"), "pass");
        Files.writeString(source.resolve("Z.tla"), "fixture");
        var exports = task.getExportDirectory().get().getAsFile().toPath();
        Files.createDirectories(exports);
        Files.writeString(exports.resolve("stale.states.dump"), "old successful verification");
        var error = catchThrowable(task::verify);
        assertThat(error).isInstanceOf(GradleException.class);
        assertThat(error.getMessage()).as(error::getMessage).startsWith("1 specification(s) failed.");
        if (failure.equals("invalidScenario")) {
            assertThat(Files.readString(report(task, name))).contains("exactly one invariant");
        }
        assertThat(Files.readString(report(task, "Z.cfg"))).contains("fixture executed");
        assertThat(exports).doesNotExist();
    }

    @Test
    void startupFailuresAreCountedForEverySpecification() throws Exception {
        var task = task();
        task.getCommandLine().set(List.of(directory.resolve("missing-launcher").toString()));
        var source = task.getSourceDirectory().get().getAsFile().toPath();
        for (var name : List.of("A", "Z")) {
            Files.writeString(source.resolve(name + ".cfg"), "pass");
            Files.writeString(source.resolve(name + ".tla"), "fixture");
        }
        var error = catchThrowable(task::verify);
        assertThat(error).isInstanceOf(GradleException.class);
        assertThat(error.getMessage()).as(error::getMessage).startsWith("2 specification(s) failed.");
        for (var name : List.of("A", "Z"))
            assertThat(Files.readString(report(task, name + ".cfg"))).contains("missing-launcher");
    }

    @Test
    void reportWriteFailuresStopTheBatchAndDiscardExports() throws Exception {
        var task = task();
        var source = task.getSourceDirectory().get().getAsFile().toPath();
        Files.writeString(source.resolve("A.cfg"), "block-report");
        Files.writeString(source.resolve("A.tla"), "fixture");
        Files.writeString(source.resolve("Z.cfg"), "pass");
        Files.writeString(source.resolve("Z.tla"), "fixture");
        assertThatThrownBy(task::verify).isInstanceOf(IOException.class);
        assertThat(task.getExportDirectory().get().getAsFile().toPath()).doesNotExist();
        assertThat(Files.isRegularFile(report(task, "Z.cfg")))
                .as("Shared report I/O failures stop execution")
                .isFalse();
    }

    @Test
    @Timeout(25)
    void interruptionStopsTheBatchAndDiscardsExports() throws Exception {
        var task = task();
        var source = task.getSourceDirectory().get().getAsFile().toPath();
        for (var name : List.of("A", "Z")) {
            Files.writeString(source.resolve(name + ".cfg"), name.equals("A") ? "wait" : "pass");
            Files.writeString(source.resolve(name + ".tla"), "fixture");
        }
        var stopped = new CompletableFuture<Boolean>();
        var worker = new Thread(() -> {
            try {
                task.verify();
                stopped.completeExceptionally(new AssertionError("Interrupted task returned normally"));
            } catch (Exception failure) {
                stopped.complete(Thread.currentThread().isInterrupted());
            }
        });
        ProcessHandle child = null;
        try {
            worker.start();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            String pid = "";
            while (System.nanoTime() < deadline) {
                if (Files.isRegularFile(report(task, "A.cfg"))) {
                    pid = Files.readAllLines(report(task, "A.cfg")).stream()
                            .filter(line -> line.startsWith("PID="))
                            .findFirst()
                            .orElse("");
                }
                if (!pid.isEmpty()) break;
                Thread.sleep(10);
            }
            assertThat(pid).as("Verifier never became ready").startsWith("PID=");
            child = ProcessHandle.of(Long.parseLong(pid.substring(4))).orElseThrow();
            worker.interrupt();
            assertThat(stopped.get(5, TimeUnit.SECONDS))
                    .as("Task must preserve interruption")
                    .isTrue();
            child.onExit().get(5, TimeUnit.SECONDS);
            assertThat(report(task, "Z.cfg")).doesNotExist();
            assertThat(task.getExportDirectory().get().getAsFile().toPath()).doesNotExist();
        } finally {
            worker.interrupt();
            if (child != null && child.isAlive()) child.destroyForcibly();
            worker.join(5000);
            assertThat(worker.isAlive()).isFalse();
        }
    }

    private VerificationTask task() throws Exception {
        directory = directory.toRealPath();
        return task(directory);
    }

    private VerificationTask task(Path projectDirectory) throws Exception {
        var project = ProjectBuilder.builder()
                .withProjectDir(projectDirectory.toFile())
                .build();
        project.getPluginManager().apply(TlaPlusPlugin.class);
        var task = (VerificationTask) project.getTasks().getByName("tlc");
        Files.createDirectories(task.getSourceDirectory().get().getAsFile().toPath());
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, VerificationProcess.class.getName());
        var jar = projectDirectory.resolve("fixture.jar");
        var entry = VerificationProcess.class.getName().replace('.', '/') + ".class";
        try (var output = new JarOutputStream(Files.newOutputStream(jar), manifest);
                var input = VerificationProcess.class.getClassLoader().getResourceAsStream(entry)) {
            assertThat(input).isNotNull();
            output.putNextEntry(new JarEntry(entry));
            input.transferTo(output);
            output.closeEntry();
        }
        task.getToolFile().set(jar.toFile());
        task.getToolVersion().set("fixture");
        task.getToolSha256()
                .set(HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar))));
        task.getExportStates().set(true);
        return task;
    }

    private static Path report(VerificationTask task, String name) {
        return task.getReportDirectory().get().getAsFile().toPath().resolve(name + "/verification.log");
    }
}
