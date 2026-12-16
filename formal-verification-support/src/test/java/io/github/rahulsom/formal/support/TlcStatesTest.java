package io.github.rahulsom.formal.support;

import static org.junit.jupiter.api.Assertions.*;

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
        var input = "State 1:\r\n/\\ scenario = \"mixed\"\r\n"
                + "/\\ author = \"a\\\"b\\\\c\"\r\n"
                + "/\\ files = <<\"build.gradle\",\r\n   \"path, with spaces.java\">>\r\n"
                + "/\\ goFix = FALSE\r\n";
        var dump = directory.resolve("fixture.dump");
        Files.writeString(dump, input);
        var states = TlcStates.read(dump, List.of("scenario", "author", "files", "goFix"));
        assertEquals(1, states.size());
        assertEquals("a\"b\\c", states.get(0).get("author"));
        assertEquals("FALSE", states.get(0).get("goFix"));
        assertEquals(
                List.of("build.gradle", "path, with spaces.java"),
                TlcStates.stringTuple(states.get(0).get("files")));
        assertThrows(UnsupportedOperationException.class, () -> states.get(0).put("extra", "value"));
    }

    @Test
    void readsUnprefixedSingleVariableStates() {
        var states = TlcStates.read(new StringReader("State 1:\nn = 0\n\nState 2:\nn = 1\n"), List.of("n"));
        assertEquals(
                List.of("0", "1"), states.stream().map(state -> state.get("n")).toList());
    }

    @Test
    void streamsWithoutParsingTheWholeDump() throws Exception {
        var dump = directory.resolve("lazy.dump");
        Files.writeString(dump, "State 1:\n/\\ name = \"valid\"\nState 2:\n/\\ other = TRUE\n");
        try (var states = TlcStates.stream(dump, List.of("name"))) {
            assertEquals("valid", states.findFirst().orElseThrow().get("name"));
        }
        assertThrows(IllegalArgumentException.class, () -> TlcStates.read(dump, List.of("name")));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "garbage",
                "State 1:\n",
                "State 1:\n/\\ other = TRUE\n",
                "State 1:\n/\\ name = TRUE\n/\\ name = FALSE\n",
                "State 1:\n/\\ name = \"unterminated\n"
            })
    void rejectsEmptyMalformedOrIncompleteStates(String input) {
        assertThrows(IllegalArgumentException.class, () -> TlcStates.read(new StringReader(input), List.of("name")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not a tuple", "<<42>>", "<<TRUE>>", "<<\"unterminated>>", "<<\"ok\">> trailing"})
    void rejectsUnsupportedOrMalformedTuples(String value) {
        assertThrows(IllegalArgumentException.class, () -> TlcStates.stringTuple(value));
    }

    @Test
    void decodesEmptyAndEscapedStringTuples() {
        assertEquals(List.of(), TlcStates.stringTuple("<<>>"));
        assertEquals(List.of("a\"b", "c\\d"), TlcStates.stringTuple("<<\"a\\\"b\", \"c\\\\d\">>"));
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
            assertEquals("TRUE", state.text("quoted"));
            assertTrue(state.bool("active"));
            assertEquals(-7, state.integer("count"));
            assertEquals(List.of(-2, 0, 9), state.integers("widths"));
            assertEquals(List.of(), state.integers("empty"));
            assertThrows(IllegalArgumentException.class, () -> state.bool("quoted"));
            assertThrows(IllegalArgumentException.class, () -> state.text("active"));
            return state.integer("count");
        })) {
            assertEquals(List.of(-7), states.toList());
        }
        assertThrows(IllegalArgumentException.class, () -> TlcStates.integerTuple("<<2147483648>>"));
        assertThrows(IllegalArgumentException.class, () -> TlcStates.integerTuple("<<\"2\">>"));
    }

    @Test
    void resolvesNestedModuleExportsAndRejectsTraversal() {
        assertEquals(
                directory.resolve("inventory/Stock.states.dump"),
                TlcStates.dumpPath(directory, Path.of("inventory/Stock.tla")));
        assertThrows(IllegalArgumentException.class, () -> TlcStates.dumpPath(directory, Path.of("../Stock.tla")));
        assertThrows(
                IllegalArgumentException.class, () -> TlcStates.dumpPath(directory, directory.resolve("Stock.tla")));
    }
}
