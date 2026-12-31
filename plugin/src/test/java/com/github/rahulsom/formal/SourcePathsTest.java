package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class SourcePathsTest {
    @TempDir
    Path root;

    @ParameterizedTest
    @CsvSource({"Stock.tla,stock.tla", "Models/Stock.tla,models/Stock.tla"})
    void retainsDistinctEntrySpellings(String firstName, String secondName) throws IOException {
        var first = root.resolve(firstName);
        Files.createDirectories(first.getParent());
        Files.writeString(first, "first");
        var second = root.resolve(secondName);
        assumeTrue(!Files.exists(second));
        Files.createDirectories(second.getParent());
        Files.writeString(second, "second");
        var paths = new SourcePaths();
        assertThat(paths.canonical(first).toString()).isEqualTo(first.toString());
        assertThat(paths.canonical(second).toString()).isEqualTo(second.toString());
        assertThat(paths.canonical(first).toString())
                .isNotEqualTo(paths.canonical(second).toString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resolvesCanonicallyEquivalentDottedINames(boolean decomposed) throws IOException {
        var model = root.resolve(decomposed ? "I\u0307.tla" : "\u0130.tla");
        var alias = root.resolve(decomposed ? "\u0130.tla" : "I\u0307.tla");
        Files.writeString(model, "module");
        assumeTrue(Files.exists(alias));
        var paths = new SourcePaths();
        assertThat(paths.canonical(alias).toString())
                .isEqualTo(paths.canonical(model).toString());
    }
}
