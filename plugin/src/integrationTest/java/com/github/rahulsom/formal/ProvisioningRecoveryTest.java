package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.gradle.api.GradleException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProvisioningRecoveryTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(
            strings = {
                "deleted",
                "empty",
                "truncated",
                "permissions",
                "receiptMissing",
                "receiptMalformed",
                "receiptBinary"
            })
    void repairsDamagedLaunchersFromAVerifiedFileMirror(String damage) throws Exception {
        try (var fixture = new ProvisioningFixture(directory)) {
            fixture.writeArchive("A", "one");
            var launcher = fixture.provision("A", fixture.localMirror("A"), false, fixture.archives);
            damage(launcher, damage);
            var mirror = damage.equals("permissions") ? fixture.remoteMirror("A") : fixture.localMirror("A");
            assertThat(fixture.provision("A", mirror, true, fixture.archives)).isEqualTo(launcher);
            assertThat(fixture.requests.get()).isEqualTo(0);
            assertThat(Files.readAllBytes(launcher)).containsExactly(fixture.contents("A"));
            if (File.separatorChar != '\\') assertThat(launcher).isExecutable();
            assertThat(fixture.stagingFiles()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"deleted", "empty", "truncated", "receiptMissing", "receiptMalformed", "receiptBinary"})
    void refusesDamagedCacheEntriesOfflineWithoutAFileMirror(String damage) throws Exception {
        try (var fixture = new ProvisioningFixture(directory)) {
            fixture.writeArchive("A", "one");
            var launcher = fixture.provision("A", fixture.localMirror("A"), false, fixture.archives);
            damage(launcher, damage);
            assertThatThrownBy(() -> fixture.provision("A", fixture.remoteMirror("A"), true, fixture.archives))
                    .isInstanceOf(GradleException.class);
            assertThat(fixture.requests.get()).isEqualTo(0);
        }
    }

    @Test
    void retriesAnInterruptedExtractionWithoutReusingPartialBytes() throws Exception {
        try (var fixture = new ProvisioningFixture(directory)) {
            fixture.writeArchive("A", "one");
            var interrupted = fixture.checkpoint(() -> {
                throw new UncheckedIOException(new InterruptedIOException("fixture interruption"));
            });
            assertThatThrownBy(() -> fixture.provision("A", fixture.localMirror("A"), false, interrupted))
                    .isInstanceOf(UncheckedIOException.class);
            assertThat(fixture.launcher("A")).doesNotExist();
            assertThat(fixture.stagingFiles()).isEmpty();
            var launcher = fixture.provision("A", fixture.localMirror("A"), true, fixture.archives);
            assertThat(Files.readAllBytes(launcher)).containsExactly(fixture.contents("A"));
        }
    }

    private static void damage(Path launcher, String damage) throws Exception {
        switch (damage) {
            case "deleted" -> Files.delete(launcher);
            case "empty" -> Files.write(launcher, new byte[0]);
            case "truncated" -> Files.writeString(launcher, "partial");
            case "receiptMissing" -> Files.delete(launcher.resolveSibling(launcher.getFileName() + ".sha256"));
            case "receiptMalformed" ->
                Files.writeString(launcher.resolveSibling(launcher.getFileName() + ".sha256"), "invalid");
            case "receiptBinary" ->
                Files.write(
                        launcher.resolveSibling(launcher.getFileName() + ".sha256"), new byte[] {(byte) 0xc3, 0x28});
            case "permissions" -> {
                if (File.separatorChar != '\\')
                    assertThat(launcher.toFile().setExecutable(false, false)).isTrue();
            }
            default -> throw new IllegalArgumentException(damage);
        }
    }
}
