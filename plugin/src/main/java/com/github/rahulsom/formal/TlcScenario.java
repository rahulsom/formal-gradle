package com.github.rahulsom.formal;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

record TlcScenario(Path configuration, Path module, String expectedViolation) {
    private static final String KEYWORDS =
            "CONSTANTS?|CONSTRAINTS?|ACTION_CONSTRAINTS?|INVARIANTS?|INIT|NEXT|VIEW|SYMMETRY|"
                    + "SPECIFICATION|PROPERTY|PROPERTIES|TYPE|TYPE_CONSTRAINT|CHECK_DEADLOCK|ALIAS|POSTCONDITION";
    private static final Pattern INVARIANT =
            Pattern.compile("(?m)^\\h*INVARIANT\\s+([A-Za-z_][A-Za-z_0-9]*)\\s*(?=(?:" + KEYWORDS + ")\\b|\\z)");
    private static final Pattern DIRECTIVE = Pattern.compile("(?m)^\\h*INVARIANTS?\\b");

    private static final Pattern CONFIG_TOKEN = Pattern.compile("\"(?:[^\"\\\\]|\\\\.)*\"|<-|\\w+|\\S", Pattern.DOTALL);

    static File moduleFor(File configuration) {
        var name = configuration.getName();
        var sibling = new File(configuration.getParentFile(), name.substring(0, name.lastIndexOf('.')) + ".tla");
        if (sibling.isFile()) {
            return sibling;
        }
        // A module directory groups several configurations of the same specification.
        for (var directory = configuration.getParentFile(); directory != null; directory = directory.getParentFile()) {
            var candidate = new File(directory.getParentFile(), directory.getName() + ".tla");
            if (candidate.isFile()) {
                return candidate;
            }
        }
        return sibling;
    }

    static TlcScenario from(Path configuration) throws IOException {
        var violation = "";
        if (configuration.getFileName().toString().endsWith(".counterexample.cfg")) {
            var text = withoutComments(Files.readString(configuration));
            var invariant = INVARIANT.matcher(text);
            if (DIRECTIVE.matcher(text).results().count() != 1 || !invariant.find()) {
                throw new IllegalArgumentException(
                        "Counterexample configuration must declare exactly one invariant on an INVARIANT line: "
                                + configuration);
            }
            violation = invariant.group(1);
        }
        return new TlcScenario(configuration, moduleFor(configuration.toFile()).toPath(), violation);
    }

    void requireUnaliasedTrace() throws IOException {
        if (definesTraceAlias(withoutComments(Files.readString(configuration)))) {
            throw new IllegalArgumentException(
                    "TLC counterexample exports require a configuration without ALIAS: " + configuration);
        }
    }

    private static boolean definesTraceAlias(String configuration) {
        var tokens = CONFIG_TOKEN
                .matcher(configuration)
                .results()
                .map(MatchResult::group)
                .toList();
        int nesting = 0;
        for (int i = 0; i < tokens.size(); i++) {
            var token = tokens.get(i);
            if (token.equals("{") || token.equals("(")) {
                nesting++;
            } else if (token.equals("}") || token.equals(")")) {
                nesting--;
            } else if (nesting == 0) {
                switch (token) {
                    case "ALIAS" -> {
                        return true;
                    }
                    case "INIT",
                            "NEXT",
                            "VIEW",
                            "SYMMETRY",
                            "SPECIFICATION",
                            "TYPE",
                            "TYPE_CONSTRAINT",
                            "CHECK_DEADLOCK",
                            "POSTCONDITION" -> i++;
                    case "=", "<-" -> {
                        // A constant assignment or override can have a module qualifier before its value.
                        if (i + 3 < tokens.size()
                                && tokens.get(i + 1).equals("[")
                                && tokens.get(i + 3).equals("]")) {
                            i += 3;
                        }
                        if (i + 1 < tokens.size() && !tokens.get(i + 1).equals("{")) i++;
                    }
                    default -> {}
                }
            }
        }
        return false;
    }

    boolean accepts(int status, String log) {
        return expectedViolation.isEmpty()
                ? status == 0 && log.contains("Model checking completed. No error has been found.")
                : status == 12
                        && (log.contains("Invariant " + expectedViolation + " is violated.")
                                || log.contains(
                                        "Invariant " + expectedViolation + " is violated by the initial state:"));
    }

    private static String withoutComments(String text) {
        var result = new StringBuilder();
        var depth = 0;
        var quoted = false;
        var escaped = false;
        var lineComment = false;
        for (var i = 0; i < text.length(); i++) {
            var current = text.charAt(i);
            var next = i + 1 < text.length() ? text.charAt(i + 1) : '\0';
            if (lineComment) {
                if (current == '\n' || current == '\r') {
                    lineComment = false;
                    result.append(current);
                } else result.append(' ');
            } else if (depth > 0) {
                if (current == '(' && next == '*') {
                    depth++;
                    i++;
                } else if (current == '*' && next == ')') {
                    depth--;
                    i++;
                }
                result.append(current == '\n' || current == '\r' ? current : ' ');
            } else if (quoted) {
                result.append(current);
                if (escaped) escaped = false;
                else if (current == '\\') escaped = true;
                else if (current == '"') quoted = false;
            } else if (current == '\\' && next == '*') {
                lineComment = true;
                result.append(' ');
                i++;
            } else if (current == '(' && next == '*') {
                depth++;
                result.append(' ');
                i++;
            } else {
                if (current == '"') quoted = true;
                result.append(current);
            }
        }
        if (depth != 0) throw new IllegalArgumentException("Unterminated TLC configuration comment");
        return result.toString();
    }
}
