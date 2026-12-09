package com.github.rahulsom.formal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import org.gradle.api.GradleException;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class AlliumDistributionTest {
    private static final AlliumDistribution DISTRIBUTION =
            new AlliumDistribution("aarch64-apple-darwin", "tar.gz", "allium");
    private static final URI RELEASE = AlliumDistribution.githubRelease(AlliumDistribution.VERSION);

    @ParameterizedTest
    @CsvSource({
        "Mac OS X, arm64, aarch64-apple-darwin.tar.gz, allium",
        "Mac OS X, x86_64, x86_64-apple-darwin.tar.gz, allium",
        "Linux, aarch64, aarch64-unknown-linux-gnu.tar.gz, allium",
        "Linux, amd64, x86_64-unknown-linux-gnu.tar.gz, allium",
        "Windows 11, AMD64, x86_64-pc-windows-msvc.zip, allium.exe"
    })
    void selectsTheReleaseArchiveAndExecutable(String os, String architecture, String archive, String executable) {
        var distribution = AlliumDistribution.forPlatform(os, architecture);
        assertEquals("allium-" + archive, distribution.fileName());
        assertEquals(executable, distribution.executable());
    }

    @Test
    void usesTheSelectedVersionAndHostClassifierInTheDependency() {
        assertEquals("org.juxt:allium:3.9.0:aarch64-apple-darwin@tar.gz", DISTRIBUTION.dependencyNotation("3.9.0"));
        assertEquals(
                "org.juxt:allium:3.9.0:x86_64-pc-windows-msvc@zip",
                AlliumDistribution.forPlatform("Windows 11", "amd64").dependencyNotation("3.9.0"));
    }

    @ParameterizedTest
    @CsvSource({"Windows 11, arm64", "Linux, riscv64", "FreeBSD, x86_64"})
    void reportsUnsupportedPlatforms(String os, String architecture) {
        var error = assertThrows(GradleException.class, () -> AlliumDistribution.forPlatform(os, architecture));
        assertTrue(error.getMessage().contains(os + " " + architecture));
        assertTrue(error.getMessage().contains("allium.commandLine"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://mirror.example/artifacts", "https://mirror.example/artifacts/"})
    void appendsTheVersionAndArchiveToTheBaseUrl(String baseUrl) {
        assertEquals(
                URI.create("https://mirror.example/artifacts/v" + AlliumDistribution.VERSION
                        + "/allium-aarch64-apple-darwin.tar.gz"),
                DISTRIBUTION.downloadUri(baseUrl, AlliumDistribution.VERSION));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "relative/mirror",
                "ftp://mirror.example/allium",
                "https://user@mirror.example/allium",
                "https://mirror.example/allium?channel=release",
                "https://mirror.example/allium#release"
            })
    void rejectsInvalidMirrorUrls(String baseUrl) {
        var error = assertThrows(
                GradleException.class, () -> DISTRIBUTION.downloadUri(baseUrl, AlliumDistribution.VERSION));
        assertTrue(error.getMessage().contains("allium.downloadBaseUrl"));
    }

    @Test
    void selectsTheChecksumForTheExactAsset() throws IOException {
        @Language("JSON")
        String metadata = """
            {"assets": [
                {"name": "allium-other.tar.gz", "digest": "sha256:%s"},
                {"name": "allium-aarch64-apple-darwin.tar.gz", "digest": "sha256:%s"}
            ]}
            """.formatted("ef".repeat(32), "AB".repeat(32));
        assertEquals("ab".repeat(32), DISTRIBUTION.checksumFromGitHubRelease(new StringReader(metadata), RELEASE));
    }

    @Test
    void rejectsMetadataWithNoSha256ForTheAsset() {
        @Language("JSON")
        String metadata = """
            {"assets": [
                {"name": "allium-aarch64-apple-darwin.tar.gz", "digest": "sha512:abcd"},
                {"name": "allium-other.tar.gz", "digest": "sha256:%s"}
            ]}
            """.formatted("ab".repeat(32));
        var error = assertThrows(
                IOException.class, () -> DISTRIBUTION.checksumFromGitHubRelease(new StringReader(metadata), RELEASE));
        assertTrue(error.getMessage().contains("No SHA-256 digest for " + DISTRIBUTION.fileName()));
    }

    @Test
    void rejectsMalformedDigestsForTheAsset() {
        @Language("JSON")
        String metadata = """
            {"assets": [{"name": "allium-aarch64-apple-darwin.tar.gz", "digest": "sha256:not-a-hash"}]}
            """;
        var error = assertThrows(
                IOException.class, () -> DISTRIBUTION.checksumFromGitHubRelease(new StringReader(metadata), RELEASE));
        assertTrue(error.getMessage().contains("Invalid SHA-256 checksum"));
    }
}
