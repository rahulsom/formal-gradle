package io.github.rahulsom.formal.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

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
        Files.writeString(table, """
                    scenario\tfiles\tbranch
                    mixed\t["build.gradle","path, with spaces.java"]\t
                    """);
        var states = StateTable.read(table, List.of("scenario", "files", "branch"));
        assertThat(states).hasSize(1);
        assertThat(states.get(0).get("branch")).isEqualTo("");
        assertThat(StateTable.stringList(states.get(0).get("files")))
                .isEqualTo(List.of("build.gradle", "path, with spaces.java"));
        assertThatThrownBy(() -> states.get(0).put("extra", "value")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void streamsWithoutParsingLaterMalformedRows() throws Exception {
        var table = directory.resolve("lazy.tsv");
        Files.writeString(table, "name\tpassed\nfirst\tTRUE\nmissing\n");
        try (var states = StateTable.stream(table, List.of("name"))) {
            assertThat(states.findFirst().orElseThrow().get("name")).isEqualTo("first");
        }
        assertThatThrownBy(() -> StateTable.read(table, List.of("name"))).isInstanceOf(IllegalArgumentException.class);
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
        assertThatThrownBy(() -> StateTable.read(new StringReader(input), List.of("name")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not a list", "[42]", "null", "[\"unterminated]", "[\"ok\"] true", "[null]"})
    void rejectsUnsupportedOrMalformedLists(String value) {
        assertThatThrownBy(() -> StateTable.stringList(value)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void decodesEmptyAndEscapedStringLists() {
        assertThat(StateTable.stringList("[]")).isEqualTo(List.of());
        assertThat(StateTable.stringList("[\"a\\\"b\", \"c\\\\d\"]")).isEqualTo(List.of("a\"b", "c\\d"));
    }

    @Test
    void decodesTypedTsvCellsAndReportsTheInvalidColumn() throws Exception {
        var table = directory.resolve("typed.tsv");
        Files.writeString(table, "literal\tcount\tids\tactive\nTRUE\t-3\t[]\tFALSE\n");
        var columns = List.of("literal", "count", "ids", "active");
        try (var rows = StateTable.stream(table, columns, values -> {
            assertThat(values.text("literal")).isEqualTo("TRUE");
            assertThat(values.integer("count")).isEqualTo(-3);
            assertThat(values.integers("ids")).isEqualTo(List.of());
            return values.bool("active");
        })) {
            assertThat(rows.toList()).isEqualTo(List.of(false));
        }
        try (var rows = StateTable.stream(table, columns, values -> values.bool("count"))) {
            var failure = catchThrowable(rows::toList);
            assertThat(failure).isInstanceOf(IllegalArgumentException.class);
            assertThat(failure.getMessage().contains("typed.tsv")).isTrue();
            assertThat(failure.getMessage().contains("count")).isTrue();
        }
    }
}
