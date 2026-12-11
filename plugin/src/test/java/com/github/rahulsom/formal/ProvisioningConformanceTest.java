package com.github.rahulsom.formal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        var exports = Path.of(System.getProperty("formal.tlaplus.exportDirectory"));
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
                assertFalse(Files.exists(launcher), "A partial launcher must remain private");
                try {
                    assertEquals(1, fixture.stagingFiles().size());
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                if (flag(state, "interrupted")) {
                    throw new UncheckedIOException(new InterruptedIOException("Interrupted during extraction"));
                }
            });
            var result = "success";
            try {
                assertEquals(launcher, fixture.provision("A", mirror, flag(state, "offline"), operations));
            } catch (Exception failure) {
                result = classify(failure);
            }
            assertEquals(state.get("result"), result, state::toString);
            assertEquals(flag(state, "cacheReady"), Files.isRegularFile(launcher));
            assertEquals(flag(state, "staged"), !fixture.stagingFiles().isEmpty());
            assertEquals(flag(state, "network"), fixture.requests.get() > 0);
            if (flag(state, "cacheHit")) assertEquals(0, extractions.get());
            if (result.equals("success")) {
                assertArrayEquals(fixture.contents("A"), Files.readAllBytes(launcher));
                if (File.separatorChar != '\\') assertTrue(Files.isExecutable(launcher));
            }
        }
    }

    private static String classify(Exception failure) {
        if (failure instanceof UncheckedIOException io && io.getCause() instanceof InterruptedIOException) {
            return "interrupted";
        }
        if (failure instanceof GradleException && failure.getMessage().contains("offline build")) return "offline";
        if (failure instanceof IOException && failure.getMessage().startsWith("SHA-256 mismatch")) return "checksum";
        assertTrue(failure instanceof IOException || failure instanceof GradleException, failure::toString);
        return "archive";
    }

    static boolean flag(Map<String, String> state, String name) {
        assertTrue(List.of("TRUE", "FALSE").contains(state.get(name)), () -> "Invalid boolean " + name + ": " + state);
        return state.get(name).equals("TRUE");
    }

    @Test
    void coversTheCompleteInputProductWithOnlyReachableCacheEntries() {
        var states = cases();
        assertEquals(80, states.size());
        assertEquals(
                80,
                states.stream()
                        .map(state -> INPUTS.stream().map(state::get).toList())
                        .distinct()
                        .count());
        assertTrue(states.stream()
                .allMatch(
                        state -> !flag(state, "cacheHit") || state.get("layout").equals("one")));
        assertEquals(
                19,
                states.stream()
                        .filter(state -> state.get("result").equals("success"))
                        .count());
    }
}
