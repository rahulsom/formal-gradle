package io.github.rahulsom.formal.support;

import java.io.BufferedReader;
import java.io.Reader;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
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
        return states(StateStreams.buffer(reader), requiredVariables, true).toList();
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
        return StateStreams.open(path, reader -> states(reader, requiredVariables, true));
    }

    /**
     * Decodes a flat TLC tuple of strings, including wrapped lines and JSON-compatible escapes.
     * Nested tuples and non-string elements are unsupported.
     *
     * @param value a value such as {@code <<"a", "b">>}
     * @return the decoded immutable string list
     */
    public static List<String> stringTuple(String value) {
        return StringValues.list(tupleAsArray(value));
    }

    /**
     * Decodes a flat TLC tuple of integers, including empty and wrapped tuples.
     * @param value a value such as {@code <<-1, 2>>}
     * @return the decoded immutable integer list
     */
    public static List<Integer> integerTuple(String value) {
        return StringValues.integers(tupleAsArray(value));
    }

    /**
     * Resolves the dump for a source-relative TLA+ module under an export directory.
     * @param directory the export directory
     * @param module a source-relative path ending in {@code .tla}
     * @return the dump path
     */
    public static Path dumpPath(Path directory, Path module) {
        Path prefix = dumpPrefix(directory, module);
        return prefix.resolveSibling(prefix.getFileName() + ".dump");
    }

    /**
     * Resolves the path prefix passed to TLC's dump option.
     * @param directory the export directory
     * @param module a source-relative path ending in {@code .tla}
     * @return the path before TLC appends the dump extension
     */
    public static Path dumpPrefix(Path directory, Path module) {
        if (module.isAbsolute()
                || module.startsWith("..")
                || !module.normalize().equals(module)
                || !module.toString().endsWith(".tla")) {
            throw new IllegalArgumentException("Expected a source-relative .tla path: " + module);
        }
        String name = module.getFileName().toString();
        return directory.resolve(module.resolveSibling(name.substring(0, name.length() - 4) + ".states"));
    }

    /**
     * Resolves the witness dump for a source-relative expected-counterexample configuration.
     * @param directory the TLC export directory
     * @param configuration a source-relative path ending in {@code .counterexample.cfg}
     * @return the witness dump path
     */
    public static Path counterexamplePath(Path directory, Path configuration) {
        if (configuration.isAbsolute()
                || configuration.startsWith("..")
                || !configuration.normalize().equals(configuration)
                || !configuration.toString().endsWith(".counterexample.cfg")) {
            throw new IllegalArgumentException("Expected a source-relative .counterexample.cfg path: " + configuration);
        }
        String name = configuration.getFileName().toString();
        return directory.resolve(configuration.resolveSibling(name.substring(0, name.length() - 4) + ".dump"));
    }

    /**
     * Opens a typed, ordered witness for an expected invariant violation. Close it after use.
     * @param configuration a source-relative path ending in {@code .counterexample.cfg}
     * @param requiredVariables variables that every witness state must contain
     * @param binding the typed state mapper
     * @param <T> the bound state type
     * @return a sequential stream of witness states from the initial state to the violation
     */
    public static <T> Stream<T> streamCounterexample(
            String configuration, List<String> requiredVariables, Function<TlcState, T> binding) {
        var path = counterexamplePath(StateExports.directory("tlaplus"), Path.of(configuration));
        return stream(path, requiredVariables, binding);
    }

    /**
     * Opens a typed stream for a source-relative TLA+ module. Close it after use.
     * @param module a source-relative path ending in {@code .tla}
     * @param requiredVariables variables that every consumed state must contain
     * @param binding the typed state mapper
     * @param <T> the bound state type
     * @return a sequential stream in dump order
     */
    public static <T> Stream<T> stream(String module, List<String> requiredVariables, Function<TlcState, T> binding) {
        return stream(dumpPath(StateExports.directory("tlaplus"), Path.of(module)), requiredVariables, binding);
    }

    /**
     * Opens a typed stream from an explicit dump path. Close it after use.
     * @param path the UTF-8 TLC state dump
     * @param requiredVariables variables that every consumed state must contain
     * @param binding the typed state mapper
     * @param <T> the bound state type
     * @return a sequential stream in dump order
     */
    public static <T> Stream<T> stream(Path path, List<String> requiredVariables, Function<TlcState, T> binding) {
        return streamWhere(path, requiredVariables, state -> true, binding);
    }

    /**
     * Opens a typed stream filtered before binding for a source-relative TLA+ module. Close it after use.
     * @param module a source-relative path ending in {@code .tla}
     * @param requiredVariables variables required in every consumed state, including variables used by the filter
     * @param filter selects raw TLC states to bind
     * @param binding the typed state mapper
     * @param <T> the bound state type
     * @return a sequential stream in dump order
     */
    public static <T> Stream<T> streamWhere(
            String module, List<String> requiredVariables, Predicate<TlcState> filter, Function<TlcState, T> binding) {
        return streamWhere(
                dumpPath(StateExports.directory("tlaplus"), Path.of(module)), requiredVariables, filter, binding);
    }

    static <T> Stream<T> streamWhere(
            Path path, List<String> requiredVariables, Predicate<TlcState> filter, Function<TlcState, T> binding) {
        return StateStreams.open(path, reader -> states(reader, requiredVariables, false))
                .map(TlcState::new)
                .filter(state -> withPath(path, () -> filter.test(state)))
                .map(state -> withPath(path, () -> binding.apply(state)));
    }

    private static <T> T withPath(Path path, Supplier<T> operation) {
        try {
            return operation.get();
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(path + ": " + e.getMessage(), e);
        }
    }

    private static String tupleAsArray(String value) {
        var tuple = value.strip();
        if (!tuple.startsWith("<<") || !tuple.endsWith(">>")) {
            throw new IllegalArgumentException("Expected a TLC tuple: " + value);
        }
        return "[" + tuple.substring(2, tuple.length() - 2) + "]";
    }

    private static Stream<Map<String, String>> states(
            BufferedReader reader, List<String> requiredVariables, boolean decodeStrings) {
        var parser = new Parser(reader, decodeStrings);
        return StateStreams.states(parser::next, requiredVariables);
    }

    private static final class Parser {
        private final BufferedReader reader;
        private final boolean decodeStrings;
        private String pendingHeader;
        private long lineNumber;

        private Parser(BufferedReader reader, boolean decodeStrings) {
            this.reader = reader;
            this.decodeStrings = decodeStrings;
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
            var scalar = decodeStrings && value.startsWith("\"") ? StringValues.scalar(value) : value;
            if (state.putIfAbsent(name, scalar) != null) {
                throw malformed("Duplicate variable " + name);
            }
        }

        private IllegalArgumentException malformed(String reason) {
            return new IllegalArgumentException(reason + " near TLC dump line " + lineNumber);
        }
    }
}
