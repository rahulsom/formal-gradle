package io.github.rahulsom.formal.support;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

final class StateStreams {
    private StateStreams() {}

    static BufferedReader buffer(Reader reader) {
        return reader instanceof BufferedReader buffered ? buffered : new BufferedReader(reader);
    }

    static String line(BufferedReader reader) {
        try {
            return reader.readLine();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Stream<Map<String, String>> open(Path path, Function<BufferedReader, Stream<Map<String, String>>> parser) {
        try {
            var reader = Files.newBufferedReader(path);
            try {
                return parser.apply(reader).onClose(() -> {
                    try {
                        reader.close();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            } catch (RuntimeException | Error failure) {
                try {
                    reader.close();
                } catch (IOException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
                throw failure;
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Stream<Map<String, String>> states(Supplier<Map<String, String>> source, List<String> requiredVariables) {
        var required = List.copyOf(requiredVariables);
        var iterator = new Iterator<Map<String, String>>() {
            private Map<String, String> next;
            private boolean loaded;
            private long count;

            @Override
            public boolean hasNext() {
                if (!loaded) {
                    next = source.get();
                    loaded = true;
                    if (next == null && count == 0) {
                        throw new IllegalArgumentException("No model states found");
                    }
                    if (next != null && (next.isEmpty() || !next.keySet().containsAll(required))) {
                        throw new IllegalArgumentException("Incomplete model state " + (count + 1) + ": expected "
                                + required + ", found " + next.keySet());
                    }
                }
                return next != null;
            }

            @Override
            public Map<String, String> next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                var state = Map.copyOf(next);
                loaded = false;
                count++;
                return state;
            }
        };
        return StreamSupport.stream(
                Spliterators.spliteratorUnknownSize(iterator, Spliterator.ORDERED | Spliterator.NONNULL), false);
    }
}
