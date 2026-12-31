package com.github.rahulsom.formal;

import edu.mit.csail.sdg.alloy4.A4Reporter;
import edu.mit.csail.sdg.ast.Expr;
import edu.mit.csail.sdg.ast.Sig;
import edu.mit.csail.sdg.parser.CompModule;
import edu.mit.csail.sdg.parser.CompUtil;
import edu.mit.csail.sdg.translator.A4Options;
import edu.mit.csail.sdg.translator.A4Solution;
import edu.mit.csail.sdg.translator.A4TupleSet;
import edu.mit.csail.sdg.translator.TranslateAlloyToKodkod;
import io.github.rahulsom.formal.support.ModelDirectives;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import kodkod.engine.satlab.SATFactory;

final class AlloyVerifier {
    static final String MIGRATION_WARNING = "Alloy migration: ";

    public static void main(String[] args) throws Exception {
        var count = verify(
                Path.of(args[0]), Path.of(args[1]), Path.of(args[2]), Path.of(args[3]), Boolean.parseBoolean(args[4]));
        message("Alloy formal verification: " + count + " command expectations passed");
    }

    private AlloyVerifier() {}

    private static void message(String text) {
        System.out.writeBytes((text + "\n").getBytes(StandardCharsets.UTF_8));
    }

    static int verify(Path models, Path reports, Path cases) throws Exception {
        return verify(models, reports, cases, null, true);
    }

    private static int verify(Path models, Path reports, Path cases, Path selected, boolean exportStates)
            throws Exception {
        Files.createDirectories(reports);
        Files.createDirectories(cases);
        var total = 0;
        var failures = new ArrayList<String>();
        try (var files = selected == null ? Files.walk(models) : Stream.of(selected)) {
            for (var model : files.filter(file -> file.toString().endsWith(".als"))
                    .filter(file -> selected == null || file.equals(selected))
                    .sorted()
                    .toList()) {
                var relative = selected == null ? models.relativize(model) : model.getFileName();
                var destination = cases.resolve(relative.resolveSibling(
                        relative.getFileName().toString().replaceFirst("\\.als$", ".states.tsv")));
                if (exportStates) Files.deleteIfExists(destination);
                var declarations = exportStates ? ModelDirectives.read(model, "export") : null;
                if (declarations != null) declarations.warnIfLegacy(warning -> message(MIGRATION_WARNING + warning));
                var world = CompUtil.parseEverything_fromFile(A4Reporter.NOP, null, model.toString());
                var commands = world.getAllCommands();
                if (commands.isEmpty()) {
                    throw new IllegalStateException("No Alloy commands in " + model);
                }
                var exporting = declarations != null && declarations.present();
                var exportCommands = commands.stream()
                        .filter(command -> command.label.equals("Export"))
                        .toList();
                if (exporting && exportCommands.size() > 1)
                    throw new IllegalStateException("Multiple Alloy commands are labeled Export in " + model);
                if (exporting
                        && declarations.source().equals(model)
                        && (exportCommands.size() != 1 || exportCommands.get(0).expects != 1)) {
                    throw new IllegalStateException(
                            "An export plan requires exactly one Export command with expect 1 in " + model);
                }
                var ordinal = 0;
                for (var command : commands) {
                    if (command.expects != 0 && command.expects != 1) {
                        throw new IllegalStateException("Every command must declare expect 0 or expect 1: " + command);
                    }
                    var options = new A4Options();
                    options.solver = SATFactory.get("sat4j");
                    var solution = TranslateAlloyToKodkod.execute_command(
                            A4Reporter.NOP, world.getAllReachableSigs(), command, options);
                    var result = solution.satisfiable() ? 1 : 0;
                    var name = model.getFileName().toString().replace(".als", "") + "/"
                            + String.format(Locale.ROOT, "%03d-%s", ++ordinal, command.label);
                    var report = reports.resolve(name + ".log");
                    Files.createDirectories(report.getParent());
                    Files.writeString(
                            report, command + "\nSAT=" + result + "; expected=" + command.expects + "\n" + solution);
                    if (solution.satisfiable()) {
                        solution.writeXML(reports.resolve(name + ".xml").toString(), List.of());
                    }
                    if (result != command.expects) {
                        failures.add(name);
                    }
                    total++;
                    if (exporting && command.label.equals("Export") && result == 1) {
                        export(world, solution, declarations, destination);
                    }
                }
            }
        }
        if (total == 0 || !failures.isEmpty()) {
            throw new IllegalStateException("Unexpected Alloy results: " + failures + "; commands=" + total);
        }
        return total;
    }

