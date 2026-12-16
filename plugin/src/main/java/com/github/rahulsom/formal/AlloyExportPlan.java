package com.github.rahulsom.formal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;

record AlloyExportPlan(List<String[]> instructions, List<String[]> columns) {
    static AlloyExportPlan read(Path path) throws IOException {
        var instructions = Files.readAllLines(path).stream()
                .filter(line -> !line.isBlank())
                .map(line -> line.split(" ", 3))
                .toList();
        if (instructions.stream().anyMatch(instruction -> instruction.length != 3)) {
            throw new IllegalArgumentException(
                    "Export instructions require an operation, column, and expression: " + path);
        }
        var columns = instructions.stream()
                .filter(instruction -> switch (instruction[0]) {
                    case "input", "output", "fixture", "strings", "constant" -> true;
                    case "map", "replace" -> false;
                    default -> throw new IllegalArgumentException("Unknown export instruction: " + instruction[0]);
                })
                .toList();
        if (columns.isEmpty()) {
            throw new IllegalArgumentException("At least one export column is required: " + path);
        }
        var names = new HashSet<String>();
        for (var column : columns) {
            if (column[1].isBlank() || !names.add(column[1]))
                throw new IllegalArgumentException("Invalid or repeated export column: " + column[1]);
        }
        for (var instruction : instructions) {
            if (!names.contains(instruction[1]))
                throw new IllegalArgumentException("Unknown export column: " + instruction[1]);
        }
        return new AlloyExportPlan(instructions, columns);
    }
}
