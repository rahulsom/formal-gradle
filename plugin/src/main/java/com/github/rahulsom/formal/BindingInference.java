package com.github.rahulsom.formal;

import io.github.rahulsom.formal.support.AlliumTable;
import io.github.rahulsom.formal.support.ModelDirectives;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class BindingInference {
    private static final String IDENTIFIER = "[A-Za-z_][A-Za-z_0-9]*";
    private static final String STRING = "\"(?:[^\"\\\\]|\\\\.)*\"";
    private static final String NUMBER = "-?[0-9]+";
    private static final Pattern TLC_VARIABLES =
            Pattern.compile("(?m)^\\h*VARIABLES?\\s+(" + IDENTIFIER + "(?:\\s*,\\s*" + IDENTIFIER + ")*)");
    private static final Pattern TLC_DEFINITION = Pattern.compile("(?m)^(" + IDENTIFIER + ")[^\\r\\n=]*==");
    private static final Pattern TLC_MEMBERSHIP =
            Pattern.compile("(" + IDENTIFIER + ")\\s+" + Pattern.quote("\\in") + "\\s+(.+)", Pattern.DOTALL);
    private static final String TLC_CONJUNCTION = "/\\";
    private static final Pattern TLC_LOGICAL_OPERATOR =
            Pattern.compile(STRING + "|(" + Pattern.quote(TLC_CONJUNCTION) + "|" + Pattern.quote("\\/") + "|<=>|=>)");
    private static final Pattern ALLOY_CALLABLE = Pattern.compile("(?m)(?<![\\w$])(?:(pred)\\s+(" + IDENTIFIER + ")|"
            + "(fun)\\s+(" + IDENTIFIER + "))\\s*(?:\\[[^]]*])?\\s*(?::\\s*([^{}]+))?\\{");
    private static final Pattern ALLIUM_ENUM = Pattern.compile("(?m)^\\h*enum\\h+(" + IDENTIFIER + ")\\s*\\{");
    private static final Pattern ALLIUM_ENTITY = Pattern.compile("(?m)^\\h*entity\\h+" + IDENTIFIER + "\\s*\\{");
    private static final Pattern ALLIUM_FIELD = Pattern.compile("(?m)^\\h*(" + IDENTIFIER + ")\\h*:\\h*(.+)$");

    private BindingInference() {}

    static Map<String, String> infer(StateBindings.Format format, Path model) throws IOException {
        var exports = format == StateBindings.Format.ALLIUM || format == StateBindings.Format.ALLOY
                ? ModelDirectives.read(model, "export")
                : null;
        return infer(format, model, exports);
    }

    static Map<String, String> infer(StateBindings.Format format, Path model, ModelDirectives exports)
            throws IOException {
        return switch (format) {
            case TLC -> tlc(readModel(model, "\\\\\\*[^\\r\\n]*|\\(\\*[\\s\\S]*?\\*\\)"));
            case ALLIUM -> allium(readModel(model, "--[^\\r\\n]*"), AlliumTable.readPlan(exports));
            case ALLOY -> alloy(readModel(model, "(?://|--)[^\\r\\n]*|/\\*[\\s\\S]*?\\*/"), exports);
            case LEAN -> throw new IllegalArgumentException("Lean bindings require explicit column types");
        };
    }

    private static Map<String, String> tlc(String source) {
        var fields = new LinkedHashMap<String, String>();
        var variables = TLC_VARIABLES.matcher(source);
        while (variables.find()) {
            for (var field : variables.group(1).split("\\s*,\\s*")) {
                fields.put(field, null);
            }
        }
        var definitions = new LinkedHashMap<String, String>();
        var operators = TLC_DEFINITION.matcher(source);
        int start = 0;
        String operator = null;
        while (operators.find()) {
            if (operator != null) {
                definitions.put(
                        operator, source.substring(start, operators.start()).strip());
            }
            operator = operators.group(1);
            start = operators.end();
        }
        if (operator != null) {
            definitions.put(
                    operator,
                    source.substring(start).replaceFirst("(?s)\\R={4,}.*$", "").strip());
        }
        boolean projected = definitions.containsKey("BindingTypeOK");
        String typeOK = definitions.get(projected ? "BindingTypeOK" : "TypeOK");
        if (typeOK == null) {
            return fields;
        }
        // Match complete string literals before looking for logical operators.
        var clauses = new ArrayList<String>();
        var tokens = TLC_LOGICAL_OPERATOR.matcher(typeOK);
        int clauseStart = 0;
        while (tokens.find()) {
            String logicalOperator = tokens.group(1);
            if (logicalOperator == null) continue;
            if (!logicalOperator.equals(TLC_CONJUNCTION)) return fields;
            clauses.add(typeOK.substring(clauseStart, tokens.start()));
            clauseStart = tokens.end();
        }
        clauses.add(typeOK.substring(clauseStart));
        var inferred = projected ? new LinkedHashMap<String, String>() : new LinkedHashMap<>(fields);
        for (var clause : clauses) {
            if (clause.isBlank()) continue;
            var membership = TLC_MEMBERSHIP.matcher(clause.strip());
            if (!membership.matches() || !fields.containsKey(membership.group(1))) {
                return fields;
            }
            String domain = membership.group(2).strip();
            inferred.put(membership.group(1), tlcType(definitions.getOrDefault(domain, domain)));
        }
        return inferred;
    }

    private static String tlcType(String domain) {
        if (domain.equals("BOOLEAN")) return "boolean";
        if (Set.of("Nat", "Int").contains(domain)
                || domain.matches(NUMBER + "\\s*\\.\\.\\s*" + NUMBER)
                || literalSet(domain, NUMBER)) return "int";
        if (domain.equals("STRING") || literalSet(domain, STRING)) return "string";
        if (domain.matches("Seq\\s*\\(\\s*(Int|Nat)\\s*\\)")) return "int[]";
        if (domain.matches("Seq\\s*\\(\\s*STRING\\s*\\)")) return "string[]";
        return null;
    }

    private static boolean literalSet(String domain, String element) {
        return domain.matches("\\{\\s*" + element + "(?:\\s*,\\s*" + element + ")*\\s*}");
    }

    private static Map<String, String> allium(String source, List<String> lines) {
        var enums = new java.util.HashSet<String>();
        ALLIUM_ENUM.matcher(source).results().forEach(result -> enums.add(result.group(1)));
        var declarations = new LinkedHashMap<String, String>();
        var entity = ALLIUM_ENTITY.matcher(source);
        if (entity.find()) {
            int body = entity.end();
            if (!entity.find()) {
                // Fields are single-line entries at the top level of the sole entity.
                ALLIUM_FIELD
                        .matcher(topLevel(source, body))
                        .results()
                        .forEach(field -> declarations.put(
                                field.group(1), alliumType(field.group(2).strip(), enums)));
            }
        }
        var fields = new LinkedHashMap<String, String>();
        AlliumTable.exportFields(lines)
                .forEach((column, field) ->
                        fields.put(column, transformed(lines, column) ? "string" : declarations.get(field)));
        return fields;
    }

    private static String alliumType(String declaration, Set<String> enums) {
        if (declaration.matches("Boolean|true|false")) return "boolean";
        if (declaration.equals("String") || enums.contains(declaration) || declaration.matches(STRING)) return "string";
        if (declaration.matches("\\[\\s*" + STRING + "(?:\\s*,\\s*" + STRING + ")*\\s*]")) return "string[]";
        return null;
    }

    private static Map<String, String> alloy(String source, ModelDirectives declarations) {
        var exports = AlloyExportPlan.read(declarations);
        var callables = new LinkedHashMap<String, String>();
        ALLOY_CALLABLE
                .matcher(Pattern.compile(STRING).matcher(source).replaceAll("  "))
                .results()
                .forEach(callable -> {
                    String name = callable.group(2) == null ? callable.group(4) : callable.group(2);
                    String type = callable.group(1) == null ? alloyReturn(callable.group(5)) : "boolean";
                    // Reused names can be overloaded. A declaration alone does not identify the called overload.
                    callables.put(name, callables.containsKey(name) ? null : type);
                });
        var lines = exports.instructions().stream()
                .map(parts -> String.join(" ", parts.operation(), parts.column(), parts.expression()))
                .toList();
        var fields = new LinkedHashMap<String, String>();
        for (var column : exports.columns()) {
            String type = switch (column.operation()) {
                case "input", "constant" -> "string";
                case "strings" -> "string[]";
                case "output", "fixture" -> callables.get(column.expression().split(" ", 2)[0]);
                default -> throw new IllegalStateException("Unexpected export column " + column.operation());
            };
            if (column.operation().equals("fixture") && "int".equals(type)) {
                // AlloyVerifier.fixture only serializes booleans and strings.
                fields.put(column.column(), null);
            } else {
                fields.put(column.column(), transformed(lines, column.column()) ? "string" : type);
            }
        }
        return fields;
    }

    private static String alloyReturn(String declaration) {
        if (declaration == null) return null;
        String returned = declaration.strip().replaceFirst("^one\\s+", "");
        return switch (returned) {
            case "Int" -> "int";
            case "String" -> "string";
            default -> null;
        };
    }

    private static boolean transformed(java.util.List<String> lines, String column) {
        return lines.stream()
                .map(line -> line.split(" ", 3))
                .anyMatch(parts -> parts.length >= 2
                        && parts[1].equals(column)
                        && Set.of("map", "replace", "uppercase").contains(parts[0]));
    }

    private static String topLevel(String source, int start) {
        var body = new StringBuilder();
        int depth = 0;
        boolean quoted = false;
        for (int i = start; i < source.length(); i++) {
            char current = source.charAt(i);
            if (quoted && current == '\\' && i + 1 < source.length()) {
                if (depth == 0) body.append(current).append(source.charAt(i + 1));
                i++;
                continue;
            }
            if (current == '"') quoted = !quoted;
            if (!quoted && current == '}') {
                if (depth == 0) return body.toString();
                depth--;
                continue;
            }
            if (depth == 0 || current == '\n') body.append(current);
            if (!quoted && current == '{') depth++;
        }
        return "";
    }

    private static String readModel(Path model, String comments) throws IOException {
        if (!Files.isRegularFile(model)) {
            throw new IllegalArgumentException("Missing model for binding inference: " + model);
        }
        var source = Files.readString(model);
        return Pattern.compile("(" + STRING + ")|" + comments)
                .matcher(source)
                .replaceAll(match -> java.util.regex.Matcher.quoteReplacement(
                        match.group(1) == null ? match.group().replaceAll("[^\\r\\n]", " ") : match.group()));
    }
}
