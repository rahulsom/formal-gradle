package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;
import org.gradle.api.GradleException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LegacyTlapsTest {
    @ParameterizedTest
    @ValueSource(strings = {"../../tools/tlapm", "./tlapm", "tools/tlapm"})
    void resolvesRelativeExecutablesFromTheOriginalModuleDirectory(String executable) {
        var sources = Path.of("sources").toAbsolutePath();
        var original = sources.resolve("nested");
        assertThat(LegacyTlaps.resolveLauncher(List.of(executable), original, sources, Path.of("staged")))
                .containsExactly(original.resolve(executable).normalize().toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"+", "+examples", "+nested/library"})
    void preservesStandardLibraryRelativeIncludes(String include) {
        var sources = Path.of("sources").toAbsolutePath();
        var launcher = List.of("tlapm", "-I", include, "-I=" + include);
        assertThat(LegacyTlaps.resolveLauncher(launcher, sources, sources, Path.of("staged")))
                .isEqualTo(launcher);
    }

    @ParameterizedTest
    @ValueSource(strings = {"separate", "equals", "absolute"})
    void resolvesIncludePathsFromTheOriginalModuleDirectory(String syntax) {
        var original = Path.of("sources", "nested").toAbsolutePath();
        var include = original.resolve("../../external").normalize();
        var option = syntax.equals("absolute") ? include.toString() : "../../external";
        var launcher = syntax.equals("equals") ? List.of("tlapm", "-I=" + option) : List.of("tlapm", "-I", option);
        assertThat(LegacyTlaps.resolveLauncher(
                        launcher,
                        original,
                        original.getParent(),
                        Path.of("staged").toAbsolutePath()))
                .isEqualTo(
                        syntax.equals("equals")
                                ? List.of("tlapm", "-I=" + include)
                                : List.of("tlapm", "-I", include.toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"separate", "equals", "absolute"})
    void usesStagedCopiesForIncludeDirectoriesInsideTheSourceTree(String syntax) {
        var sources = Path.of("sources").toAbsolutePath();
        var original = sources.resolve("nested");
        var staged = Path.of("reports", "sources").toAbsolutePath();
        var option = syntax.equals("absolute") ? sources.resolve("imports").toString() : "../imports";
        var launcher = syntax.equals("equals") ? List.of("tlapm", "-I=" + option) : List.of("tlapm", "-I", option);
        var include = staged.resolve("imports").toString();
        assertThat(LegacyTlaps.resolveLauncher(launcher, original, sources, staged))
                .isEqualTo(
                        syntax.equals("equals") ? List.of("tlapm", "-I=" + include) : List.of("tlapm", "-I", include));
    }

    @ParameterizedTest
    @ValueSource(strings = {"--summary", "-N", "--noproving", "--toolbox", "--line", "--line=5"})
    void rejectsProofSkippingLauncherOptions(String option) {
        assertThatThrownBy(() -> LegacyTlaps.prove(
                        List.of("tlapm", option), Path.of("Proof.tla"), Path.of("reports"), null, null))
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("remove proof-skipping launcher options");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "0", "123"})
    void acceptsCompleteModuleSummaries(String count) {
        assertThat(LegacyTlaps.completeSummary(
                        "---- summary of module \"Proof\" ----\n  obligations_count = " + count
                                + "\n====\nDiagnostics after summary\n",
                        "Proof"))
                .isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "missing_proofs_count = 1",
                "omitted_proofs_count = 1",
                "missing_proofs_count = 12",
                "suppressed_obligations_count = 1"
            })
    void rejectsIncompleteProofsEvenWhenTheProcessExitsSuccessfully(String problem) {
        assertThat(LegacyTlaps.completeSummary(
                        "---- summary of module \"Proof\" ----\n  obligations_count = 2\n  " + problem + "\n====\n",
                        "Proof"))
                .isFalse();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "All 2 obligations proved.",
                "---- summary of module \"Other\" ----\n  obligations_count = 1\n====\n",
                "---- summary of module \"Proof\" ----\n  obligations_count = 1\n"
            })
    void requiresACompleteSummaryForTheRequestedModule(String output) {
        assertThat(LegacyTlaps.completeSummary(output, "Proof")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/project \"quoted\"/Proof.tla", "/project \\\"quoted\\\"/Proof.tla"})
    void acceptsProofSuccessWithQuotesInTheDirectory(String path) {
        assertThat(LegacyTlaps.proved(
                        "File \"" + path + "\", line 1, character 1:\n[INFO]: All 1 obligation proved.\n", "Proof"))
                .isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "[INFO]: All 2 obligations proved.\n",
                "[INFO]: All 1 obligation proved.\n",
                "[INFO]: All 0 obligations proved.\n"
            })
    void requiresAnExplicitProofSuccess(String output) {
        assertThat(LegacyTlaps.proved("File \"/proofs/Proof.tla\", line 1, character 1:\n" + output, "Proof"))
                .isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "[ERROR]: 1/2 obligations failed.",
                "unrelated output",
                "All 2 obligations proved.",
                "File \"/proofs/Imported.tla\", line 1, character 1:\n[INFO]: All 0 obligation proved.\n"
            })
    void rejectsMissingOrFailedProofResults(String output) {
        assertThat(LegacyTlaps.proved(output, "Proof")).isFalse();
    }
}
