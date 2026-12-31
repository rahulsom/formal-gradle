package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.gradle.api.GradleException;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class TlaToolDistributionTest {
    private static final String VERSION = "2.0.0-test";

    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({"quint,quint-linux-amd64", "apalache,apalache-2.0.0-test.zip"})
    void readsOnlyTheSelectedReleaseAssetDigest(String name, String filename) throws IOException {
        var metadata = /* language=JSON */ """
                {"assets":[
                  {"name":"other-asset","digest":"sha256:%s"},
                  {"name":"%s","digest":"sha256:%s"}
                ]}
                """.formatted("cd".repeat(32), filename, "AB".repeat(32));
        assertThat(distribution(name).checksumFromGitHubRelease(new StringReader(metadata), VERSION))
                .isEqualTo("ab".repeat(32));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", /* language=JSON */ """
                    {"assets":[]}\
                    """, "not json", /* language=JSON */ """
                    {"assets":[{"name":"quint-linux-amd64","digest":"sha256:bad"}]}\
                    """})
    void rejectsMissingOrMalformedReleaseDigests(String metadata) {
        assertThatThrownBy(() -> distribution("quint").checksumFromGitHubRelease(new StringReader(metadata), VERSION))
                .isInstanceOf(IOException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"quint", "apalache"})
    void verifiesAnUnrecognizedVersionFromAFileMirror(String name) throws Exception {
        var distribution = distribution(name);
        var mirror = Files.createDirectories(directory.resolve("mirror"));
        var archive = fixture(distribution, mirror);
        var expected = checksum(archive);
        Files.writeString(Path.of(archive + ".sha256"), expected.toUpperCase() + "  " + archive.getFileName() + "\n");
        provision(distribution, archive, null, mirror.toUri().toString(), true);
        try (var files = Files.walk(directory.resolve("tools"))) {
            assertThat(files.filter(path -> path.endsWith(".verified-sha256")).toList())
                    .hasSize(1);
        }
        Files.writeString(Path.of(archive + ".sha256"), "malformed");
        // A matching receipt authorizes offline repair from the original, verified artifact.
        var installed = installedFile(name);
        Files.writeString(installed, "damaged launcher");
        provision(distribution, archive, null, mirror.toUri().toString(), true);
        assertThat(Files.readString(installed)).isEqualTo("verifier fixture");
    }

    @ParameterizedTest
    @ValueSource(strings = {"quint", "apalache"})
    void repairsUnreadableInstalledFilesOffline(String name) throws Exception {
        assumeTrue(Files.getFileStore(directory).supportsFileAttributeView("posix"));
        var distribution = distribution(name);
        var archive = fixture(distribution, directory.resolve("mirror"));
        var base = "https://artifacts.example/tools";
        provision(distribution, archive, checksum(archive), base, true);

        var installed = installedFile(name);
        Files.setPosixFilePermissions(installed, Set.of());
        assumeTrue(!Files.isReadable(installed), "The current user can still read files without permissions");

        provision(distribution, archive, null, base, true);
        assertThat(Files.readString(installed)).isEqualTo("verifier fixture");
    }

    @ParameterizedTest
    @ValueSource(strings = {"quint", "apalache"})
    void reusesOnlyMatchingVerificationReceiptsOffline(String name) throws Exception {
        var distribution = distribution(name);
        var archive = fixture(distribution, directory.resolve("mirror"));
        var base = "https://artifacts.example/tools";
        provision(distribution, archive, checksum(archive), base, true);
        provision(distribution, archive, null, base, true);
        assertThatThrownBy(() -> provision(distribution, archive, null, base + "/other", true))
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("offline");
        Files.writeString(archive, "changed artifact");
        assertThatThrownBy(() -> provision(distribution, archive, null, base, true))
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("offline");
        assertThat(Files.readString(installedFile(name))).isEqualTo("verifier fixture");
    }

    @ParameterizedTest
    @ValueSource(strings = {"quint", "apalache"})
    void explicitPinsStillOverrideReceiptsAndRepositoryLookup(String name) throws Exception {
        var distribution = distribution(name);
        var archive = fixture(distribution, directory.resolve("mirror"));
        var base = "https://artifacts.example/tools";
        provision(distribution, archive, checksum(archive), base, true);
        assertThatThrownBy(() -> provision(distribution, archive, "00".repeat(32), base, true))
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("SHA-256 mismatch");
        assertThat(Files.readString(installedFile(name))).isEqualTo("verifier fixture");
    }

    @ParameterizedTest
    @CsvSource({
        "quint,mismatch",
        "quint,malformed",
        "quint,missing",
        "apalache,mismatch",
        "apalache,malformed",
        "apalache,missing"
    })
    void rejectsInvalidMirrorChecksumsBeforeCleaning(String name, String mode) throws Exception {
        var distribution = distribution(name);
        var mirror = directory.resolve("mirror");
        var archive = fixture(distribution, mirror);
        if (!mode.equals("missing"))
            Files.writeString(Path.of(archive + ".sha256"), mode.equals("mismatch") ? "00".repeat(32) : "bad");
        var marker = Files.createDirectories(directory.resolve("tools")).resolve("previous");
        Files.writeString(marker, "previous installation");
        assertThatThrownBy(() ->
                        provision(distribution, archive, null, mirror.toUri().toString(), true))
                .isInstanceOf(mode.equals("mismatch") ? GradleException.class : IOException.class);
        assertThat(Files.readString(marker)).isEqualTo("previous installation");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void prefersMirrorChecksumHeadersAndFallsBackToSidecars(boolean header) throws IOException {
        var expected = "AB".repeat(32);
        var sidecarRequests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/artifact", exchange -> {
            if (exchange.getRequestURI().getPath().endsWith(".sha256")) {
                sidecarRequests.incrementAndGet();
                var body = (expected + "  artifact\n").getBytes(StandardCharsets.US_ASCII);
                exchange.sendResponseHeaders(200, body.length);
                try (var output = exchange.getResponseBody()) {
                    output.write(body);
                }
            } else {
                if (header) exchange.getResponseHeaders().set("X-Checksum-Sha256", expected);
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            }
        });
        server.start();
        try {
            var archive = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/artifact");
            assertThat(TlaToolDistribution.mirrorChecksum(archive)).isEqualTo(expected.toLowerCase());
            assertThat(sidecarRequests.get()).isEqualTo(header ? 0 : 1);
        } finally {
            server.stop(0);
        }
    }

    private void provision(
            TlaToolDistribution distribution, Path archive, String expected, String base, boolean offline)
            throws IOException {
        var task = ProjectBuilder.builder()
                .withProjectDir(directory.toFile())
                .build()
                .getTasks()
                .create("verifier", TlaToolTask.class);
        distribution.provision(
                archive,
                VERSION,
                expected,
                base,
                offline,
                directory.resolve("tools"),
                Path.of(System.getProperty("java.home"), "bin", "java"),
                task.getArchiveOperations(),
                task.getFileSystemOperations());
    }

    private Path fixture(TlaToolDistribution distribution, Path mirror) throws IOException {
        var archive = Path.of(distribution.downloadUri(mirror.toUri().toString(), VERSION));
        Files.createDirectories(archive.getParent());
        if (distribution.name().equals("quint")) return Files.writeString(archive, "verifier fixture");
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("apalache-" + VERSION + "/lib/apalache.jar"));
            zip.write("verifier fixture".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return archive;
    }

    private Path installedFile(String name) throws IOException {
        try (var files = Files.walk(directory.resolve("tools"))) {
            return files.filter(path -> path.endsWith(name.equals("quint") ? "quint" : "lib/apalache.jar"))
                    .findFirst()
                    .orElseThrow();
        }
    }

    private static TlaToolDistribution distribution(String name) {
        return name.equals("quint") ? TlaToolDistribution.quint("Linux", "amd64") : TlaToolDistribution.apalache();
    }

    private static String checksum(Path archive) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(archive)));
    }
}
