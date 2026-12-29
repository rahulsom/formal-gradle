package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.logging.Logging;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class DistributionConformanceTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @EnumSource(Tool.class)
    void checksTheApplicableOfflineLocalArchiveCasesAndRepairsDamage(Tool tool) throws Exception {
        tool.assumeSupported();
        var decisions = SelfVerification.states(
                        "Provisioning",
                        "cacheHit",
                        "offline",
                        "localMirror",
                        "checksumMatches",
                        "layout",
                        "interrupted",
                        "phase",
                        "cacheReady",
                        "result")
                .stream()
                .filter(state -> state.get("cacheHit").equals("FALSE")
                        && state.get("offline").equals("TRUE")
                        && state.get("localMirror").equals("TRUE")
                        && state.get("interrupted").equals("FALSE")
                        && List.of("returned", "failed").contains(state.get("phase"))
                        && tool.supportsCase(
                                state.get("layout"),
                                state.get("checksumMatches").equals("TRUE")))
                .toList();
        assertThat(decisions)
                .hasSize(
                        switch (tool) {
                            case LEAN -> 3;
                            case QUINT -> 2;
                            default -> 6;
                        });

        int index = 0;
        for (var state : decisions) {
            var attempt = Files.createDirectory(directory.resolve("attempt-" + index++));
            try (var fixture = new ProvisioningFixture(attempt)) {
                var payload = new Bundle(tool, fixture, "A", state.get("layout"));
                var pin = state.get("checksumMatches").equals("TRUE") ? payload.pin : "00".repeat(32);
                if (state.get("result").equals("success")) {
                    var launcher = payload.install(fixture.archives, pin);
                    assertThat(Files.readString(launcher)).isEqualTo("A");
                    Files.writeString(launcher, "damaged");
                    payload.prepareOfflineRepair();
                    assertThat(payload.install(fixture.archives, null)).isEqualTo(launcher);
                    assertThat(Files.readString(launcher)).isEqualTo("A");
                } else {
                    assertThat(catchThrowable(() -> payload.install(fixture.archives, pin)))
                            .isNotNull();
                }
                assertThat(publishedLaunchers(fixture, payload.launcherName()))
                        .hasSize(state.get("cacheReady").equals("TRUE") ? 1 : 0);
                assertNoStaging(fixture);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Tool.class)
    void interruptedProvisioningDoesNotPublishAndCanRetry(Tool tool) throws Exception {
        tool.assumeSupported();
        var interrupted = SelfVerification.states(
                        "Provisioning",
                        "cacheHit",
                        "offline",
                        "localMirror",
                        "checksumMatches",
                        "layout",
                        "interrupted",
                        "result",
                        "cacheReady",
                        "staged")
                .stream()
                .filter(state -> state.get("cacheHit").equals("FALSE")
                        && state.get("offline").equals("TRUE")
                        && state.get("localMirror").equals("TRUE")
                        && state.get("checksumMatches").equals("TRUE")
                        && state.get("layout").equals("one")
                        && state.get("interrupted").equals("TRUE")
                        && state.get("result").equals("interrupted"))
                .findFirst()
                .orElseThrow();
        try (var fixture = new ProvisioningFixture(directory)) {
            var bundle = new Bundle(tool, fixture, "A", "one");
            var operations = fixture.checkpoint(() -> {
                throw new UncheckedIOException(new InterruptedIOException("interrupted extraction"));
            });
            // Quint installs a raw executable and does not visit an archive tree.
            var failure = catchThrowable(() -> {
                if (tool == Tool.QUINT) Thread.currentThread().interrupt();
                try {
                    bundle.install(operations, bundle.pin);
                } finally {
                    if (tool == Tool.QUINT) Thread.interrupted();
                }
            });
            assertThat(failure).isNotNull().hasStackTraceContaining("Interrupt");
            assertThat(interrupted).containsEntry("cacheReady", "FALSE").containsEntry("staged", "FALSE");
            assertThat(publishedLaunchers(fixture, bundle.launcherName())).isEmpty();
            assertNoStaging(fixture);
            assertThat(Files.readString(bundle.install(fixture.archives, bundle.pin)))
                    .isEqualTo("A");
        }
    }

    @ParameterizedTest
    @EnumSource(Tool.class)
    void concurrentPublishersReturnCompleteLaunchersForTheRequestedArchives(Tool tool) throws Exception {
        tool.assumeSupported();
        var decisions =
                SelfVerification.states("ConcurrentProvisioning", "sameArchive", "phase1", "phase2", "cacheA", "cacheB")
                        .stream()
                        .filter(state -> state.get("phase1").equals("returned")
                                && state.get("phase2").equals("returned"))
                        .toList();
        assertThat(decisions).hasSize(2);
        for (var state : decisions) {
            var shared = state.get("sameArchive").equals("TRUE");
            try (var fixture = new ProvisioningFixture(Files.createDirectory(directory.resolve("shared-" + shared)))) {
                var a = new Bundle(tool, fixture, "A", "one");
                var b = shared ? a : new Bundle(tool, fixture, "B", "one");
                var start = new CountDownLatch(1);
                var executor = Executors.newFixedThreadPool(2);
                try {
                    var first = executor.submit(() -> {
                        start.await();
                        return a.install(fixture.archives, a.pin);
                    });
                    var second = executor.submit(() -> {
                        start.await();
                        return b.install(fixture.archives, b.pin);
                    });
                    start.countDown();
                    var launcherA = first.get(30, TimeUnit.SECONDS);
                    var launcherB = second.get(30, TimeUnit.SECONDS);
                    assertThat(launcherA.equals(launcherB)).isEqualTo(shared);
                    assertThat(Files.readString(launcherA)).isEqualTo("A");
                    assertThat(Files.readString(launcherB)).isEqualTo(shared ? "A" : "B");
                    assertThat(state.get("cacheA")).isEqualTo("TRUE");
                    assertThat(state.get("cacheB")).isEqualTo(shared ? "FALSE" : "TRUE");
                    assertThat(publishedLaunchers(fixture, a.launcherName())).hasSize(shared ? 1 : 2);
                    assertNoStaging(fixture);
                } finally {
                    executor.shutdownNow();
                }
            }
        }
    }

    private static List<Path> publishedLaunchers(ProvisioningFixture fixture, String launcher) throws IOException {
        if (!Files.isDirectory(fixture.tools)) return List.of();
        try (var paths = Files.walk(fixture.tools)) {
            return paths.filter(path -> path.endsWith(launcher))
                    .filter(Files::isRegularFile)
                    .toList();
        }
    }

    private static void assertNoStaging(ProvisioningFixture fixture) throws IOException {
        if (!Files.isDirectory(fixture.tools)) return;
        try (var paths = Files.walk(fixture.tools)) {
            assertThat(paths.filter(Files::isDirectory)
                            .filter(path ->
                                    path.getFileName().toString().matches("(install|lean-install|openjml-install)-.*"))
                            .toList())
                    .isEmpty();
        }
    }

    static String checksum(Path archive) throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(archive)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private enum Tool {
        LEAN,
        OPENJML,
        TLAPS,
        QUINT,
        APALACHE;

        private void assumeSupported() {
            assumeTrue(this != TLAPS
                    || !System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows"));
        }

        boolean supportsCase(String layout, boolean matches) {
            return !layout.equals("multiple") && (this != LEAN || matches) && (this != QUINT || layout.equals("one"));
        }
    }

    private static final class Bundle {
        private static final LeanDistribution LEAN = LeanDistribution.forHost();
        private static final OpenJmlDistribution OPENJML = OpenJmlDistribution.forHost();
        private static final TlapsDistribution TLAPS = TlapsDistribution.forPlatform("linux", "amd64");
        private static final TlaToolDistribution QUINT = TlaToolDistribution.quint();
        private static final TlaToolDistribution APALACHE = TlaToolDistribution.apalache();
        private static final String VERSION = "1.2.3";

        private final Tool tool;
        private final ProvisioningFixture fixture;
        private final String key;
        private final String mirror;
        private final Path archive;
        private final String pin;

        Bundle(Tool tool, ProvisioningFixture fixture, String key, String layout) throws Exception {
            this.tool = tool;
            this.fixture = fixture;
            this.key = key;
            mirror = Files.createDirectories(fixture.root.resolve("mirror-" + key))
                    .toUri()
                    .toString();
            archive = switch (tool) {
                case LEAN -> fixture.root.resolve(key + "-lean.zip");
                case OPENJML -> Path.of(OPENJML.downloadUri(mirror, VERSION));
                case TLAPS -> Path.of(TLAPS.downloadUri(mirror, VERSION));
                case QUINT -> Path.of(QUINT.downloadUri(mirror, VERSION));
                case APALACHE -> Path.of(APALACHE.downloadUri(mirror, VERSION));
            };
            Files.createDirectories(archive.getParent());
            if (layout.equals("corrupt")) {
                Files.writeString(archive, "invalid archive");
            } else if (tool == Tool.QUINT) {
                Files.writeString(archive, key);
            } else if (tool == Tool.TLAPS) {
                writeTar(layout);
            } else {
                writeZip(layout);
            }
            pin = checksum(archive);
        }

        Path install(ArchiveOperations operations, String expected) throws IOException {
            var logger = Logging.getLogger(DistributionConformanceTest.class);
            return switch (tool) {
                case LEAN -> LEAN.provision(archive, VERSION, fixture.tools, operations, fixture.files, logger);
                case TLAPS ->
                    TLAPS.provision(
                            archive, VERSION, fixture.tools, mirror, expected, true, operations, fixture.files, logger);
                case OPENJML -> {
                    var destination = fixture.tools.resolve(key);
                    OPENJML.provision(
                            VERSION,
                            mirror,
                            expected,
                            true,
                            fixture.root.resolve("cache"),
                            destination,
                            operations,
                            fixture.files,
                            logger);
                    yield destination.resolve(launcherName());
                }
                case QUINT, APALACHE -> {
                    var distribution = tool == Tool.QUINT ? QUINT : APALACHE;
                    var command = distribution.provision(
                            archive,
                            VERSION,
                            expected,
                            mirror,
                            true,
                            fixture.tools,
                            Path.of(System.getProperty("java.home"), "bin", "java"),
                            operations,
                            fixture.files);
                    yield Path.of(command.get(command.size() - 1));
                }
            };
        }

        void prepareOfflineRepair() throws IOException {
            if (tool == Tool.OPENJML) Files.delete(archive);
            if (tool == Tool.TLAPS) Files.writeString(Path.of(archive + ".sha256"), pin);
        }

        String launcherName() {
            return switch (tool) {
                case LEAN -> LEAN.launcher(Path.of("")).toString();
                case TLAPS -> "tlapm/bin/tlapm";
                case OPENJML -> OPENJML.script("openjml");
                case QUINT -> QUINT.extension().equals("exe") ? "quint.exe" : "quint";
                case APALACHE -> "lib/apalache.jar";
            };
        }

        private void writeZip(String layout) throws IOException {
            try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
                if (layout.equals("missing")) {
                    entry(zip, "README", key);
                    return;
                }
                switch (tool) {
                    case LEAN -> {
                        entry(zip, "lean/" + launcherName().replace('\\', '/'), key);
                        entry(zip, "lean/lib/lean/Init.olean", "");
                    }
                    case OPENJML -> {
                        entry(zip, launcherName(), key);
                        var java = OPENJML.classifier().equals("windows") ? "jdk/bin/java.exe" : "jdk/bin/java";
                        for (var required : List.of(
                                OPENJML.script("openjml-java"), "jmlruntime.jar", java, "specs/java/lang/Object.jml")) {
                            entry(zip, required, "");
                        }
                    }
                    case APALACHE -> entry(zip, "apalache/lib/apalache.jar", key);
                    default -> throw new IllegalStateException(tool.name());
                }
            }
        }

        private void writeTar(String layout) throws Exception {
            var root = Files.createDirectory(fixture.root.resolve("tar-" + key));
            var executable = root.resolve("tlapm/bin/tlapm");
            Files.createDirectories(executable.getParent());
            Files.writeString(executable, key);
            assertThat(executable.toFile().setExecutable(true)).isTrue();
            if (layout.equals("one")) {
                for (var required :
                        List.of("stdlib/TLAPS.tla", "backends/bin/z3", "backends/bin/ls4", "backends/bin/ptl_to_trp")) {
                    var file = root.resolve("tlapm/lib/tlapm").resolve(required);
                    Files.createDirectories(file.getParent());
                    Files.writeString(file, "");
                }
            }
            var tar = new ProcessBuilder("tar", "-czf", archive.toString(), "-C", root.toString(), "tlapm")
                    .redirectErrorStream(true)
                    .start();
            var output = new String(tar.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(tar.waitFor()).as(output).isZero();
        }

        private static void entry(ZipOutputStream zip, String path, String content) throws IOException {
            zip.putNextEntry(new ZipEntry(path));
            zip.write(content.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }
}
