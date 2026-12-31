package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.gradle.api.GradleException;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class OpenJmlDistributionTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({
        "Mac OS X,aarch64,macos-arm64",
        "Mac OS X,x86_64,macos-x86_64",
        "Linux,amd64,ubuntu-24.04",
        "Linux,arm64,ubuntu-arm64",
        "Windows 11,amd64,windows"
    })
    void selectsReleasePlatform(String os, String arch, String classifier) {
        var distribution = OpenJmlDistribution.forPlatform(os, arch);
        assertThat(distribution.classifier()).isEqualTo(classifier);
        assertThat(distribution.fileName("21.0.29")).isEqualTo("openjml-" + classifier + "-21.0.29.zip");
    }

    @ParameterizedTest
    @CsvSource({"Windows 11,arm64", "Linux,ppc64", "FreeBSD,amd64"})
    void rejectsUnsupportedPlatforms(String os, String arch) {
        assertThatThrownBy(() -> OpenJmlDistribution.forPlatform(os, arch)).isInstanceOf(GradleException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"../escape", "v21.0.29", "", "21/other"})
    void rejectsInvalidVersions(String version) {
        assertThatThrownBy(() -> distribution().downloadUri(OpenJmlDistribution.DOWNLOAD_BASE_URL, version))
                .isInstanceOf(GradleException.class);
    }

    @Test
    void selectsOnlyTheMatchingAssetDigest() throws IOException {
        var metadata = /* language=JSON */ """
                {"assets":[{"name":"other","digest":"sha256:%s"},
                {"name":"openjml-macos-arm64-21.0.29.zip","digest":"sha256:%s"}]}
                """.formatted("cd".repeat(32), "AB".repeat(32));
        assertThat(distribution().checksumFromGitHubRelease(new StringReader(metadata), "21.0.29"))
                .isEqualTo("ab".repeat(32));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "{}", /* language=JSON */ """
                    {"assets":[]}\
                    """, /* language=JSON */ """
                    {"assets":[{"name":"openjml-macos-arm64-21.0.29.zip","digest":"sha256:bad"}]}\
                    """})
    void rejectsMissingOrInvalidReleaseDigests(String metadata) {
        assertThatThrownBy(() -> distribution().checksumFromGitHubRelease(new StringReader(metadata), "21.0.29"))
                .isInstanceOf(IOException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"launcher", "backend", "receipt", "permissions"})
    void repairsDamagedInstallationsFromTheVerifiedArchiveOffline(String damage) throws Exception {
        var mirror = fixture();
        provision(mirror, null, true);
        var installed = directory.resolve("tools");
        var launcher = installed.resolve("openjml");
        var receipt = Files.getLastModifiedTime(installed.resolve(".verified-sha256"));
        provision(mirror, null, true);
        assertThat(Files.getLastModifiedTime(installed.resolve(".verified-sha256")))
                .isEqualTo(receipt);
        switch (damage) {
            case "launcher" -> Files.writeString(launcher, "damaged");
            case "backend" -> Files.writeString(installed.resolve("Solvers-macos-arm64/z3"), "damaged");
            case "receipt" -> Files.delete(installed.resolve(".verified-sha256"));
            case "permissions" -> launcher.toFile().setExecutable(false);
            default -> throw new AssertionError(damage);
        }
        Files.delete(Path.of(URI.create(mirror + "21.0.29/openjml-macos-arm64-21.0.29.zip.sha256")));
        provision(mirror, null, true);
        assertThat(Files.readString(launcher)).isEqualTo("fixture");
        assertThat(Files.readString(installed.resolve("Solvers-macos-arm64/z3")))
                .isEqualTo("fixture");
        assertThat(Files.isExecutable(launcher)).isTrue();
    }

    @Test
    void rejectsChecksumMismatchesBeforeReplacingAnInstallation() throws Exception {
        var mirror = fixture();
        provision(mirror, null, true);
        assertThatThrownBy(() -> provision(mirror, "00".repeat(32), true))
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("SHA-256 mismatch");
        assertThat(Files.readString(directory.resolve("tools/openjml"))).isEqualTo("fixture");
    }

    @Test
    void rejectsAnUnverifiedArchiveOffline() {
        assertThatThrownBy(() -> provision("https://artifacts.example/openjml/", null, true))
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("offline");
        assertThat(directory.resolve("tools")).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void keepsMirrorCachesIndependentOffline(boolean identical) throws Exception {
        var first = fixture();
        var second = fixture("other-mirror", identical ? "fixture" : "other tool");
        provision(first, null, true);
        provision(second, null, true);
        for (var mirror : List.of(first, second)) {
            var archive = Path.of(distribution().downloadUri(mirror, "21.0.29"));
            Files.delete(archive);
            Files.delete(Path.of(archive + ".sha256"));
        }
        provision(first, null, true);
        assertThat(Files.readString(directory.resolve("tools/openjml"))).isEqualTo("fixture");
        provision(second, null, true);
        assertThat(Files.readString(directory.resolve("tools/openjml")))
                .isEqualTo(identical ? "fixture" : "other tool");
    }

    @Test
    void repairsTheArchiveCacheFromAFileMirror() throws Exception {
        var mirror = fixture();
        provision(mirror, null, true);
        Files.writeString(cachedDirectory(mirror).resolve(distribution().fileName("21.0.29")), "corrupt");
        provision(mirror, null, true);
        assertThat(Files.readString(directory.resolve("tools/openjml"))).isEqualTo("fixture");
    }

    @Test
    void sharesVerifiedArchivesAcrossInstallationsWithoutTheMirror() throws Exception {
        var mirror = fixture();
        provision(mirror, null, true);
        var archive = Path.of(distribution().downloadUri(mirror, "21.0.29"));
        Files.delete(archive);
        Files.delete(Path.of(archive + ".sha256"));
        var task = ProjectBuilder.builder()
                .withProjectDir(directory.toFile())
                .build()
                .getTasks()
                .create("provision", OpenJmlProvisionTask.class);
        var other = directory.resolve("other-project/tools");
        distribution()
                .provision(
                        "21.0.29",
                        mirror,
                        null,
                        true,
                        directory.resolve("archives"),
                        other,
                        task.getArchiveOperations(),
                        task.getFileSystemOperations(),
                        task.getLogger());
        assertThat(Files.readString(other.resolve("openjml"))).isEqualTo("fixture");
    }

    @Test
    void waitsForCacheLocksHeldOutsideThePluginClassLoader() throws Exception {
        var mirror = fixture();
        var task = ProjectBuilder.builder()
                .withProjectDir(directory.toFile())
                .build()
                .getTasks()
                .create("provision", OpenJmlProvisionTask.class);
        var lockFile = cachedDirectory(mirror).resolve(".lock");
        Files.createDirectories(lockFile.getParent());
        var executor = Executors.newSingleThreadExecutor();
        try (var channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            var started = new CountDownLatch(1);
            var lock = channel.lock();
            try {
                var pending = executor.submit(() -> {
                    started.countDown();
                    provision(task, mirror, null, true);
                    return null;
                });
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> pending.get(1, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
                lock.release();
                pending.get(30, TimeUnit.SECONDS);
                assertThat(Files.readString(directory.resolve("tools/openjml"))).isEqualTo("fixture");
            } finally {
                if (lock.isValid()) lock.release();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void requiresASeparateInstallationAndPreservesSources() throws IOException {
        var project =
                ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
        var task = project.getTasks().create("provision", OpenJmlProvisionTask.class);
        var source = Files.createDirectories(directory.resolve("sources")).resolve("Counter.java");
        Files.writeString(source, "source");
        task.getSources().from(source.toFile());
        task.getInstallationDirectory().set(source.getParent().toFile());
        task.getArchiveDirectory().set(directory.resolve("archives").toFile());
        assertThatThrownBy(task::provision).isInstanceOf(GradleException.class).hasMessageContaining("overlap");
        assertThat(Files.readString(source)).isEqualTo("source");
    }

    private void provision(String mirror, String pin, boolean offline) throws IOException {
        var task = ProjectBuilder.builder()
                .withProjectDir(directory.toFile())
                .build()
                .getTasks()
                .create("provision", OpenJmlProvisionTask.class);
        provision(task, mirror, pin, offline);
    }

    private void provision(OpenJmlProvisionTask task, String mirror, String pin, boolean offline) throws IOException {
        distribution()
                .provision(
                        "21.0.29",
                        mirror,
                        pin,
                        offline,
                        directory.resolve("archives"),
                        directory.resolve("tools"),
                        task.getArchiveOperations(),
                        task.getFileSystemOperations(),
                        task.getLogger());
    }

    private String fixture() throws Exception {
        return fixture("mirror", "fixture");
    }

    private String fixture(String name, String content) throws Exception {
        var mirror = directory.resolve(name).toUri().toString();
        var archive = Path.of(distribution().downloadUri(mirror, "21.0.29"));
        Files.createDirectories(archive.getParent());
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            for (var file : List.of(
                    "openjml",
                    "openjml-java",
                    "jdk/bin/java",
                    "jmlruntime.jar",
                    "specs/java/lang/Object.jml",
                    "Solvers-macos-arm64/z3")) {
                zip.putNextEntry(new ZipEntry(file));
                zip.write(content.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        var digest =
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(archive)));
        Files.writeString(Path.of(archive + ".sha256"), digest);
        return mirror.endsWith("/") ? mirror : mirror + "/";
    }

    private static OpenJmlDistribution distribution() {
        return new OpenJmlDistribution("macos-arm64");
    }

    private Path cachedDirectory(String mirror) {
        return distribution()
                .cacheDirectory(
                        directory.resolve("archives"), "21.0.29", distribution().downloadUri(mirror, "21.0.29"));
    }
}
