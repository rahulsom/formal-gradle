package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LeanDistributionTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void compilesLocalImportsBeforeTheirDependentsAndIgnoresCommentedImports() throws IOException {
        var root = temporaryDirectory;
        var helper = Files.createDirectories(root.resolve("A")).resolve("Helper.lean");
        var main = root.resolve("Main.lean");
        Files.writeString(helper, "def helper := True\n");
        Files.writeString(main, /* language=lean4 */ """
                /-
                import Missing.Commented
                -/
                import A.Helper -- import Missing.Trailing
                example : helper := by trivial
                """);

        assertThat(LeanModules.dependencyOrder(root, List.of(main)))
                .extracting(LeanModules.Module::name)
                .containsExactly("A.Helper", "Main");
    }

    @Test
    void handlesModifiersAndModuleNamesOnFollowingLines() throws IOException {
        var root = temporaryDirectory;
        var helper = Files.createDirectories(root.resolve("Z")).resolve("Helper.lean");
        var main = root.resolve("Main.lean");
        Files.writeString(helper, "def helper := True\n");
        Files.writeString(main, /* language=lean4 */ """
                public meta import
                  Z.Helper
                example : helper := by trivial
                """);

        assertThat(LeanModules.dependencyOrder(root, List.of(main)))
                .extracting(LeanModules.Module::name)
                .containsExactly("Z.Helper", "Main");
    }

    @Test
    void ignoresImportTextInsideMultilineStrings() throws IOException {
        var root = temporaryDirectory;
        var main = Files.writeString(root.resolve("Main.lean"), /* language=lean4 */ """
                def text := "
                import Main
                "
                example : True := trivial
                """);

        assertThat(LeanModules.dependencyOrder(root, List.of(main)))
                .extracting(LeanModules.Module::name)
                .containsExactly("Main");
    }

    @Test
    void followsSymlinkedSourceDirectories() throws IOException {
        var actualRoot = Files.createDirectories(temporaryDirectory.resolve("actual"));
        var helper = Files.createDirectories(actualRoot.resolve("A")).resolve("Helper.lean");
        Files.writeString(helper, "def helper := True\n");
        Files.writeString(actualRoot.resolve("Main.lean"), "import A.Helper\n");
        var linkedRoot = temporaryDirectory.resolve("linked");
        Files.createSymbolicLink(linkedRoot, actualRoot);

        assertThat(LeanModules.dependencyOrder(linkedRoot, List.of(linkedRoot.resolve("Main.lean"))))
                .extracting(LeanModules.Module::name)
                .containsExactly("A.Helper", "Main");
    }

    @Test
    void rejectsCyclicLocalImports() throws IOException {
        var root = temporaryDirectory;
        var a = Files.writeString(root.resolve("A.lean"), "import B\n");
        Files.writeString(root.resolve("B.lean"), "import A\n");

        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> LeanModules.dependencyOrder(root, List.of(a))))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("A -> B -> A");
    }

    @Test
    void rejectsCollidingModuleNames() throws IOException {
        var dotted = Files.writeString(temporaryDirectory.resolve("A.B.lean"), "example : False := by sorry\n");
        var nested = Files.writeString(
                Files.createDirectories(temporaryDirectory.resolve("A")).resolve("B.lean"),
                "example : True := trivial\n");

        assertThat(org.assertj.core.api.Assertions.catchThrowable(
                        () -> LeanModules.dependencyOrder(temporaryDirectory, List.of(nested))))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Multiple Lean sources map to module A.B")
                .hasMessageContaining(dotted.getFileName().toString())
                .hasMessageContaining(temporaryDirectory.relativize(nested).toString());
    }

    @ParameterizedTest
    @CsvSource({
        "Linux, amd64, linux",
        "Linux, arm64, linux_aarch64",
        "Mac OS X, x86_64, darwin",
        "Mac OS X, arm64, darwin_aarch64",
        "Windows 11, amd64, windows"
    })
    void resolvesPlatformArchives(String os, String arch, String classifier) {
        var distribution = LeanDistribution.forPlatform(os, arch);
        assertThat(distribution.classifier()).isEqualTo(classifier);
        assertThat(distribution.extension()).isEqualTo("zip");
        assertThat(distribution.fileName(LeanDistribution.VERSION))
                .isEqualTo("lean-" + LeanDistribution.VERSION + "-" + classifier + ".zip");
        assertThat(distribution.dependencyNotation(LeanDistribution.VERSION))
                .isEqualTo("leanprover:lean4:" + LeanDistribution.VERSION + ":" + classifier + "@zip");
    }

    @Test
    void buildsReleaseDownloadUrls() {
        var distribution = LeanDistribution.forPlatform("Linux", "amd64");
        assertThat(distribution
                        .downloadUri(LeanDistribution.DEFAULT_DOWNLOAD_BASE_URL, LeanDistribution.VERSION)
                        .toString())
                .isEqualTo("https://github.com/leanprover/lean4/releases/download/" + "v" + LeanDistribution.VERSION
                        + "/lean-" + LeanDistribution.VERSION + "-linux.zip");
    }

    @ParameterizedTest
    @CsvSource({"Linux, amd64, lean", "Mac OS X, arm64, lean", "Windows 11, amd64, lean.exe"})
    void selectsLauncherByPlatformRatherThanArchiveType(String os, String arch, String executable) {
        var distribution = LeanDistribution.forPlatform(os, arch);
        assertThat(distribution.launcher(Path.of("installation")))
                .isEqualTo(Path.of("installation", "bin", executable));
    }
}
