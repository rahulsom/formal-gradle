package io.github.rahulsom.formal.support;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Exhaustively evaluates a restricted, finite Allium snapshot model and exports TSV cases.
 * Supports one entity, one singleton binding, Boolean or enum input domains, derived expressions,
 * and deterministic rules triggered by the same zero-argument event.
 * Unsupported syntax fails explicitly; this is not a general Allium interpreter.
 */
public final class AlliumTable {
    private final Map<String, Object> fields = new LinkedHashMap<>();
    private final Map<String, Object> invariants = new LinkedHashMap<>();
    private final Map<String, List<Object>> enums = new LinkedHashMap<>();
    private final List<Map<String, Object>> rules = new ArrayList<>();
    private final List<String[]> columns;
    private final List<String[]> witnesses;
    private final List<String[]> transforms;
    private final Set<String> literals = new HashSet<>();

    private final List<String> coverage;
    private final String binding;

    /**
     * Reads a parsed CLI module and its export plan.
     * @param ast parsed Allium JSON object
     * @param plan lines declaring input/output columns, initial values, witnesses and formatting
     * @throws IllegalArgumentException if the model or plan uses unsupported syntax
     */
    public AlliumTable(Map<String, Object> ast, List<String> plan) {
        plan = checkedPlan(plan);
        coverage = plan.stream()
                .filter(line -> line.startsWith("coverage "))
                .map(line -> line.substring("coverage ".length()))
                .toList();
        var declarations = list(map(ast.get("module")).get("declarations"));
        var entities = declarations.stream()
                .map(item -> map(map(item).get("Block")))
                .filter(block -> block.get("kind").equals("Entity"))
                .toList();
        var givens = declarations.stream()
                .map(item -> map(map(item).get("Block")))
                .filter(block -> block.get("kind").equals("Given"))
                .toList();
        if (entities.size() != 1
                || givens.size() != 1
                || list(givens.get(0).get("items")).size() != 1)
            throw new IllegalArgumentException("Exactly one entity and one singleton binding are supported");
        var given = map(
                map(map(list(givens.get(0).get("items")).get(0)).get("kind")).get("Assignment"));
        binding = map(given.get("name")).get("name").toString();
        if (!map(map(given.get("value")).get("Ident"))
                .get("name")
                .equals(map(entities.get(0).get("name")).get("name")))
            throw new IllegalArgumentException("The singleton must bind the model entity");
        String trigger = null;

        transforms = plan.stream()
                .filter(line -> line.startsWith("map ") || line.startsWith("replace ") || line.startsWith("uppercase "))
                .map(line -> line.split(" ", 3))
                .toList();
        witnesses = plan.stream()
                .filter(line -> line.startsWith("witness "))
                .map(line -> line.split(" ", 3))
                .toList();
        columns = plan.stream()
                .filter(line -> !line.isBlank()
                        && !line.startsWith("witness ")
                        && !line.startsWith("map ")
                        && !line.startsWith("replace ")
                        && !line.startsWith("uppercase ")
                        && !line.startsWith("coverage "))
                .map(line -> line.split(" ", 3))
                .toList();
        for (var declaration : list(map(ast.get("module")).get("declarations"))) {
            var block = map(map(declaration).get("Block"));
            var kind = block.get("kind").toString();
            if (kind.equals("Given")) {
                continue;
            }
            var name = map(block.get("name")).get("name").toString();
            if (kind.equals("Enum")) {
                var values = list(block.get("items")).stream()
                        .map(item -> {
                            var variant = map(map(map(item).get("kind")).get("EnumVariant"));
                            return (Object) map(variant.get("name")).get("name").toString();
                        })
                        .toList();
                enums.put(name, values);
                values.forEach(value -> literals.add(value.toString()));
            } else if (kind.equals("Entity")) {
                for (var item : list(block.get("items"))) {
                    var entry = map(map(item).get("kind"));
                    if (entry.containsKey("Assignment")) {
                        var assignment = map(entry.get("Assignment"));
                        fields.put(map(assignment.get("name")).get("name").toString(), assignment.get("value"));
                    } else if (entry.containsKey("InvariantBlock")) {
                        var invariant = map(entry.get("InvariantBlock"));
                        invariants.put(map(invariant.get("name")).get("name").toString(), invariant.get("body"));
                    } else {
                        throw new IllegalArgumentException("Unsupported Allium entity item: " + entry.keySet());
                    }
                }
            } else if (kind.equals("Rule")) {
                var triggers = clauses(block, "when");
                if (triggers.size() != 1) {
                    throw new IllegalArgumentException("Exactly one trigger is required");
                }
                var call = map(map(triggers.get(0)).get("Call"));
                var event =
                        map(map(call.get("function")).get("Ident")).get("name").toString();
                if (!list(call.get("args")).isEmpty() || trigger != null && !trigger.equals(event))
                    throw new IllegalArgumentException("Rules must share one zero-argument snapshot trigger");
                trigger = event;
                for (var item : list(block.get("items"))) {
                    var clause = map(map(map(item).get("kind")).get("Clause"));
                    if (!List.of("when", "requires", "ensures").contains(clause.get("keyword")))
                        throw new IllegalArgumentException("Unsupported rule clause: " + clause.get("keyword"));
                }
                rules.add(block);
            } else if (!kind.equals("Given")) {
                throw new IllegalArgumentException("Unsupported Allium declaration: " + kind);
            }
        }
        validatePlan();
        for (var rule : rules) {
            var assigned = new HashSet<String>();
            for (var effect : clauses(rule, "ensures")) {
                var field = effectField(effect);
                if (!assigned.add(field)) throw new IllegalArgumentException("Repeated assignment to field: " + field);
            }
        }
        if (rules.isEmpty() || invariants.isEmpty()) {
            throw new IllegalArgumentException("Expected rules and invariants");
        }
    }

