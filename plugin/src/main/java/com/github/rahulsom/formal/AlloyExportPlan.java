package com.github.rahulsom.formal;

import io.github.rahulsom.formal.support.ModelDirectives;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

record AlloyExportPlan(List<AlloyExportPlan.Instruction> instructions, List<AlloyExportPlan.Instruction> columns) {
    record Instruction(String operation, String column, String expression, String location) {
        RuntimeException failure(Exception cause) {
            var message = location + ": " + cause.getMessage();
            return cause instanceof IllegalArgumentException
                    ? new IllegalArgumentException(message, cause)
                    : new IllegalStateException(message, cause);
        }
    }

    private static final Pattern LITERAL = Pattern.compile("(constant|replace)\\s+(\\S+)\\s(.*)", Pattern.DOTALL);
    private static final Pattern MAP = Pattern.compile("map\\s+(\\S+)(?: +|\\s)(.*)", Pattern.DOTALL);

    static AlloyExportPlan read(ModelDirectives declarations) {
        var path = declarations.source();
        var lines = declarations.lines();
        var instructions = new ArrayList<Instruction>();
        for (var i = 0; i < lines.size(); i++) {
            var instruction = lines.get(i).split(declarations.legacy() ? " " : "\\s+", 3);
            var literal = LITERAL.matcher(lines.get(i));
            if (!declarations.legacy() && literal.matches())
                instruction = new String[] {literal.group(1), literal.group(2), literal.group(3)};
            var mapping = MAP.matcher(lines.get(i));
            if (!declarations.legacy() && mapping.matches())
                instruction = new String[] {"map", mapping.group(1), mapping.group(2)};
            if (instruction.length != 3) {
                throw new IllegalArgumentException(declarations.location(i)
                        + ": Export instructions require an operation, column, and expression");
            }
            if (!declarations.legacy() && Set.of("fixture", "strings").contains(instruction[0]))
                instruction[2] = String.join(" ", instruction[2].strip().split("\\s+"));
            if (!Set.of("input", "output", "fixture", "strings", "constant", "map", "replace")
                    .contains(instruction[0])) {
                throw new IllegalArgumentException(
                        declarations.location(i) + ": Unknown export instruction: " + instruction[0]);
            }
            if (instruction[0].equals("replace") && !instruction[2].contains(" ")) {
                throw new IllegalArgumentException(declarations.location(i)
                        + ": Replace instructions require a space between the search text and replacement");
            }
            if (instruction[0].equals("map")) {
                for (var entry : instruction[2].split(" ")) {
                    if (entry.split("=", 2).length != 2)
                        throw new IllegalArgumentException(
                                declarations.location(i) + ": Invalid export mapping: " + entry);
                }
            }
            instructions.add(new Instruction(instruction[0], instruction[1], instruction[2], declarations.location(i)));
        }
        var columns = instructions.stream()
                .filter(instruction -> switch (instruction.operation()) {
                    case "input", "output", "fixture", "strings", "constant" -> true;
                    case "map", "replace" -> false;
                    default ->
                        throw new IllegalArgumentException("Unknown export instruction: " + instruction.operation());
                })
                .toList();
        if (columns.isEmpty()) {
            throw new IllegalArgumentException("At least one export column is required: " + path);
        }
        var names = new HashSet<String>();
        for (var i = 0; i < instructions.size(); i++) {
            var instruction = instructions.get(i);
            if (instruction.operation().equals("map") || instruction.operation().equals("replace")) continue;
            var name = instruction.column();
            if (name.indexOf('\t') >= 0 || name.indexOf('\n') >= 0 || name.indexOf('\r') >= 0)
                throw new IllegalArgumentException(
                        declarations.location(i) + ": Export column names cannot contain tabs or line breaks: " + name);
            if (name.isBlank() || !names.add(name))
                throw new IllegalArgumentException(
                        declarations.location(i) + ": Invalid or repeated export column: " + name);
        }
        for (var i = 0; i < instructions.size(); i++) {
            var instruction = instructions.get(i);
            if (!names.contains(instruction.column()))
                throw new IllegalArgumentException(
                        declarations.location(i) + ": Unknown export column: " + instruction.column());
        }
        return new AlloyExportPlan(instructions, columns);
    }
}
