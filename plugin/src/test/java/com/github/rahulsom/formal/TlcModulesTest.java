package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TlcModulesTest {
    @TempDir
    Path root;

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void doesNotReadHeadersFromNamedPipes() throws Exception {
        var pipe = root.resolve("Counter.tla");
        assertThat(new ProcessBuilder("mkfifo", pipe.toString()).start().waitFor())
                .isZero();
        var reader = Executors.newSingleThreadExecutor();
        var result = reader.submit(() -> new TlcModules().resolve(pipe));
        try {
            assertThat(result.get(2, TimeUnit.SECONDS).argument()).isEqualTo("Counter.tla");
        } finally {
            var unblock = result.isDone() ? null : new ProcessBuilder("dd", "if=/dev/null", "of=" + pipe).start();
            try {
                reader.shutdownNow();
                assertThat(reader.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                if (unblock != null) {
                    unblock.destroyForcibly();
                    unblock.waitFor(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"----\nMODULE Example\n", "----\tMODULE Example\n", "----\r\nMODULE Example\r\n"})
    void ignoresPreambleProseBeforeTheOpeningToken(String preamble) throws IOException {
        var model = Files.writeString(root.resolve("counter.tla"), preamble + "---- MODULE\nCounter ----\n====\n");
        assertThat(TlcModules.name(model)).isEqualTo("Counter");
    }

    @Test
    void retainsDistinctCaseOnlyHardLinkSpellings() throws IOException {
        var model = Files.writeString(root.resolve("Counter.tla"), "---- MODULE Counter ----\n====\n");
        var alias = root.resolve("counter.tla");
        assumeTrue(!Files.exists(alias));
        Files.createLink(alias, model);
        assertThat(new TlcModules().resolve(alias).argument()).isEqualTo("counter.tla");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"Counter", "(* comment *)Counter", "(* outer (* nested *) *)\nCounter", "\\* comment\nCounter"})
    void readsModuleNamesAfterLexerTrivia(String name) throws IOException {
        var model = Files.writeString(root.resolve("counter.tla"), "---- MODULE" + name + " ----\n====\n");
        assertThat(TlcModules.name(model)).isEqualTo("Counter");
    }

    @ParameterizedTest
    @ValueSource(strings = {"no header", "---- MODULE (* unfinished", "---- MODULE 123 ----"})
    void rejectsMalformedHeaders(String source) throws IOException {
        var model = Files.writeString(root.resolve("counter.tla"), source);
        assertThat(TlcModules.name(model)).isNull();
    }

    @Test
    void retainsRequestedSpellingWhenNameExtractionFails() throws IOException {
        Files.writeString(root.resolve("counter.tla"), "no header");
        var requested = root.resolve("Counter.tla");
        assumeTrue(Files.exists(requested));
        assertThat(new TlcModules().resolve(requested).argument()).isEqualTo("Counter.tla");
    }

    @Test
    void resolvesTheArgumentOncePerModuleInABatch() throws IOException {
        var model = Files.writeString(root.resolve("counter.tla"), "---- MODULE Counter ----\n====\n");
        assumeTrue(Files.exists(root.resolve("Counter.tla")));
        var modules = new TlcModules();
        assertThat(modules.resolve(model).argument()).isEqualTo("Counter.tla");
        Files.writeString(model, "no header");
        assertThat(modules.resolve(model).argument()).isEqualTo("Counter.tla");
    }
}