    private List<Object> inputDomain(String field) {
        requireField(field);
        var expression = map(fields.get(field));
        if (expression.size() != 1 || !expression.containsKey("Ident"))
            throw new IllegalArgumentException("Only declared state fields can be initialized: " + field);
        var type = map(expression.get("Ident")).get("name").toString();
        var domain = type.equals("Boolean") ? List.<Object>of(false, true) : enums.get(type);
        if (domain == null || domain.isEmpty()) throw new IllegalArgumentException("Unsupported input type: " + type);
        return domain;
    }

    /**
     * Validates finite export instructions while retaining their source locations in diagnostics.
     * @param declarations inline or legacy export declarations
     * @return validated export plan lines
     * @throws IllegalArgumentException if an export instruction is malformed
     */
    public static List<String> readPlan(ModelDirectives declarations) {
        var lines = declarations.lines();
        var exported = new HashSet<String>();
        for (var i = 0; i < lines.size(); i++) {
            try {
                checkedPlan(List.of(lines.get(i)));
                var parts = lines.get(i).split(" ", 3);
                if (isExported(parts) && !exported.add(parts[1])) {
                    throw new IllegalArgumentException("Repeated export column: " + parts[1]);
                }
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException(declarations.location(i) + ": " + invalid.getMessage(), invalid);
            }
        }
        for (var i = 0; i < lines.size(); i++) {
            var parts = lines.get(i).split(" ", 3);
            if (List.of("map", "replace", "uppercase").contains(parts[0]) && !exported.contains(parts[1])) {
                throw new IllegalArgumentException(
                        declarations.location(i) + ": Unknown transform column: " + parts[1]);
            }
        }
        if (exported.isEmpty())
            throw new IllegalArgumentException(declarations.location(0) + ": At least one export column is required");
        return lines;
    }

    /**
     * Reads the column names emitted by a finite Allium export plan.
     * @param plan the export plan lines
     * @return input and output columns in export order
     */
    public static List<String> exportColumns(List<String> plan) {
        return checkedPlan(plan).stream()
                .map(line -> line.split(" ", 3))
                .filter(AlliumTable::isExported)
                .map(column -> column[1])
                .toList();
    }

    /**
     * Reads the field referenced by each exported column, in plan order.
     * @param plan the export plan lines
     * @return exported column names mapped to their source fields
     */
    public static Map<String, String> exportFields(List<String> plan) {
        var fields = new LinkedHashMap<String, String>();
        for (var column : checkedPlan(plan).stream()
                .map(line -> line.split(" ", 3))
                .filter(AlliumTable::isExported)
                .toList()) {
            if (fields.putIfAbsent(column[1], column[2]) != null) {
                throw new IllegalArgumentException("Repeated export column: " + column[1]);
            }
        }
        return java.util.Collections.unmodifiableMap(fields);
    }

