package io.github.rahulsom.formal.support;

import java.io.BufferedReader;
import java.io.Reader;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Reads TLC 1.7.4 plain-text state dumps with numbered states and variable assignments.
 * Quoted scalar strings are decoded; other values retain their TLC notation.
 * This reads dump structure, not the complete TLA+ value grammar.
 */
public final class TlcStates {
    private static final Pattern HEADER = Pattern.compile("State [0-9]+:");
    private static final Pattern VARIABLE = Pattern.compile("^(?:/\\\\ )?([A-Za-z_][A-Za-z_0-9]*) = (.*)$");

    private TlcStates() {}

    /**
     * Reads every state and closes the UTF-8 input file.
     *
     * @param path the TLC state dump
     * @param requiredVariables variables that every state must contain
     * @return immutable states in dump order
     */
    public static List<Map<String, String>> read(Path path, List<String> requiredVariables) {
        try (var states = stream(path, requiredVariables)) {
            return states.toList();
        }
    }

    /**
     * Reads every state without closing the caller's reader.
     *
     * @param reader the dump input
     * @param requiredVariables variables that every state must contain
     * @return immutable states in dump order
     */
    public static List<Map<String, String>> read(Reader reader, List<String> requiredVariables) {
        return states(StateStreams.buffer(reader), requiredVariables).toList();
    }

    /**
     * Opens a lazy stream of states; close the returned stream to release the file.
     * Empty dumps and incomplete states fail when encountered during traversal.
     *
     * @param path the UTF-8 TLC state dump
     * @param requiredVariables variables that every consumed state must contain
     * @return a sequential stream of immutable states
     */
    public static Stream<Map<String, String>> stream(Path path, List<String> requiredVariables) {
        return StateStreams.open(path, reader -> states(reader, requiredVariables));
    }

    /**
     * Decodes a flat TLC tuple of strings, including wrapped lines and JSON-compatible escapes.
     * Nested tuples and non-string elements are unsupported.
     *
     * @param value a value such as {@code <<"a", "b">>}
     * @return the decoded immutable string list
     */
    public static List<String> stringTuple(String value) {
        var tuple = value.strip();
        if (!tuple.startsWith("<<") || !tuple.endsWith(">>")) {
            throw new IllegalArgumentException("Expected a TLC string tuple: " + value);
        }
        return StringValues.list("[" + tuple.substring(2, tuple.length() - 2) + "]");
    }

    private static Stream<Map<String, String>> states(BufferedReader reader, List<String> requiredVariables) {
        var parser = new Parser(reader);
        return StateStreams.states(parser::next, requiredVariables);
    }

    private static final class Parser {
        private final BufferedReader reader;
        private String pendingHeader;
        private long lineNumber;

        private Parser(BufferedReader reader) {
            this.reader = reader;
        }

        private String line() {
            var value = StateStreams.line(reader);
            if (value != null) {
                lineNumber++;
            }
            return value;
        }

        private Map<String, String> next() {
            var header = pendingHeader;
            pendingHeader = null;
            if (header == null) {
                do {
                    header = line();
                } while (header != null && header.isBlank());
            }
            if (header == null) {
                return null;
            }
            if (!HEADER.matcher(header).matches()) {
                throw malformed("Expected a numbered state header");
            }
            var state = new LinkedHashMap<String, String>();
            String name = null;
            var value = new StringBuilder();
            for (var text = line(); text != null; text = line()) {
                if (HEADER.matcher(text).matches()) {
                    pendingHeader = text;
                    break;
                }
                if (text.isBlank()) {
                    continue;
                }
                var variable = VARIABLE.matcher(text);
                if (variable.matches()) {
                    put(state, name, value.toString());
                    name = variable.group(1);
                    value.setLength(0);
                    value.append(variable.group(2));
                } else if (name == null || text.startsWith("/\\") || text.startsWith("State ")) {
                    throw malformed("Expected a variable assignment");
                } else {
                    value.append('\n').append(text.strip());
                }
            }
            put(state, name, value.toString());
            return state;
        }

        private void put(Map<String, String> state, String name, String raw) {
            if (name == null) {
                return;
            }
            var value = raw.strip();
            if (value.isEmpty()) {
                throw malformed("Empty value for " + name);
            }
            var scalar = value.startsWith("\"") ? StringValues.scalar(value) : value;
            if (state.putIfAbsent(name, scalar) != null) {
                throw malformed("Duplicate variable " + name);
            }
        }

        private IllegalArgumentException malformed(String reason) {
            return new IllegalArgumentException(reason + " near TLC dump line " + lineNumber);
        }
    }
}
