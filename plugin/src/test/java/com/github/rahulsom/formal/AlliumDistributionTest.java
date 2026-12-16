package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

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
        assertThat(distribution.fileName()).isEqualTo("allium-" + archive);
        assertThat(distribution.executable()).isEqualTo(executable);
    }

    @Test
    void usesTheSelectedVersionAndHostClassifierInTheDependency() {
        assertThat(DISTRIBUTION.dependencyNotation("3.9.0"))
                .isEqualTo("org.juxt:allium:3.9.0:aarch64-apple-darwin@tar.gz");
        assertThat(AlliumDistribution.forPlatform("Windows 11", "amd64").dependencyNotation("3.9.0"))
                .isEqualTo("org.juxt:allium:3.9.0:x86_64-pc-windows-msvc@zip");
    }

    @ParameterizedTest
    @CsvSource({"Windows 11, arm64", "Linux, riscv64", "FreeBSD, x86_64"})
    void reportsUnsupportedPlatforms(String os, String architecture) {
        var error = catchThrowable(() -> AlliumDistribution.forPlatform(os, architecture));
        assertThat(error).isInstanceOf(GradleException.class);
        assertThat(error.getMessage()).contains(os + " " + architecture);
        assertThat(error.getMessage()).contains("allium.commandLine");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://mirror.example/artifacts", "https://mirror.example/artifacts/"})
    void appendsTheVersionAndArchiveToTheBaseUrl(String baseUrl) {
        assertThat(DISTRIBUTION.downloadUri(baseUrl, AlliumDistribution.VERSION))
                .isEqualTo(URI.create("https://mirror.example/artifacts/v" + AlliumDistribution.VERSION
                        + "/allium-aarch64-apple-darwin.tar.gz"));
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
        var error = catchThrowable(() -> DISTRIBUTION.downloadUri(baseUrl, AlliumDistribution.VERSION));
        assertThat(error).isInstanceOf(GradleException.class);
        assertThat(error.getMessage()).contains("allium.downloadBaseUrl");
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
        assertThat(DISTRIBUTION.checksumFromGitHubRelease(new StringReader(metadata), RELEASE))
                .isEqualTo("ab".repeat(32));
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
        var error = catchThrowable(() -> DISTRIBUTION.checksumFromGitHubRelease(new StringReader(metadata), RELEASE));
        assertThat(error).isInstanceOf(IOException.class);
        assertThat(error.getMessage()).contains("No SHA-256 digest for " + DISTRIBUTION.fileName());
    }

    @Test
    void rejectsMalformedDigestsForTheAsset() {
        @Language("JSON")
        String metadata = """
            {"assets": [{"name": "allium-aarch64-apple-darwin.tar.gz", "digest": "sha256:not-a-hash"}]}
            """;
        var error = catchThrowable(() -> DISTRIBUTION.checksumFromGitHubRelease(new StringReader(metadata), RELEASE));
        assertThat(error).isInstanceOf(IOException.class);
        assertThat(error.getMessage()).contains("Invalid SHA-256 checksum");
    }
}
