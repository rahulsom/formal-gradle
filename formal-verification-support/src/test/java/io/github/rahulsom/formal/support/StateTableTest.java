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

class StateTableTest {
    @TempDir
    Path directory;

    @Test
    void preservesEmptyFieldsAndFixtureLists() throws Exception {
        var table = directory.resolve("fixture.tsv");
        Files.writeString(
                table, "scenario\tfiles\tbranch\n" + "mixed\t[\"build.gradle\",\"path, with spaces.java\"]\t\n");
        var states = StateTable.read(table, List.of("scenario", "files", "branch"));
        assertEquals(1, states.size());
        assertEquals("", states.get(0).get("branch"));
        assertEquals(
                List.of("build.gradle", "path, with spaces.java"),
                StateTable.stringList(states.get(0).get("files")));
        assertThrows(UnsupportedOperationException.class, () -> states.get(0).put("extra", "value"));
    }

    @Test
    void streamsWithoutParsingLaterMalformedRows() throws Exception {
        var table = directory.resolve("lazy.tsv");
        Files.writeString(table, "name\tpassed\nfirst\tTRUE\nmissing\n");
        try (var states = StateTable.stream(table, List.of("name"))) {
            assertEquals("first", states.findFirst().orElseThrow().get("name"));
        }
        assertThrows(IllegalArgumentException.class, () -> StateTable.read(table, List.of("name")));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "name\n",
                "other\nvalue\n",
                "name\tname\na\tb\n",
                "name\t\na\tb\n",
                "name\tpassed\nvalue\n",
                "name\nvalue\textra\n"
            })
    void rejectsEmptyMalformedOrIncompleteTables(String input) {
        assertThrows(IllegalArgumentException.class, () -> StateTable.read(new StringReader(input), List.of("name")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not a list", "[42]", "null", "[\"unterminated]", "[\"ok\"] true", "[null]"})
    void rejectsUnsupportedOrMalformedLists(String value) {
        assertThrows(IllegalArgumentException.class, () -> StateTable.stringList(value));
    }

    @Test
    void decodesEmptyAndEscapedStringLists() {
        assertEquals(List.of(), StateTable.stringList("[]"));
        assertEquals(List.of("a\"b", "c\\d"), StateTable.stringList("[\"a\\\"b\", \"c\\\\d\"]"));
    }

    @Test
    void decodesTypedTsvCellsAndReportsTheInvalidColumn() throws Exception {
        var table = directory.resolve("typed.tsv");
        Files.writeString(table, "literal\tcount\tids\tactive\nTRUE\t-3\t[]\tFALSE\n");
        var columns = List.of("literal", "count", "ids", "active");
        try (var rows = StateTable.stream(table, columns, values -> {
            assertEquals("TRUE", values.text("literal"));
            assertEquals(-3, values.integer("count"));
            assertEquals(List.of(), values.integers("ids"));
            return values.bool("active");
        })) {
            assertEquals(List.of(false), rows.toList());
        }
        try (var rows = StateTable.stream(table, columns, values -> values.bool("count"))) {
            var failure = assertThrows(IllegalArgumentException.class, rows::toList);
            assertTrue(failure.getMessage().contains("typed.tsv"));
            assertTrue(failure.getMessage().contains("count"));
        }
    }
}
