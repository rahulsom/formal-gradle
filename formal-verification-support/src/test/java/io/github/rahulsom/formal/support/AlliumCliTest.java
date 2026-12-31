package io.github.rahulsom.formal.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AlliumCliTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(
            strings = {
                /* language=JSON */ """
                    {"diagnostics":[{"severity":"error"}]}\
                    """,
                /* language=JSON */ """
                    {"diagnostics":[{"severity":"Error"}]}\
                    """,
                /* language=JSON */ """
                    {"findings":[{"reason":"cycle"}]}\
                    """,
                /* language=JSON */ """
                    {"diagnostics":{}}\
                    """,
                "[]",
                "{} {}",
                "{",
                /* language=JSON */ """
                    {"module":1,"module":2}\
                    """
            })
    void rejectsErrorsFindingsAndMalformedReportsEvenOnZeroExit(String json) throws Exception {
        var report = Files.writeString(directory.resolve("result.json"), json);
        assertThatThrownBy(() -> AlliumCli.readReport(report, 0)).isInstanceOf(IOException.class);
    }

    @Test
    void preservesAstAndAllowsWarningsButRejectsProcessFailures() throws Exception {
        var report = Files.writeString(directory.resolve("parse.json"), /* language=JSON */ """
                    {"module":{"declarations":[true,null,7,"name"]},"diagnostics":[{"severity":"warning"}]}\
                    """);
        assertThat(AlliumCli.readReport(report, 0).containsKey("module")).isTrue();
        assertThatThrownBy(() -> AlliumCli.readReport(report, 1)).isInstanceOf(IOException.class);
    }

    @Test
    void refusesAnAmbiguousExecutableInsteadOfChoosingAStaleVersion() throws Exception {
        assertThatThrownBy(() -> AlliumCli.findExecutable(directory)).isInstanceOf(IOException.class);
        var first = Files.writeString(
                Files.createDirectories(directory.resolve("first")).resolve("allium"), "");
        assertThat(AlliumCli.findExecutable(directory)).isEqualTo(first);
        Files.writeString(Files.createDirectories(directory.resolve("second")).resolve("allium.exe"), "");
        assertThatThrownBy(() -> AlliumCli.findExecutable(directory)).isInstanceOf(IOException.class);
    }
}