    private static boolean isExported(String[] column) {
        return column[0].equals("input") || column[0].equals("output");
    }

    private static List<String> checkedPlan(List<String> plan) {
        var lines = plan.stream().filter(line -> !line.isBlank()).toList();
        for (var line : lines) {
            var parts = line.split(" ", 3);
            int expected = switch (parts[0]) {
                case "initial", "input", "output", "witness", "map", "replace" -> 3;
                case "uppercase", "coverage" -> 2;
                default -> throw new IllegalArgumentException("Unknown export directive: " + line);
            };
            if (parts.length != expected || List.of(parts).stream().anyMatch(String::isBlank)) {
                throw new IllegalArgumentException("Invalid export directive: " + line);
            }
            if (isExported(parts)) requireTsvCell(parts[1], "Export column");
            if (parts[0].equals("map")) {
                for (var mapping : parts[2].split(" ")) {
                    var pair = mapping.split("=", -1);
                    if (pair.length != 2 || pair[0].isEmpty() || pair[1].isEmpty())
                        throw new IllegalArgumentException("Invalid export mapping: " + mapping);
                }
            } else if (parts[0].equals("witness")) {
                for (var selector : parts[2].split(",", -1)) {
                    var pair = selector.split("=", -1);
                    if (pair.length != 2 || pair[0].isEmpty() || pair[1].isEmpty())
                        throw new IllegalArgumentException("Invalid witness selector: " + selector);
                }
            } else if (parts[0].equals("replace")) {
                var pair = parts[2].split(" ", 2);
                if (pair.length != 2)
                    throw new IllegalArgumentException("Replacement requires source and destination: " + parts[2]);
            }
        }
        return lines;
    }

    private static void requireTsvCell(String value, String description) {
        if (value.indexOf('\t') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0)
            throw new IllegalArgumentException(description + " cannot contain TSV tabs or line breaks");
    }

    private void requireField(String name) {
        if (!fields.containsKey(name)) throw new IllegalArgumentException("Unknown field: " + name);
    }

    private void validatePlan() {
        var initialized = new HashSet<String>();
        var exported = new HashSet<String>();
        for (var column : columns) {
            if (column[0].equals("initial")) {
                if (!initialized.add(column[1]))
                    throw new IllegalArgumentException("Repeated input field: " + column[1]);
                if (!inputDomain(column[1]).contains(literal(column[2])))
                    throw new IllegalArgumentException("Invalid initial value for " + column[1] + ": " + column[2]);
            } else {
                requireField(column[2]);
                if (!exported.add(column[1]))
                    throw new IllegalArgumentException("Repeated export column: " + column[1]);
                if (column[0].equals("input")) {
                    inputDomain(column[2]);
                    if (!initialized.add(column[2]))
                        throw new IllegalArgumentException("Repeated input field: " + column[2]);
                }
            }
        }
        if (exported.isEmpty()) throw new IllegalArgumentException("At least one export column is required");
        for (var field : coverage) requireField(field);
        var names = new HashSet<String>();
        for (var witness : witnesses) {
            if (!names.add(witness[1])) throw new IllegalArgumentException("Repeated witness: " + witness[1]);
            for (var selector : witness[2].split(",", -1)) {
                var pair = selector.split("=", -1);
                requireField(pair[0]);
            }
        }
        for (var transform : transforms) {
            if (!exported.contains(transform[1]))
                throw new IllegalArgumentException("Unknown transform column: " + transform[1]);
        }
    }

    private String effectField(Object effect) {
        var node = map(effect);
        if (node.size() != 1) throw new IllegalArgumentException("Expected one effect kind");
        var assignment = map(node.get("Comparison"));
        if (!assignment.get("op").equals("Eq"))
            throw new IllegalArgumentException("Only field assignments are supported");
        var target = map(map(assignment.get("left")).get("MemberAccess"));
        requireBinding(target);
        var field = map(target.get("field")).get("name").toString();
        inputDomain(field);
        return field;
    }

