package com.github.rahulsom.formal;

import java.io.File;
import java.io.IOException;
import java.io.PushbackReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

final class TlcModules {
    private static final Pattern OPENING = Pattern.compile("(?<!-)-{4,} *MODULE");
    private final SourcePaths paths = new SourcePaths();
    private final Map<String, Optional<String>> arguments = new HashMap<>();

    record Launch(File module, String argument) {}

    Launch resolve(Path requested) {
        var module = requested;
        try {
            module = paths.canonical(requested);
        } catch (IOException unreadable) {
            // TLC reports unreadable modules through the normal per-configuration log.
        }
        var path = module;
        var argument = arguments.computeIfAbsent(path.toString(), ignored -> argument(path));
        return new Launch(
                path.toFile(),
                argument.orElseGet(() -> requested.getFileName().toString().replaceFirst("(?i)[.]tla$", ".tla")));
    }

    private Optional<String> argument(Path module) {
        if (!Files.isRegularFile(module)) return Optional.empty();
        try {
            var name = name(module);
            if (name == null) return Optional.empty();
            var declared = module.resolveSibling(name + ".tla");
            if (declared.getFileName().toString().equals(module.getFileName().toString())
                    || (Files.isRegularFile(declared)
                            && module.toString()
                                    .equals(paths.canonical(declared).toString())))
                return Optional.of(declared.getFileName().toString());
        } catch (IOException unreadable) {
            // TLC reports unreadable modules through the normal per-configuration log.
        }
        return Optional.empty();
    }

    static String name(Path module) throws IOException {
        try (var reader = Files.newBufferedReader(module)) {
            String line;
            while ((line = reader.readLine()) != null) {
                var opening = OPENING.matcher(line);
                if (!opening.find()) continue;
                var remainder = (line.substring(opening.end()) + "\n").toCharArray();
                var tokens = new PushbackReader(reader, Math.max(2, remainder.length));
                tokens.unread(remainder);
                var character = skipTrivia(tokens);
                var name = new StringBuilder();
                boolean hasLetter = false;
                while (character == '_'
                        || (character >= '0' && character <= '9')
                        || (character >= 'A' && character <= 'Z')
                        || (character >= 'a' && character <= 'z')) {
                    hasLetter |= (character >= 'A' && character <= 'Z') || (character >= 'a' && character <= 'z');
                    name.append((char) character);
                    character = tokens.read();
                }
                return hasLetter ? name.toString() : null;
            }
        }
        return null;
    }

    private static int skipTrivia(PushbackReader reader) throws IOException {
        int character;
        while ((character = reader.read()) != -1) {
            if (character == ' ' || character == '\t' || character == '\n' || character == '\r') continue;
            if (character == '(' || character == '\\') {
                var next = reader.read();
                if (next != '*') {
                    if (next != -1) reader.unread(next);
                    return character;
                }
                if (character == '(') {
                    if (!skipBlockComment(reader)) return -1;
                } else {
                    while ((character = reader.read()) != -1 && character != '\n' && character != '\r') {}
                }
            } else {
                return character;
            }
        }
        return -1;
    }

    private static boolean skipBlockComment(PushbackReader reader) throws IOException {
        int depth = 1;
        int character;
        while ((character = reader.read()) != -1) {
            if (character != '(' && character != '*') continue;
            var next = reader.read();
            if (character == '(' && next == '*') depth++;
            else if (character == '*' && next == ')') {
                if (--depth == 0) return true;
            } else if (next != -1) reader.unread(next);
        }
        return false;
    }
}
