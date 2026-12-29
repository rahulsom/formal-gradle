package io.github.rahulsom.formal.support;

import java.io.BufferedReader;
import java.io.Reader;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Reads header-based TSV tables, including Alloy and Allium states and Lean cases.
 * Cells retain their text, including empty trailing cells; literal tabs and newlines inside cells are unsupported.
 */
public final class StateTable {
    private StateTable() {}

    /**
     * Reads all rows and closes the UTF-8 input file.
     *
     * @param path the state table
     * @param requiredVariables columns that the header must contain
     * @return immutable rows in file order
     */
    public static List<Map<String, String>> read(Path path, List<String> requiredVariables) {
        try (var states = stream(path, requiredVariables)) {
            return states.toList();
        }
    }

    /**
     * Reads all rows without closing the caller's reader.
     *
     * @param reader the table input
     * @param requiredVariables columns that the header must contain
     * @return immutable rows in input order
     */
    public static List<Map<String, String>> read(Reader reader, List<String> requiredVariables) {
        return states(StateStreams.buffer(reader), requiredVariables).toList();
    }

    /**
     * Opens a lazy stream of rows; close the returned stream to release the file.
     * The header is validated immediately, and rows are validated as they are consumed.
     *
     * @param path the UTF-8 state table
     * @param requiredVariables columns that the header must contain
     * @return a sequential stream of immutable rows
     */
    public static Stream<Map<String, String>> stream(Path path, List<String> requiredVariables) {
        return StateStreams.open(path, reader -> states(reader, requiredVariables));
    }

    /**
     * Opens a typed stream from a source-relative Alloy, Allium, or Lean specification. Close it after use.
     * @param language {@code alloy}, {@code allium}, or {@code lean}
     * @param specification a source-relative specification path
     * @param requiredColumns columns that the header must contain
     * @param binding the typed row mapper
     * @param <T> the bound row type
     * @return a sequential stream in table order
     */
    public static <T> Stream<T> stream(
            String language, String specification, List<String> requiredColumns, Function<StateValues, T> binding) {
        String extension = switch (language) {
            case "alloy" -> ".als";
            case "allium" -> ".allium";
            case "lean" -> ".lean";
            default -> throw new IllegalArgumentException("Unsupported state table language: " + language);
        };
        Path relative = Path.of(specification);
        if (relative.isAbsolute()
                || relative.startsWith("..")
                || !relative.normalize().equals(relative)
                || !specification.endsWith(extension)) {
            throw new IllegalArgumentException("Expected a source-relative " + extension + " path: " + specification);
        }
        String name = relative.getFileName().toString();
        Path tablePath = language.equals("lean")
                ? relative.resolve("verification.log")
                : relative.resolveSibling(name.substring(0, name.length() - extension.length()) + ".states.tsv");
        Path table = StateExports.directory(language).resolve(tablePath);
        return stream(table, requiredColumns, binding);
    }

    /**
     * Opens a typed stream from an explicit table path. Close it after use.
     * @param path the UTF-8 state table
     * @param requiredColumns columns that the header must contain
     * @param binding the typed row mapper
     * @param <T> the bound row type
     * @return a sequential stream in table order
     */
    public static <T> Stream<T> stream(Path path, List<String> requiredColumns, Function<StateValues, T> binding) {
        return stream(path, requiredColumns).map(values -> {
            try {
                return binding.apply(new StateValues(values, false));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(path + ": " + e.getMessage(), e);
            }
        });
    }

    /**
     * Decodes a JSON array containing only strings, rejecting trailing content.
     *
     * @param value a JSON string array
     * @return the decoded immutable list
     */
    public static List<String> stringList(String value) {
        return StringValues.list(value);
    }

    private static Stream<Map<String, String>> states(BufferedReader reader, List<String> requiredVariables) {
        var header = StateStreams.line(reader);
        if (header == null) {
            throw new IllegalArgumentException("Empty model table");
        }
        var columns = List.of(header.split("\t", -1));
        if (columns.stream().anyMatch(String::isBlank)
                || new HashSet<>(columns).size() != columns.size()
                || !columns.containsAll(requiredVariables)) {
            throw new IllegalArgumentException("Invalid model columns: " + columns + "; expected " + requiredVariables);
        }
        var lineNumber = new long[] {1};
        return StateStreams.states(
                () -> {
                    var line = StateStreams.line(reader);
                    if (line == null) {
                        return null;
                    }
                    lineNumber[0]++;
                    var values = line.split("\t", -1);
                    if (values.length != columns.size()) {
                        throw new IllegalArgumentException("Incomplete model row at line " + lineNumber[0]
                                + ": expected " + columns.size() + " cells, got " + values.length);
                    }
                    var row = new LinkedHashMap<String, String>();
                    for (var i = 0; i < values.length; i++) {
                        row.put(columns.get(i), values[i]);
                    }
                    return row;
                },
                requiredVariables);
    }
}
