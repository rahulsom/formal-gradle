package io.github.rahulsom.formal.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class AlliumSemanticsTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({
        "false,false,false,false,true,true,false",
        "false,true,false,true,true,false,true",
        "true,false,false,true,false,false,true",
        "true,true,true,true,true,true,false"
    })
    void matchesIndependentBooleanTruthTables(
            boolean left, boolean right, boolean and, boolean or, boolean implies, boolean equal, boolean unequal) {
        var evaluator = new AlliumTable(model(), plan());
        var state = Map.<String, Object>of("x", left, "y", right);
        assertThat(evaluator.eval(binary("LogicalOp", "And", ref("x"), ref("y")), state, new HashMap<>()))
                .isEqualTo(and);
        assertThat(evaluator.eval(binary("LogicalOp", "Or", ref("x"), ref("y")), state, new HashMap<>()))
                .isEqualTo(or);
        assertThat(evaluator.eval(binary("LogicalOp", "Implies", ref("x"), ref("y")), state, new HashMap<>()))
                .isEqualTo(implies);
        assertThat(evaluator.eval(binary("Comparison", "Eq", ref("x"), ref("y")), state, new HashMap<>()))
                .isEqualTo(equal);
        assertThat(evaluator.eval(binary("Comparison", "NotEq", ref("x"), ref("y")), state, new HashMap<>()))
                .isEqualTo(unequal);
        assertThat(evaluator.eval(node("Not", Map.of("operand", ref("x"))), state, new HashMap<>()))
                .isEqualTo(!left);
    }

    @Test
    void exportsTheCompleteBooleanAndEnumProductWithSimultaneousEffects() throws Exception {
        var output = directory.resolve("product.tsv");
        assertThat(new AlliumTable(model(), plan()).verifyAndExport(output, "")).isEqualTo(12);
        assertThat(Files.readAllLines(output).get(0)).isEqualTo("x\ty\tmode\tfirst\tsecond\tallowed");
        var rows = StateTable.read(output, List.of("x", "y", "mode", "first", "second", "allowed"));
        var expected = new HashSet<Map<String, String>>();
        for (var x : List.of(false, true)) {
            for (var y : List.of(false, true)) {
                for (var mode : List.of("red", "blue", "green")) {
                    var allowed = mode.equals("red") ? x && y : mode.equals("blue") ? x || y : !x || y;
                    expected.add(Map.of(
                            "x",
                            text(x),
                            "y",
                            text(y),
                            "mode",
                            mode,
                            "first",
                            text(y),
                            "second",
                            "FALSE",
                            "allowed",
                            text(allowed)));
                }
            }
        }
        assertThat(rows).hasSize(12);
        assertThat(new HashSet<>(rows)).hasSize(12);
        assertThat(new HashSet<>(rows)).isEqualTo(expected);
    }

    private static String text(boolean value) {
        return value ? "TRUE" : "FALSE";
    }

    private static List<String> plan() {
        return List.of(
                "input x x",
                "input y y",
                "input mode mode",
                "initial first false",
                "initial second false",
                "output first first",
                "output second second",
                "output allowed allowed",
                "coverage allowed");
    }

    private static Map<String, Object> model() {
        var fields = new ArrayList<Object>();
        for (var name : List.of("x", "y", "first", "second")) fields.add(assignment(name, ref("Boolean")));
        fields.add(assignment("mode", ref("Mode")));
        fields.add(assignment(
                "allowed",
                node(
                        "Conditional",
                        Map.of(
                                "branches",
                                List.of(
                                        Map.of(
                                                "condition",
                                                binary("Comparison", "Eq", ref("mode"), ref("red")),
                                                "body",
                                                binary("LogicalOp", "And", ref("x"), ref("y"))),
                                        Map.of(
                                                "condition",
                                                binary("Comparison", "Eq", ref("mode"), ref("blue")),
                                                "body",
                                                binary("LogicalOp", "Or", ref("x"), ref("y")))),
                                "else_body",
                                binary("LogicalOp", "Implies", ref("x"), ref("y"))))));
        fields.add(Map.of(
                "kind",
                node(
                        "InvariantBlock",
                        Map.of("name", Map.of("name", "Safe"), "body", node("BoolLiteral", Map.of("value", true))))));
        var variants = List.of("red", "blue", "green").stream()
                .map(name -> Map.of("kind", node("EnumVariant", Map.of("name", Map.of("name", name)))))
                .toList();
        var effects = new ArrayList<Object>();
        effects.add(clause("when", node("Call", Map.of("function", ref("Inspect"), "args", List.of()))));
        effects.add(clause("ensures", binary("Comparison", "Eq", member("first"), ref("y"))));
        effects.add(clause("ensures", binary("Comparison", "Eq", member("second"), ref("first"))));
        // first starts false; second must observe that input, even after the first effect assigns y.
        return Map.<String, Object>of(
                "module",
                Map.of(
                        "declarations",
                        List.of(
                                block("Enum", "Mode", variants), block("Entity", "Decision", fields),
                                block("Given", "", List.of(assignment("item", ref("Decision")))),
                                        block("Rule", "Swap", effects))));
    }

    private static Map<String, Object> block(String kind, String name, List<?> items) {
        return node("Block", Map.of("kind", kind, "name", Map.of("name", name), "items", items));
    }

    private static Map<String, Object> assignment(String name, Object value) {
        return Map.of("kind", node("Assignment", Map.of("name", Map.of("name", name), "value", value)));
    }

    private static Map<String, Object> clause(String keyword, Object value) {
        return Map.of("kind", node("Clause", Map.of("keyword", keyword, "value", value)));
    }

    private static Map<String, Object> member(String name) {
        return node("MemberAccess", Map.of("object", ref("item"), "field", Map.of("name", name)));
    }

    private static Map<String, Object> ref(String name) {
        return node("Ident", Map.of("name", name));
    }

    private static Map<String, Object> binary(String kind, String op, Object left, Object right) {
        return node(kind, Map.of("op", op, "left", left, "right", right));
    }

    private static Map<String, Object> node(String kind, Map<String, ?> value) {
        return Map.of(kind, value);
    }
}
