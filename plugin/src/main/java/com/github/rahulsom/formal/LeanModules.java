package com.github.rahulsom.formal;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class LeanModules {
    private static final Pattern IMPORT =
            Pattern.compile("(?m)^[\\t ]*(?:(?:public|meta)[\\t ]+)*import(?:[\\t ]*\\R[\\t ]*|[\\t ]+)([^\\r\\n]+)");
    private static final Pattern MODULE_NAME =
            Pattern.compile("[\\p{L}_][\\p{L}\\p{N}_']*(?:\\.[\\p{L}_][\\p{L}\\p{N}_']*)*");

    private LeanModules() {}

    static List<Module> dependencyOrder(Path sourceDirectory, List<Path> selected) throws IOException {
        var root = sourceDirectory.toAbsolutePath().normalize();
        var sources = new HashMap<String, Path>();
        try (var files = Files.walk(root, FileVisitOption.FOLLOW_LINKS)) {
            for (var source : files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".lean"))
                    .toList()) {
                var name = moduleName(root, source);
                var previous = sources.putIfAbsent(name, source);
                if (previous != null) {
                    throw new IOException("Multiple Lean sources map to module " + name + ": "
                            + root.relativize(previous) + " and " + root.relativize(source));
                }
            }
        }
        var result = new ArrayList<Module>();
        var complete = new HashSet<String>();
        var visiting = new ArrayList<String>();
        for (var source : selected.stream().sorted().toList()) {
            visit(moduleName(root, source), sources, complete, visiting, result);
        }
        return List.copyOf(result);
    }

    private static void visit(
            String name, Map<String, Path> sources, Set<String> complete, List<String> visiting, List<Module> result)
            throws IOException {
        if (complete.contains(name)) return;
        var cycleStart = visiting.indexOf(name);
        if (cycleStart >= 0) {
            var cycle = new ArrayList<>(visiting.subList(cycleStart, visiting.size()));
            cycle.add(name);
            throw new IOException("Cyclic Lean module imports: " + String.join(" -> ", cycle));
        }
        var source = sources.get(name);
        if (source == null) return;
        visiting.add(name);
        for (var imported : imports(Files.readString(source))) {
            visit(imported, sources, complete, visiting, result);
        }
        visiting.remove(visiting.size() - 1);
        complete.add(name);
        result.add(new Module(name, source));
    }

    private static List<String> imports(String source) {
        var code = stripComments(source);
        Matcher imports = IMPORT.matcher(code);
        var result = new ArrayList<String>();
        while (imports.find()) {
            for (var token : imports.group(1).strip().split("\\h+")) {
                if (token.equals("all")) continue;
                if (MODULE_NAME.matcher(token).matches()) result.add(token);
            }
        }
        return result;
    }

    private static String moduleName(Path root, Path source) {
        var relative = root.relativize(source.toAbsolutePath().normalize()).toString();
        return relative.substring(0, relative.length() - ".lean".length())
                .replace(source.getFileSystem().getSeparator(), ".");
    }

    private static String stripComments(String source) {
        var result = new StringBuilder(source.length());
        int blockDepth = 0;
        boolean lineComment = false;
        boolean string = false;
        boolean escaped = false;
        for (int index = 0; index < source.length(); index++) {
            char current = source.charAt(index);
            char next = index + 1 < source.length() ? source.charAt(index + 1) : '\0';
            if (lineComment) {
                if (current == '\n') {
                    lineComment = false;
                    result.append('\n');
                } else {
                    result.append(' ');
                }
            } else if (blockDepth > 0) {
                if (current == '/' && next == '-') {
                    blockDepth++;
                    result.append("  ");
                    index++;
                } else if (current == '-' && next == '/') {
                    blockDepth--;
                    result.append("  ");
                    index++;
                } else {
                    result.append(current == '\n' ? '\n' : ' ');
                }
            } else if (string) {
                result.append(current == '\n' ? '\n' : ' ');
                if (escaped) escaped = false;
                else if (current == '\\') escaped = true;
                else if (current == '"') string = false;
            } else if (current == '"') {
                string = true;
                result.append(current);
            } else if (current == '-' && next == '-') {
                lineComment = true;
                result.append("  ");
                index++;
            } else if (current == '/' && next == '-') {
                blockDepth = 1;
                result.append("  ");
                index++;
            } else {
                result.append(current);
            }
        }
        return result.toString();
    }

    record Module(String name, Path source) {}
}
