package io.github.rahulsom.formal.support;

import static org.junit.jupiter.api.Assertions.*;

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
                "{\"diagnostics\":[{\"severity\":\"error\"}]}",
                "{\"diagnostics\":[{\"severity\":\"Error\"}]}",
                "{\"findings\":[{\"reason\":\"cycle\"}]}",
                "{\"diagnostics\":{}}",
                "[]",
                "{} {}",
                "{",
                "{\"module\":1,\"module\":2}"
            })
    void rejectsErrorsFindingsAndMalformedReportsEvenOnZeroExit(String json) throws Exception {
        var report = Files.writeString(directory.resolve("result.json"), json);
        assertThrows(IOException.class, () -> AlliumCli.readReport(report, 0));
    }

    @Test
    void preservesAstAndAllowsWarningsButRejectsProcessFailures() throws Exception {
        var report = Files.writeString(
                directory.resolve("parse.json"),
                "{\"module\":{\"declarations\":[true,null,7,\"name\"]},\"diagnostics\":[{\"severity\":\"warning\"}]}");
        assertTrue(AlliumCli.readReport(report, 0).containsKey("module"));
        assertThrows(IOException.class, () -> AlliumCli.readReport(report, 1));
    }

    @Test
    void refusesAnAmbiguousExecutableInsteadOfChoosingAStaleVersion() throws Exception {
        assertThrows(IOException.class, () -> AlliumCli.findExecutable(directory));
        var first = Files.writeString(
                Files.createDirectories(directory.resolve("first")).resolve("allium"), "");
        assertEquals(first, AlliumCli.findExecutable(directory));
        Files.writeString(Files.createDirectories(directory.resolve("second")).resolve("allium.exe"), "");
        assertThrows(IOException.class, () -> AlliumCli.findExecutable(directory));
    }
}
