package io.github.rahulsom.formal.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TlcStatesTest {
    @TempDir
    Path directory;

    @Test
    void readsWrappedTuplesAndDecodesEscapedScalarStrings() throws Exception {
        var input = """
            State 1:\r
            /\\ scenario = "mixed"\r
            /\\ author = "a\\\"b\\\\c"\r
            /\\ files = <<"build.gradle",\r
               "path, with spaces.java">>\r
            /\\ goFix = FALSE\r
            """;
        var dump = directory.resolve("fixture.dump");
        Files.writeString(dump, input);
        var states = TlcStates.read(dump, List.of("scenario", "author", "files", "goFix"));
        assertThat(states).hasSize(1);
        assertThat(states.get(0).get("author")).isEqualTo("a\"b\\c");
        assertThat(states.get(0).get("goFix")).isEqualTo("FALSE");
        assertThat(TlcStates.stringTuple(states.get(0).get("files")))
                .isEqualTo(List.of("build.gradle", "path, with spaces.java"));
        assertThatThrownBy(() -> states.get(0).put("extra", "value")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void readsUnprefixedSingleVariableStates() {
        var states = TlcStates.read(new StringReader("State 1:\nn = 0\n\nState 2:\nn = 1\n"), List.of("n"));
        assertThat(states.stream().map(state -> state.get("n")).toList()).isEqualTo(List.of("0", "1"));
    }

    @Test
    void selectsCompletedStatesFromAFile() throws Exception {
        var path = directory.resolve("completed.dump");
        Files.writeString(path, """
                State 1:
                /\\ phase = "idle"
                /\\ passed = FALSE
                State 2:
                /\\ phase = "done"
                /\\ passed = TRUE
                """);
        // tag::tlc-stream[]
        try (var states = TlcStates.stream(path, List.of("phase", "passed"))) {
            var completed =
                    states.filter(state -> state.get("phase").equals("done")).toList();
            assertThat(completed)
                    .singleElement()
                    .satisfies(state -> assertThat(state.get("passed")).isEqualTo("TRUE"));
        }
        // end::tlc-stream[]
    }

    @Test
    void streamsWithoutParsingTheWholeDump() throws Exception {
        var dump = directory.resolve("lazy.dump");
        Files.writeString(dump, """
            State 1:
            /\\ name = "valid"
            State 2:
            /\\ other = TRUE
            """);
        try (var states = TlcStates.stream(dump, List.of("name"))) {
            assertThat(states.findFirst().orElseThrow().get("name")).isEqualTo("valid");
        }
        assertThatThrownBy(() -> TlcStates.read(dump, List.of("name"))).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "garbage",
                "State 1:\n",
                "State 1:\n/\\ other = TRUE\n",
                "State 1:\n/\\ name = TRUE\n/\\ name = FALSE\n",
                """
                    State 1:
                    /\\ name = "unterminated
                    """
            })
    void rejectsEmptyMalformedOrIncompleteStates(String input) {
        assertThatThrownBy(() -> TlcStates.read(new StringReader(input), List.of("name")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not a tuple", "<<42>>", "<<TRUE>>", "<<\"unterminated>>", "<<\"ok\">> trailing"})
    void rejectsUnsupportedOrMalformedTuples(String value) {
        assertThatThrownBy(() -> TlcStates.stringTuple(value)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void decodesEmptyAndEscapedStringTuples() {
        assertThat(TlcStates.stringTuple("<<>>")).isEqualTo(List.of());
        assertThat(TlcStates.stringTuple("<<\"a\\\"b\", \"c\\\\d\">>")).isEqualTo(List.of("a\"b", "c\\d"));
    }

    @Test
    void bindsRawValuesAndPreservesQuotedTypes() throws Exception {
        var dump = directory.resolve("typed.dump");
        Files.writeString(dump, """
                State 1:
                /\\ quoted = "TRUE"
                /\\ active = TRUE
                /\\ count = -7
                /\\ widths = <<-2,
                    0, 9>>
                /\\ empty = <<>>
                """);
        try (var states = TlcStates.stream(dump, List.of("quoted", "active", "count", "widths", "empty"), state -> {
            assertThat(state.text("quoted")).isEqualTo("TRUE");
            assertThat(state.bool("active")).isTrue();
            assertThat(state.integer("count")).isEqualTo(-7);
            assertThat(state.integers("widths")).isEqualTo(List.of(-2, 0, 9));
            assertThat(state.integers("empty")).isEqualTo(List.of());
            assertThatThrownBy(() -> state.bool("quoted")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> state.text("active")).isInstanceOf(IllegalArgumentException.class);
            return state.integer("count");
        })) {
            assertThat(states.toList()).isEqualTo(List.of(-7));
        }
        assertThatThrownBy(() -> TlcStates.integerTuple("<<2147483648>>")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TlcStates.integerTuple("<<\"2\">>")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void filtersBeforeDecodingBindingFields() throws Exception {
        var dump = Files.writeString(directory.resolve("filtered.dump"), """
                State 1:
                /\\ selected = FALSE
                /\\ count = "not an integer"
                State 2:
                /\\ selected = TRUE
                /\\ count = 7
                """);
        try (var states = TlcStates.streamWhere(
                dump, List.of("selected", "count"), state -> state.bool("selected"), state -> state.integer("count"))) {
            assertThat(states.toList()).containsExactly(7);
        }
    }

    @Test
    void resolvesScenarioExportsAndRejectsInvalidPaths() {
        assertThat(TlcStates.counterexamplePath(directory, Path.of("inventory/Stock/Unlocked.counterexample.cfg")))
                .isEqualTo(directory.resolve("inventory/Stock/Unlocked.counterexample.dump"));
        assertThatThrownBy(() -> TlcStates.counterexamplePath(directory, Path.of("../Unlocked.counterexample.cfg")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TlcStates.counterexamplePath(directory, Path.of("Stock.cfg")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resolvesNestedModuleExportsAndRejectsTraversal() {
        assertThat(TlcStates.dumpPath(directory, Path.of("inventory/Stock.tla")))
                .isEqualTo(directory.resolve("inventory/Stock.states.dump"));
        assertThatThrownBy(() -> TlcStates.dumpPath(directory, Path.of("../Stock.tla")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TlcStates.dumpPath(directory, directory.resolve("Stock.tla")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
