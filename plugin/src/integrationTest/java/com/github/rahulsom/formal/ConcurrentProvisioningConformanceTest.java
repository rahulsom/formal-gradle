package com.github.rahulsom.formal;

import static com.github.rahulsom.formal.ProvisioningConformanceTest.flag;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.rahulsom.formal.support.TlcStates;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class ConcurrentProvisioningConformanceTest {
    private static final Set<String> TERMINAL = Set.of("returned", "interrupted", "crashed");
    private static final List<Map<String, String>> STATES = readStates();

    @TempDir
    Path directory;

    private static List<Map<String, String>> readStates() {
        var exports = SelfVerification.exports();
        return TlcStates.read(
                exports.resolve("ConcurrentProvisioning.states.dump"),
                List.of("sameArchive", "phase1", "phase2", "temp1", "temp2", "cacheA", "cacheB", "schedule"));
    }

    static Stream<Map<String, String>> schedules() {
        return STATES.stream().filter(ConcurrentProvisioningConformanceTest::terminal);
    }

    private static boolean terminal(Map<String, String> state) {
        return TERMINAL.contains(state.get("phase1")) && TERMINAL.contains(state.get("phase2"));
    }

    private static Map<List<String>, Map<String, String>> snapshots(boolean sameArchive) {
        return STATES.stream()
                .filter(state -> flag(state, "sameArchive") == sameArchive)
                .collect(Collectors.toMap(state -> TlcStates.stringTuple(state.get("schedule")), state -> state));
    }

    @ParameterizedTest
    @MethodSource("schedules")
    void replaysEveryModelScheduleAndChecksEachFilesystemSnapshot(Map<String, String> terminal) throws Exception {
        var sameArchive = flag(terminal, "sameArchive");
        var snapshots = snapshots(sameArchive);
        var schedule = TlcStates.stringTuple(terminal.get("schedule"));
        try (var fixture = new ProvisioningFixture(directory)) {
            fixture.writeArchive("A", "one");
            fixture.writeArchive("B", "one");
            try (var first = new Attempt(fixture, "A");
                    var second = new Attempt(fixture, sameArchive ? "A" : "B")) {
                assertSnapshot(fixture, snapshots.get(List.of()));
                for (var step = 0; step < schedule.size(); step++) {
                    var token = schedule.get(step);
                    var attempt = token.endsWith("1") ? first : second;
                    var state = snapshots.get(schedule.subList(0, step + 1));
                    if (token.startsWith("start")) {
                        attempt.start(state.get("phase" + token.charAt(token.length() - 1))
                                .equals("staging"));
                    } else if (token.startsWith("commit")) {
                        attempt.commit();
                    } else {
                        attempt.interrupt();
                        if (token.startsWith("crash")) {
                            // A killed JVM cannot run finally; reconstruct its partially written private file.
                            var orphan = Files.createTempFile(
                                    fixture.launcher(attempt.key).getParent(), "launcher-orphan-", ".tmp");
                            Files.write(orphan, new byte[] {1, 2, 3});
                        }
                    }
                    assertSnapshot(fixture, state);
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void alsoAllowsPublishersToRunAtTheSameTime(boolean sameArchive) throws Exception {
        for (var attempt = 0; attempt < 10; attempt++) {
            verifySimultaneousPublishers(sameArchive, Files.createDirectory(directory.resolve("attempt-" + attempt)));
        }
    }

    private static void verifySimultaneousPublishers(boolean sameArchive, Path directory) throws Exception {
        try (var fixture = new ProvisioningFixture(directory)) {
            fixture.writeArchive("A", "one");
            fixture.writeArchive("B", "one");
            try (var first = new Attempt(fixture, "A");
                    var second = new Attempt(fixture, sameArchive ? "A" : "B")) {
                first.start(true);
                second.start(true);
                first.resume.countDown();
                second.resume.countDown();
                first.commit();
                second.commit();
                assertSnapshot(fixture, snapshots(sameArchive).get(List.of("start1", "start2", "commit1", "commit2")));
            }
        }
    }

    @Test
    void doesNotMistakeAnOccupiedDirectoryForACompletedLauncher() throws Exception {
        try (var fixture = new ProvisioningFixture(directory)) {
            fixture.writeArchive("A", "one");
            try (var attempt = new Attempt(fixture, "A")) {
                attempt.start(true);
                Files.createDirectory(fixture.launcher("A"));
                var failure = catchThrowable(attempt::commit);
                assertThat(failure).isInstanceOf(ExecutionException.class);
                assertThat(failure.getCause() instanceof IOException)
                        .as(failure::toString)
                        .isTrue();
                assertThat(fixture.stagingFiles()).isEmpty();
                assertThat(Files.isRegularFile(fixture.launcher("A"))).isFalse();
            }
        }
    }

    private static void assertSnapshot(ProvisioningFixture fixture, Map<String, String> state) throws Exception {
        assertThat(state).isNotNull();
        for (var key : List.of("A", "B")) {
            var launcher = fixture.launcher(key);
            assertThat(Files.isRegularFile(launcher)).as(state::toString).isEqualTo(flag(state, "cache" + key));
            if (Files.isRegularFile(launcher))
                assertThat(Files.readAllBytes(launcher)).containsExactly(fixture.contents(key));
        }
        assertThat(fixture.stagingFiles())
                .as(state::toString)
                .hasSize((flag(state, "temp1") ? 1 : 0) + (flag(state, "temp2") ? 1 : 0));
    }

    @Test
    void coversBothArchiveIdentitiesAllSchedulesAndEveryTerminalOutcome() {
        var finalStates = schedules().toList();
        assertThat(finalStates).hasSize(104);
        assertThat(finalStates.stream()
                        .map(state -> List.of(state.get("sameArchive"), state.get("schedule")))
                        .distinct()
                        .count())
                .isEqualTo(104);
        assertThat(finalStates.stream().map(state -> state.get("sameArchive")).collect(Collectors.toSet()))
                .isEqualTo(Set.of("TRUE", "FALSE"));
        for (var actor : List.of("phase1", "phase2")) {
            assertThat(finalStates.stream().map(state -> state.get(actor)).collect(Collectors.toSet()))
                    .isEqualTo(TERMINAL);
        }
    }

    private static final class Attempt implements AutoCloseable {
        private final String key;
        private final CompletableFuture<Void> entered = new CompletableFuture<>();
        private final CountDownLatch resume = new CountDownLatch(1);
        private final CompletableFuture<Path> result = new CompletableFuture<>();
        private final Thread thread;
        private final Path expected;

        private Attempt(ProvisioningFixture fixture, String key) throws Exception {
            this.key = key;
            expected = fixture.launcher(key);
            var operations = fixture.checkpoint(() -> {
                entered.complete(null);
                try {
                    if (!resume.await(10, TimeUnit.SECONDS))
                        throw new IllegalStateException("Checkpoint was not released");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    var failure = new InterruptedIOException("Provisioning interrupted at extraction");
                    failure.initCause(e);
                    throw new UncheckedIOException(failure);
                }
            });
            thread = new Thread(
                    () -> {
                        try {
                            result.complete(fixture.provision(key, fixture.localMirror(key), false, operations));
                        } catch (Throwable failure) {
                            result.completeExceptionally(failure);
                        }
                    },
                    "provision-" + key);
        }

        private void start(boolean extracts) throws Exception {
            thread.start();
            if (extracts) {
                CompletableFuture.anyOf(entered, result).get(10, TimeUnit.SECONDS);
                assertThat(entered.isDone())
                        .as("Provisioning did not reach extraction")
                        .isTrue();
            } else {
                assertThat(result.get(10, TimeUnit.SECONDS)).isEqualTo(expected);
                assertThat(entered.isDone())
                        .as("A cache hit must not extract the archive")
                        .isFalse();
            }
        }

        private void commit() throws Exception {
            resume.countDown();
            assertThat(result.get(10, TimeUnit.SECONDS)).isEqualTo(expected);
        }

        private void interrupt() throws Exception {
            thread.interrupt();
            try {
                result.get(10, TimeUnit.SECONDS);
                throw new AssertionError("Interrupted provisioning returned a launcher");
            } catch (ExecutionException failure) {
                var cause = failure.getCause();
                while (cause != null && !(cause instanceof InterruptedIOException)) cause = cause.getCause();
                assertThat(cause).as(failure::toString).isNotNull();
            }
        }

        @Override
        public void close() throws InterruptedException {
            resume.countDown();
            if (thread.isAlive()) thread.interrupt();
            thread.join(10_000);
            assertThat(thread.isAlive()).as("Provisioning thread did not stop").isFalse();
        }
    }
}
