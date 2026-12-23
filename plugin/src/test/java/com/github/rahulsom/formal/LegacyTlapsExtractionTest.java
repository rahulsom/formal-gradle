package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LegacyTlapsExtractionTest {
    @TempDir
    Path directory;

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void extractsOnlyTheStandaloneProversWithoutRunningTheInstaller() throws Exception {
        var contents = Files.createDirectories(directory.resolve("contents"));
        var executable = contents.resolve("bin/tlapm");
        Files.createDirectories(executable.getParent());
        Files.writeString(executable, "proof manager");
        assertThat(executable.toFile().setExecutable(true)).isTrue();
        var library = Files.createDirectories(contents.resolve("lib/tlaps/bin"));
        Files.writeString(library.resolve("z3"), "backend");
        Files.writeString(library.getParent().resolve("TLAPS.tla"), "standard module");
        Files.createSymbolicLink(library.resolve("isabelle"), Path.of("/outside-installation"));
        var archive = directory.resolve("payload.tar.gz");
        var tar = new ProcessBuilder("tar", "-czf", archive.toString(), "-C", contents.toString(), "bin", "lib")
                .redirectErrorStream(true)
                .start();
        var output = new String(tar.getInputStream().readAllBytes());
        assertThat(tar.waitFor()).as(output).isZero();
        var payload = Files.readAllBytes(archive);
        var installer = directory.resolve("installer.bin");
        try (var out = Files.newOutputStream(installer)) {
            out.write(("not executable; tail -c " + payload.length + " ignored\n").getBytes());
            out.write(payload);
        }
        var task = ProjectBuilder.builder()
                .withProjectDir(directory.toFile())
                .build()
                .getTasks()
                .create("proofs", TlapsTask.class);
        var destination = directory.resolve("installation");
        LegacyTlaps.extract(installer, destination, task.getArchiveOperations(), task.getFileSystemOperations());
        assertThat(Files.readString(destination.resolve("bin/tlapm"))).isEqualTo("proof manager");
        assertThat(Files.isExecutable(destination.resolve("bin/tlapm"))).isTrue();
        assertThat(Files.readString(destination.resolve("lib/tlaps/TLAPS.tla"))).isEqualTo("standard module");
        assertThat(Files.readString(destination.resolve("lib/tlaps/bin/z3"))).isEqualTo("backend");
        assertThat(destination.resolve("lib/tlaps/bin/isabelle")).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(strings = {"not an installer", "tail -c 99999999", "tail -c 0", "tail -c 2 not-gzip"})
    void rejectsUnrecognizedOrTruncatedInstallerPayloads(String header) throws IOException {
        var installer = Files.writeString(directory.resolve("installer.bin"), header);
        var task = ProjectBuilder.builder()
                .withProjectDir(directory.toFile())
                .build()
                .getTasks()
                .create("proofs", TlapsTask.class);
        assertThatThrownBy(() -> LegacyTlaps.extract(
                        installer,
                        directory.resolve("installation"),
                        task.getArchiveOperations(),
                        task.getFileSystemOperations()))
                .isInstanceOf(IOException.class);
    }
}
