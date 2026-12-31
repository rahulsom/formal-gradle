package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import org.gradle.api.GradleException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class TlapsDistributionTest {
    @ParameterizedTest
    @ValueSource(strings = {"1.5.0", "202210041448"})
    void selectsTheLegacyLinuxInstaller(String version) {
        var distribution = TlapsDistribution.forPlatform("Linux", "amd64");
        assertThat(distribution.dependencyNotation(version))
                .isEqualTo("org.tlaplus:tlapm:202210041448:x86_64-linux-gnu-inst@bin");
        assertThat(distribution.downloadUri("https://mirror.example/tlaps", version))
                .isEqualTo(
                        URI.create("https://mirror.example/tlaps/202210041448/tlaps-1.5.0-x86_64-linux-gnu-inst.bin"));
    }

    @ParameterizedTest
    @CsvSource({"Mac OS X,arm64", "Linux,aarch64"})
    void rejectsLegacyProvisioningWithoutACompatibleAsset(String os, String architecture) {
        assertThat(catchThrowable(
                        () -> TlapsDistribution.forPlatform(os, architecture).dependencyNotation("1.5.0")))
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("Linux x86-64 only");
    }

    @ParameterizedTest
    @CsvSource({
        "Mac OS X, arm64, arm64-darwin",
        "Mac OS X, aarch64, arm64-darwin",
        "Linux, aarch64, aarch64-linux-gnu",
        "Linux, amd64, x86_64-linux-gnu",
        "Linux, x86_64, x86_64-linux-gnu"
    })
    void selectsTheReleaseForThePlatform(String os, String architecture, String classifier) {
        var distribution = TlapsDistribution.forPlatform(os, architecture);
        assertThat(distribution.dependencyNotation("1.6.0-pre"))
                .isEqualTo("org.tlaplus:tlapm:1.6.0-pre:" + classifier + "@tar.gz");
        assertThat(distribution.downloadUri("https://mirror.example/tlaps", "1.6.0-pre"))
                .isEqualTo(
                        URI.create("https://mirror.example/tlaps/1.6.0-pre/tlapm-1.6.0-pre-" + classifier + ".tar.gz"));
    }

    @ParameterizedTest
    @CsvSource({"Mac OS X,x86_64", "Windows 11,amd64", "Linux,riscv64"})
    void explainsHowToUseALocalLauncherOnUnsupportedPlatforms(String os, String architecture) {
        var error = catchThrowable(() -> TlapsDistribution.forPlatform(os, architecture));
        assertThat(error).isInstanceOf(GradleException.class).hasMessageContaining("tlaplus.tlapsCommandLine");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "relative/mirror",
                "http://mirror.example/tlaps",
                "https://user@mirror.example/tlaps",
                "https://mirror.example/tlaps?version=1",
                "https://mirror.example/tlaps#version"
            })
    void rejectsInvalidRepositories(String baseUrl) {
        var distribution = TlapsDistribution.forPlatform("Linux", "amd64");
        assertThat(catchThrowable(() -> distribution.downloadUri(baseUrl, "1.6.0-pre")))
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("tlapsDownloadBaseUrl");
    }

    @ParameterizedTest
    @ValueSource(strings = {"../1", "1/other", "1?download", "1#fragment", ""})
    void rejectsVersionsThatCouldChangeTheDownloadPath(String version) {
        var distribution = TlapsDistribution.forPlatform("Linux", "amd64");
        assertThat(catchThrowable(() -> distribution.dependencyNotation(version)))
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("versioned TLAPS release");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://mirror.example/tlaps", "https://mirror.example/tlaps/"})
    void selectsOnlyTheRequestedAssetDigest(String baseUrl) throws IOException {
        var distribution = TlapsDistribution.forPlatform("Linux", "amd64");
        var metadata = /* language=JSON */ """
                {"assets": [
                    {"name":"tlapm-1.6.0-pre-arm64-darwin.tar.gz","digest":"sha256:%s"},
                    {"name":"tlapm-1.6.0-pre-x86_64-linux-gnu.tar.gz","digest":"sha256:%s"}
                ]}
                """.formatted("cd".repeat(32), "AB".repeat(32));
        assertThat(distribution.checksumFromGitHubRelease(new StringReader(metadata), "1.6.0-pre"))
                .isEqualTo("ab".repeat(32));
        assertThat(distribution.downloadUri(baseUrl, "1.6.0-pre").getPath())
                .isEqualTo("/tlaps/1.6.0-pre/tlapm-1.6.0-pre-x86_64-linux-gnu.tar.gz");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", /* language=JSON */ """
                    {"assets":[]}\
                    """, /* language=JSON */ """
                    {"assets":[{"name":"tlapm-1.6.0-pre-x86_64-linux-gnu.tar.gz","digest":"sha256:bad"}]}\
                    """, "not json"})
    void rejectsMissingOrMalformedChecksums(String metadata) {
        var distribution = TlapsDistribution.forPlatform("Linux", "amd64");
        assertThat(catchThrowable(
                        () -> distribution.checksumFromGitHubRelease(new StringReader(metadata), "1.6.0-pre")))
                .isInstanceOf(IOException.class);
    }
}