    void requireMutationGuard(String name) {
        var guard = fields.containsKey(name) ? map(fields.get(name)) : Map.<String, Object>of();
        if (guard.size() != 1
                || !guard.containsKey("BoolLiteral")
                || !Boolean.TRUE.equals(map(guard.get("BoolLiteral")).get("value")))
            throw new IllegalArgumentException("Mutation must name a declared true Boolean guard: " + name);
        var referenced = new HashSet<String>();
        for (var rule : rules) {
            for (var expression : clauses(rule, "requires")) collectReferences(expression, referenced);
            for (var expression : clauses(rule, "ensures"))
                collectReferences(map(map(expression).get("Comparison")).get("right"), referenced);
        }
        if (!referenced.contains(name))
            throw new IllegalArgumentException("Mutation guard is unused by the rules: " + name);
    }

    private void collectReferences(Object value, Set<String> referenced) {
        if (value instanceof Map<?, ?> node) {
            if (node.containsKey("Ident")) {
                var name = map(node.get("Ident")).get("name").toString();
                if (fields.containsKey(name) && referenced.add(name)) collectReferences(fields.get(name), referenced);
            }
            if (node.containsKey("MemberAccess")) {
                var member = map(node.get("MemberAccess"));
                requireBinding(member);
                var name = map(member.get("field")).get("name").toString();
                if (fields.containsKey(name) && referenced.add(name)) collectReferences(fields.get(name), referenced);
            }
            for (var child : node.values()) collectReferences(child, referenced);
        } else if (value instanceof List<?> list) {
            for (var child : list) collectReferences(child, referenced);
        }
    }

