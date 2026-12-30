package com.github.rahulsom.formal;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class SourcePaths {
    private final Map<String, Path> paths = new HashMap<>();
    private final Map<String, Map<String, List<Path>>> directories = new HashMap<>();

    Path canonical(Path source) throws IOException {
        var path = source.toAbsolutePath().normalize();
        var key = path.toString();
        var cached = paths.get(key);
        if (cached != null) return cached;
        var result = entry(path);
        paths.put(key, result);
        return result;
    }

    private static String lookupKey(String name) {
        var folded = new StringBuilder();
        Normalizer.normalize(name, Normalizer.Form.NFC)
                .codePoints()
                .forEach(point -> folded.appendCodePoint(Character.toLowerCase(Character.toUpperCase(point))));
        return Normalizer.normalize(folded, Normalizer.Form.NFC);
    }

    private Path entry(Path path) throws IOException {
        if (!Files.exists(path)) return path;
        // Following the leaf would merge symlink models; file keys would also merge distinct hard links.
        var parent = path.getParent().toRealPath();
        var names = directories.get(parent.toString());
        if (names == null) {
            names = new HashMap<>();
            try (var entries = Files.newDirectoryStream(parent)) {
                for (var entry : entries) {
                    names.computeIfAbsent(lookupKey(entry.getFileName().toString()), ignored -> new ArrayList<>())
                            .add(entry);
                }
            } catch (AccessDeniedException denied) {
                return parent.resolve(path.getFileName());
            }
            directories.put(parent.toString(), names);
        }
        var name = path.getFileName().toString();
        var candidates = names.getOrDefault(lookupKey(name), List.of());
        for (var candidate : candidates) {
            if (candidate.getFileName().toString().equals(name)) return candidate;
        }
        for (var candidate : candidates) {
            if (candidate.getFileName().toString().equalsIgnoreCase(name) && Files.isSameFile(path, candidate))
                return candidate;
        }
        for (var candidate : candidates) {
            if (Files.isSameFile(path, candidate)) return candidate;
        }
        return path;
    }
}
