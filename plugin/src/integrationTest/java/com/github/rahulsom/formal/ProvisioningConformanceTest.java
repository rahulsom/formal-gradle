package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rahulsom.formal.support.TlcStates;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.gradle.api.GradleException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class ProvisioningConformanceTest {
    private static final List<String> INPUTS =
            List.of("cacheHit", "offline", "localMirror", "checksumMatches", "layout", "interrupted");

    @TempDir
    Path directory;

    static List<Map<String, String>> cases() {
        var exports = SelfVerification.exports();
        return TlcStates.read(
                        exports.resolve("Provisioning.states.dump"),
                        List.of("phase", "result", "cacheReady", "staged", "network"))
                .stream()
                .filter(state -> List.of("returned", "failed").contains(state.get("phase")))
                .toList();
    }

    static Stream<Map<String, String>> attempts() {
        return cases().stream();
    }

    @ParameterizedTest
    @MethodSource("attempts")
    void matchesLifecycleDecisionsAndFilesystemState(Map<String, String> state) throws Exception {
        try (var fixture = new ProvisioningFixture(directory)) {
            fixture.writeArchive("A", state.get("layout"));
            if (flag(state, "cacheHit")) fixture.provision("A", fixture.localMirror("A"), false, fixture.archives);
            fixture.checksum("A", flag(state, "checksumMatches"));
            var mirror = flag(state, "localMirror") ? fixture.localMirror("A") : fixture.remoteMirror("A");
            var launcher = fixture.launcher("A");
            var extractions = new AtomicInteger();
            var operations = fixture.checkpoint(() -> {
                extractions.incrementAndGet();
                assertThat(launcher)
                        .as("A partial launcher must remain private")
                        .doesNotExist();
                try {
                    assertThat(fixture.stagingFiles()).hasSize(1);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                if (flag(state, "interrupted")) {
                    throw new UncheckedIOException(new InterruptedIOException("Interrupted during extraction"));
                }
            });
            var result = "success";
            try {
                assertThat(fixture.provision("A", mirror, flag(state, "offline"), operations))
                        .isEqualTo(launcher);
            } catch (Exception failure) {
                result = classify(failure);
            }
            assertThat(result).as(state::toString).isEqualTo(state.get("result"));
            assertThat(Files.isRegularFile(launcher)).isEqualTo(flag(state, "cacheReady"));
            assertThat(!fixture.stagingFiles().isEmpty()).isEqualTo(flag(state, "staged"));
            assertThat(fixture.requests.get() > 0).isEqualTo(flag(state, "network"));
            if (flag(state, "cacheHit")) assertThat(extractions.get()).isEqualTo(0);
            if (result.equals("success")) {
                assertThat(Files.readAllBytes(launcher)).containsExactly(fixture.contents("A"));
                if (File.separatorChar != '\\') assertThat(launcher).isExecutable();
            }
        }
    }

    private static String classify(Exception failure) {
        if (failure instanceof UncheckedIOException io && io.getCause() instanceof InterruptedIOException) {
            return "interrupted";
        }
        if (failure instanceof GradleException && failure.getMessage().contains("offline build")) return "offline";
        if (failure instanceof IOException && failure.getMessage().startsWith("SHA-256 mismatch")) return "checksum";
        assertThat(failure instanceof IOException || failure instanceof GradleException)
                .as(failure::toString)
                .isTrue();
        return "archive";
    }

    static boolean flag(Map<String, String> state, String name) {
        assertThat(List.of("TRUE", "FALSE"))
                .as(() -> "Invalid boolean " + name + ": " + state)
                .contains(state.get(name));
        return state.get(name).equals("TRUE");
    }

    @Test
    void coversTheCompleteInputProductWithOnlyReachableCacheEntries() {
        var states = cases();
        assertThat(states).hasSize(80);
        assertThat(states.stream()
                        .map(state -> INPUTS.stream().map(state::get).toList())
                        .distinct()
                        .count())
                .isEqualTo(80);
        assertThat(states).allSatisfy(state -> {
            if (flag(state, "cacheHit")) assertThat(state).containsEntry("layout", "one");
        });
        assertThat(states.stream()
                        .filter(state -> state.get("result").equals("success"))
                        .count())
                .isEqualTo(19);
    }
}