    private static void export(CompModule world, A4Solution solution, ModelDirectives declarations, Path destination)
            throws Exception {
        Files.createDirectories(destination.toAbsolutePath().getParent());
        Files.deleteIfExists(destination);
        var staged = Files.createTempFile(destination.toAbsolutePath().getParent(), "cases-", ".tmp");
        try {
            writeExport(world, solution, declarations, staged);
            Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static void writeExport(
            CompModule world, A4Solution solution, ModelDirectives declarations, Path destination) throws Exception {
        var sigs = new LinkedHashMap<String, Sig>();
        for (var sig : world.getAllReachableSigs()) {
            sigs.put(sig.label.replace("this/", ""), sig);
        }
        var exportPlan = AlloyExportPlan.read(declarations);
        var instructions = exportPlan.instructions();
        var columns = exportPlan.columns();
        var inputs = columns.stream()
                .filter(column -> column.operation().equals("input"))
                .toList();
        var domains = new ArrayList<List<Sig>>();
        for (var input : inputs) {
            try {
                var parent = sigs.get(input.expression());
                if (parent == null) {
                    throw new IllegalStateException("Unknown export domain: " + input.expression());
                }
                var domain = new ArrayList<Sig>();
                for (var candidate : sigs.values()) {
                    if (candidate instanceof Sig.PrimSig primitive && primitive.parent == parent) {
                        domain.add(candidate);
                    }
                }
                if (domain.isEmpty()) {
                    throw new IllegalStateException(
                            "Export domains must contain singleton child signatures: " + parent);
                }
                for (var child : domain) {
                    var atoms = solution.eval(child);
                    if (atoms.size() != 1) {
                        throw new IllegalStateException(
                                "Export domains must contain singleton child signatures: " + child);
                    }
                }
                domains.add(domain);
            } catch (Exception failure) {
                throw input.failure(failure);
            }
        }
        try (var out = Files.newBufferedWriter(destination)) {
            out.write(String.join(
                            "\t",
                            columns.stream().map(column -> column.column()).toList()) + "\n");
            var indices = new int[domains.size()];
            var more = true;
            while (more) {
                var args = new Expr[domains.size()];
                var values = new LinkedHashMap<String, String>();
                for (var i = 0; i < domains.size(); i++) {
                    var sig = domains.get(i).get(indices[i]);
                    args[i] = sig;
                    values.put(inputs.get(i).column(), sig.label.replace("this/", ""));
                }
                var row = new ArrayList<String>();
                for (var column : columns) {
                    try {
                        var value = switch (column.operation()) {
                            case "input" -> values.get(column.column());
                            case "constant" -> column.expression();
                            case "fixture", "strings" -> fixture(world, solution, sigs, values, column);
                            case "output" -> scalar(solution.eval(call(world, column.expression(), args)));
                            default ->
                                throw new IllegalStateException("Unknown export instruction: " + column.operation());
                        };
                        for (var instruction : instructions) {
                            if (!instruction.column().equals(column.column())) continue;
                            if (instruction.operation().equals("map")) {
                                for (var entry : instruction.expression().split(" ")) {
                                    var pair = entry.split("=", 2);
                                    if (pair.length != 2)
                                        throw new IllegalArgumentException("Invalid export mapping: " + entry);
                                    if (value.equals(pair[0])) {
                                        value = pair[1];
                                        break;
                                    }
                                }
                            } else if (instruction.operation().equals("replace")) {
                                var pair = instruction.expression().split(" ", 2);
                                value = value.replace(pair[0], pair[1]);
                            }
                        }
                        if (value.indexOf('\t') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
                            throw new IllegalArgumentException(
                                    "Export cells cannot contain tabs or line breaks: " + column.column());
                        }
                        row.add(value);
                    } catch (Exception failure) {
                        throw column.failure(failure);
                    }
                }
                out.write(String.join("\t", row) + "\n");
                if (indices.length == 0) more = false;
                for (var i = indices.length - 1; i >= 0; i--) {
                    indices[i]++;
                    if (indices[i] < domains.get(i).size()) {
                        break;
                    }
                    indices[i] = 0;
                    if (i == 0) {
                        more = false;
                    }
                }
            }
        }
    }

    private static String fixture(
            CompModule world,
            A4Solution solution,
            Map<String, Sig> sigs,
            Map<String, String> values,
            AlloyExportPlan.Instruction column)
            throws Exception {
        var expression = column.expression().split(" ");
        var arguments = new Expr[expression.length - 1];
        for (var i = 1; i < expression.length; i++) {
            var signature = sigs.get(values.get(expression[i]));
            if (signature == null) {
                throw new IllegalArgumentException("Unknown fixture input: " + expression[i]);
            }
            arguments[i - 1] = signature;
        }
        var value = solution.eval(call(world, expression[0], arguments));
        if (value instanceof Boolean) {
            return scalar(value);
        }
        if (!(value instanceof A4TupleSet tuples) || tuples.arity() != 1) {
            throw new IllegalStateException("Expected a string fixture: " + value);
        }
        var strings = new ArrayList<String>();
        for (var tuple : tuples) {
            var atom = tuple.atom(0);
            if (!atom.startsWith("\"") || !atom.endsWith("\"")) {
                throw new IllegalStateException("Expected a string fixture atom: " + atom);
            }
            strings.add(atom.substring(1, atom.length() - 1));
        }
        strings.sort(String::compareTo);
        if (column.operation().equals("strings")) {
            return "["
                    + String.join(
                            ",", strings.stream().map(AlloyVerifier::jsonString).toList()) + "]";
        }
        if (strings.size() != 1) {
            throw new IllegalStateException("Expected exactly one fixture value: " + strings);
        }
        return strings.get(0);
    }

    private static Expr call(CompModule world, String function, Expr[] arguments) throws Exception {
        var names = new ArrayList<String>();
        for (var argument : arguments) names.add(((Sig) argument).label);
        var expression = arguments.length == 0 ? function : function + "[" + String.join(",", names) + "]";
        // Alloy's resolver handles imported names and overloads using the actual argument types.
        return CompUtil.parseOneExpression_fromString(world, expression);
    }

    private static String jsonString(String value) {
        var result = new StringBuilder("\"");
        for (var i = 0; i < value.length(); i++) {
            var character = value.charAt(i);
            switch (character) {
                case '"' -> result.append("\\\"");
                case '\\' -> result.append("\\\\");
                default -> {
                    if (character < 0x20) result.append(String.format(Locale.ROOT, "\\u%04x", (int) character));
                    else result.append(character);
                }
            }
        }
        return result.append('"').toString();
    }

    private static String scalar(Object value) {
        if (value instanceof Boolean truth) {
            return truth ? "TRUE" : "FALSE";
        }
        if (value instanceof A4TupleSet tuples && tuples.size() == 1 && tuples.arity() == 1) {
            var atom = tuples.iterator().next().atom(0).replaceAll("\\$[0-9]+$", "");
            return atom;
        }
        throw new IllegalStateException("Expected one scalar Alloy outcome: " + value);
    }
}