    /**
     * Checks every input combination, or requires a counterexample for one named invariant.
     * @param output TSV destination for all cases or the first expected counterexample
     * @param expectedViolation invariant to falsify, or an empty string to require all invariants
     * @return number of snapshots examined
     * @throws IOException if the table cannot be written
     * @throws IllegalArgumentException if the model, plan or expected invariant is unsupported
     * @throws IllegalStateException if verification, coverage or determinism checks fail
     */
    public long verifyAndExport(Path output, String expectedViolation) throws IOException {
        Files.deleteIfExists(output);
        var staged = Files.createTempFile(output.toAbsolutePath().getParent(), "cases-", ".tmp");
        try {
            var count = writeExport(staged, expectedViolation);
            Files.move(staged, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return count;
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private long writeExport(Path output, String expectedViolation) throws IOException {
        if (!expectedViolation.isEmpty() && !invariants.containsKey(expectedViolation))
            throw new IllegalArgumentException("Unknown expected invariant: " + expectedViolation);

        var inputs =
                columns.stream().filter(column -> column[0].equals("input")).toList();
        var domains = new ArrayList<List<Object>>();
        for (var input : inputs) {
            domains.add(inputDomain(input[2]));
        }
        var indices = new int[domains.size()];
        var more = true;
        var count = 0L;
        var observedCoverage = new LinkedHashMap<String, Set<Boolean>>();
        coverage.forEach(field -> observedCoverage.put(field, new HashSet<>()));
        var unseenWitnesses = new LinkedHashSet<>(
                witnesses.stream().map(witness -> witness[1]).toList());
        try (var out = Files.newBufferedWriter(output)) {
            var exported = columns.stream().filter(AlliumTable::isExported).toList();
            out.write(
                    String.join("\t", exported.stream().map(column -> column[1]).toList()) + "\n");
            while (more) {
                var state = new HashMap<String, Object>();
                for (var column : columns) {
                    if (column[0].equals("initial")) {
                        state.put(column[1], literal(column[2]));
                    }
                }
                for (var i = 0; i < inputs.size(); i++) {
                    state.put(inputs.get(i)[2], domains.get(i).get(indices[i]));
                }
                var before = new HashMap<>(state);
                var matching = rules.stream()
                        .filter(rule -> clauses(rule, "requires").stream()
                                .allMatch(expr -> truth(eval(expr, before, new HashMap<>()))))
                        .toList();
                if (matching.size() != 1) {
                    throw new IllegalStateException(
                            "Expected one total, deterministic rule; got " + matching.size() + " for " + before);
                }
                for (var effect : clauses(matching.get(0), "ensures")) {
                    var assignment = map(map(effect).get("Comparison"));
                    var field = effectField(effect);
                    state.put(field, eval(assignment.get("right"), before, new HashMap<>()));
                }
                var failed = new ArrayList<String>();
                var cache = new HashMap<String, Object>();
                for (var invariant : invariants.entrySet()) {
                    if (!truth(eval(invariant.getValue(), state, cache))) {
                        failed.add(invariant.getKey());
                    }
                }
                for (var witness : witnesses) {
                    var matches = true;
                    for (var selector : witness[2].split(",")) {
                        var pair = selector.split("=", 2);
                        matches &= evalName(pair[0], state, cache).equals(literal(pair[1]));
                    }
                    if (matches) {
                        unseenWitnesses.remove(witness[1]);
                    }
                }
                if (!failed.isEmpty() && (expectedViolation.isEmpty() || !failed.contains(expectedViolation))) {
                    throw new IllegalStateException(
                            "Unexpected Allium invariant violations " + failed + " at " + state);
                }
                if (expectedViolation.isEmpty() || !failed.isEmpty()) {
                    var row = new ArrayList<String>();
                    for (var column : exported) {
                        row.add(format(column[1], evalName(column[2], state, cache)));
                    }
                    out.write(String.join("\t", row) + "\n");
                    if (!failed.isEmpty()) return count + 1;
                }
                count++;
                for (var field : coverage) observedCoverage.get(field).add(truth(evalName(field, state, cache)));
                if (indices.length == 0) more = false;
                for (var i = indices.length - 1; i >= 0; i--) {
                    if (++indices[i] < domains.get(i).size()) {
                        break;
                    }
                    indices[i] = 0;
                    if (i == 0) {
                        more = false;
                    }
                }
            }
        }
        if (!expectedViolation.isEmpty()) {
            throw new IllegalStateException("No counterexample for " + expectedViolation);
        }
        for (var entry : observedCoverage.entrySet()) {
            if (entry.getValue().size() != 2)
                throw new IllegalStateException("Vacuous Boolean coverage: " + entry.getKey());
        }
        if (!unseenWitnesses.isEmpty()) {
            throw new IllegalStateException("Unreachable witnesses: " + unseenWitnesses);
        }
        return count;
    }

    private static List<Object> clauses(Map<String, Object> rule, String keyword) {
        var result = new ArrayList<Object>();
        for (var item : list(rule.get("items"))) {
            var clause = map(map(map(item).get("kind")).get("Clause"));
            if (clause.get("keyword").equals(keyword)) {
                result.add(clause.get("value"));
            }
        }
        return result;
    }

    private Object evalName(String name, Map<String, Object> state, Map<String, Object> cache) {
        if (state.containsKey(name)) {
            return state.get(name);
        }
        if (cache.containsKey(name)) {
            if (cache.get(name) == this) {
                throw new IllegalArgumentException("Cyclic Allium derived value: " + name);
            }
            return cache.get(name);
        }
        if (fields.containsKey(name)) {
            cache.put(name, this);
            var result = eval(fields.get(name), state, cache);
            cache.put(name, result);
            return result;
        }
        if (literals.contains(name)) {
            return name;
        }
        throw new IllegalArgumentException("Unknown model value: " + name);
    }

    Object eval(Object expression, Map<String, Object> state, Map<String, Object> cache) {
        var node = map(expression);
        if (node.size() != 1) throw new IllegalArgumentException("Expected exactly one Allium expression kind");
        var kind = node.keySet().iterator().next();
        var value = map(node.get(kind));
        return switch (kind) {
            case "Ident" -> evalName(value.get("name").toString(), state, cache);
            case "MemberAccess" -> {
                requireBinding(value);
                yield evalName(map(value.get("field")).get("name").toString(), state, cache);
            }
            case "StringLiteral" -> {
                var text = new StringBuilder();
                for (var part : list(value.get("parts"))) {
                    var fragment = map(part);
                    if (fragment.size() != 1 || !(fragment.get("Text") instanceof String literal)) {
                        throw new IllegalArgumentException("Only plain string literals are supported");
                    }
                    text.append(literal);
                }
                yield text.toString();
            }
            case "Conditional" -> {
                Object selected = value.get("else_body");
                for (var branch : list(value.get("branches"))) {
                    var clause = map(branch);
                    if (truth(eval(clause.get("condition"), state, cache))) {
                        selected = clause.get("body");
                        break;
                    }
                }
                if (selected == null) {
                    throw new IllegalArgumentException("Unmatched Allium conditional: " + value);
                }
                yield eval(selected, state, cache);
            }
            case "BoolLiteral" -> value.get("value");
            case "Not" -> !truth(eval(value.get("operand"), state, cache));
            case "SetLiteral", "ListLiteral" ->
                list(value.get("elements")).stream()
                        .map(element -> eval(element, state, cache))
                        .toList();
            case "In" ->
                list(eval(value.get("collection"), state, cache)).contains(eval(value.get("element"), state, cache));
            case "Comparison" -> {
                var same = eval(value.get("left"), state, cache).equals(eval(value.get("right"), state, cache));
                yield switch (value.get("op").toString()) {
                    case "Eq" -> same;
                    case "NotEq" -> !same;
                    default -> throw new IllegalArgumentException("Unsupported comparison: " + value.get("op"));
                };
            }
            case "LogicalOp" -> {
                var left = truth(eval(value.get("left"), state, cache));
                yield switch (value.get("op").toString()) {
                    case "And" -> left && truth(eval(value.get("right"), state, cache));
                    case "Or" -> left || truth(eval(value.get("right"), state, cache));
                    case "Implies" -> !left || truth(eval(value.get("right"), state, cache));
                    default -> throw new IllegalArgumentException("Unsupported boolean operator: " + value.get("op"));
                };
            }
            default -> throw new IllegalArgumentException("Unsupported Allium expression: " + kind);
        };
    }

    private static Object literal(String text) {
        return switch (text) {
            case "true" -> true;
            case "false" -> false;
            default -> text;
        };
    }

    private void requireBinding(Map<String, Object> member) {
        var object = map(member.get("object"));
        if (!object.containsKey("Ident")
                || !map(object.get("Ident")).get("name").equals(binding))
            throw new IllegalArgumentException("Only the declared singleton binding is supported: " + binding);
    }

    private static void writeJson(JsonGenerator generator, Object value) throws IOException {
        if (value instanceof List<?> list) {
            generator.writeStartArray();
            for (var element : list) writeJson(generator, element);
            generator.writeEndArray();
        } else if (value instanceof Boolean bool) {
            generator.writeBoolean(bool);
        } else if (value instanceof String string) {
            generator.writeString(string);
        } else throw new IllegalArgumentException("Unsupported export value: " + value);
    }

    private String format(String column, Object value) throws IOException {

        if (value instanceof List<?>) {
            if (transforms.stream().anyMatch(transform -> transform[1].equals(column)))
                throw new IllegalArgumentException("Formatting transforms require scalar values: " + column);
            var result = new StringWriter();

            try (var generator = new JsonFactory().createGenerator(result)) {
                writeJson(generator, value);
            }
            return result.toString();
        }
        var result = value instanceof Boolean bool ? (bool ? "TRUE" : "FALSE") : value.toString();
        for (var transform : transforms) {
            if (!transform[1].equals(column)) continue;
            if (transform[0].equals("uppercase")) {
                result = result.toUpperCase(Locale.ROOT);
            } else if (transform[0].equals("replace")) {
                var pair = transform[2].split(" ", 2);
                result = result.replace(pair[0], pair[1]);
            } else if (transform[0].equals("map")) {
                for (var mapping : transform[2].split(" ")) {
                    var pair = mapping.split("=", 2);
                    if (result.equals(pair[0])) {
                        result = pair[1];
                        break;
                    }
                }
            }
        }
        requireTsvCell(result, "Export value for " + column);
        return result;
    }

    private static boolean truth(Object value) {
        if (value instanceof Boolean result) {
            return result;
        }
        throw new IllegalArgumentException("Expected Boolean: " + value);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object value) {
        if (!(value instanceof Map)) {
            throw new IllegalArgumentException("Expected AST object: " + value);
        }
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Object value) {
        if (!(value instanceof List)) {
            throw new IllegalArgumentException("Expected AST list: " + value);
        }
        return (List<Object>) value;
    }
}
