package com.github.rahulsom.formal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rahulsom.formal.support.TlcStates;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StateBindingsTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"List", "TlcStates", "StateTable"})
    void rejectsFieldsThatShadowGeneratedHelpers(String name) {
        var failure = assertThrows(IllegalArgumentException.class, () -> generate(name + " int"));
        assertTrue(failure.getMessage().contains("Duplicate or reserved field " + name), failure::getMessage);
    }

    @Test
    void rejectsFieldsThatShadowBindingEnums() {
        var failure = assertThrows(IllegalArgumentException.class, () -> generate("""
            Phase int
            phase enum Phase READY=ready
            """));
        assertTrue(failure.getMessage().contains("Field Phase conflicts with a binding enum"), failure::getMessage);
    }

    @Test
    void compilesEnumMappingsWithNamesThatCouldShadowGeneratedCode() throws Exception {
        var source = generate("phase enum IllegalArgumentException value=ready _value=waiting");
        var classpath = Path.of(TlcStates.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertEquals(
                0,
                compiler.run(
                        null, null, null, "--release", "17", "-classpath", classpath.toString(), source.toString()));
    }

    @Test
    void infersTypesFromAnInfixTlcConjunction() throws Exception {
        var model = Files.writeString(directory.resolve("Stock.tla"), """
            ---- MODULE Stock ----
            EXTENDS Naturals
            VARIABLES ready, count
            TypeOK == ready \\in BOOLEAN /\\ count \\in Nat
            ====
            """);
        var inferred = BindingInference.infer(StateBindings.Format.TLC, model, null);
        assertEquals(Map.of("ready", "boolean", "count", "int"), inferred);
    }

    @Test
    void ignoresLogicalOperatorsInsideTlcStringLiterals() throws Exception {
        var model = Files.writeString(directory.resolve("Stock.tla"), """
            ---- MODULE Stock ----
            EXTENDS Naturals
            VARIABLES phase, count
            TypeOK == phase \\in {"a=>b", "a<=>b", "a/\\\\b", "a\\\\/b", "a\\\"=>b"}
                      /\\ count \\in Nat
            ====
            """);
        assertEquals(
                Map.of("phase", "string", "count", "int"),
                BindingInference.infer(StateBindings.Format.TLC, model, null));
    }

    @Test
    void leavesTypesUnresolvedForAnActualTlcDisjunction() throws Exception {
        var model = Files.writeString(directory.resolve("Stock.tla"), """
            ---- MODULE Stock ----
            EXTENDS Naturals
            VARIABLES phase, count
            TypeOK == phase \\in {"a"} \\/ count \\in Nat
            ====
            """);
        var inferred = BindingInference.infer(StateBindings.Format.TLC, model, null);
        assertEquals(Set.of("phase", "count"), inferred.keySet());
        assertNull(inferred.get("phase"));
        assertNull(inferred.get("count"));
    }

    @Test
    void leavesAlloyIntegerFixturesUnresolved() throws Exception {
        var model = Files.writeString(directory.resolve("Stock.als"), """
            one sig Item {}
            fun count[item: Item]: Int { 1 }
            fun label[item: Item]: String { "one" }
            """);
        var plan = Files.writeString(directory.resolve("Stock.export"), """
            input item Item
            fixture count count item
            fixture label label item
            output total count
            replace count 1 one
            """);
        var inferred = BindingInference.infer(StateBindings.Format.ALLOY, model, plan);
        assertTrue(inferred.containsKey("count"));
        assertNull(inferred.get("count"));
        assertEquals("string", inferred.get("label"));
        assertEquals("int", inferred.get("total"));
    }

    private Path generate(String fields) throws Exception {
        var schema = Files.writeString(directory.resolve("Stock.bindings"), "package sample\n" + fields + "\n");
        var output = directory.resolve("generated");
        StateBindings.generate(StateBindings.Format.TLC, directory, output, List.of(schema), List.of(), null);
        return output.resolve("sample/StockState.java");
    }
}
