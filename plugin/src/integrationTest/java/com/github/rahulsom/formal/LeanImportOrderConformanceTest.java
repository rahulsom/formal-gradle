package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.rahulsom.formal.support.TlcStates;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LeanImportOrderConformanceTest {
    private static final List<String> NAMES = List.of("A", "B.C", "D");

    @TempDir
    Path sources;

    @Test
    void matchesEveryReachableThreeModuleGraphAndSelectedRoot() throws IOException {
        var paths = List.of(sources.resolve("A.lean"), sources.resolve("B/C.lean"), sources.resolve("D.lean"));
        Files.createDirectories(paths.get(1).getParent());
        var cases = new HashMap<Graph, Set<List<Integer>>>();
        for (var state : SelfVerification.states("LeanImportOrder", "edges", "selected", "order", "phase")) {
            var phase = state.get("phase");
            if (phase.equals("ordering")) continue;
            var graph =
                    new Graph(TlcStates.stringTuple(state.get("edges")), Integer.parseInt(state.get("selected")) - 1);
            cases.computeIfAbsent(graph, ignored -> new HashSet<>())
                    .add(phase.equals("cycle") ? List.of() : TlcStates.integerTuple(state.get("order")));
        }
        assertThat(cases).hasSize(512 * NAMES.size());
        for (var entry : cases.entrySet()) {
            var graph = entry.getKey();
            for (int from = 0; from < NAMES.size(); from++) {
                var source = new StringBuilder("module\n/- import Ghost -/\n");
                for (int to = 0; to < NAMES.size(); to++) {
                    if (graph.edges().get(from * NAMES.size() + to).equals("yes")) {
                        source.append("public import ").append(NAMES.get(to)).append('\n');
                    }
                }
                source.append("import Lean\nexample : True := trivial\n");
                Files.writeString(paths.get(from), source);
            }
            var selected = List.of(paths.get(graph.root()));
            if (entry.getValue().contains(List.of())) {
                assertThat(entry.getValue()).containsExactly(List.of());
                assertThatThrownBy(() -> LeanModules.dependencyOrder(sources, selected))
                        .as("%s", graph)
                        .isInstanceOf(IOException.class)
                        .hasMessageContaining("Cyclic Lean module imports");
            } else {
                var order = LeanModules.dependencyOrder(sources, selected).stream()
                        .map(module -> NAMES.indexOf(module.name()) + 1)
                        .toList();
                assertThat(entry.getValue()).as("%s", graph).contains(order);
            }
        }
    }

    @Test
    void rejectsDistinctPathsThatNameTheSameModule() throws IOException {
        Files.writeString(Files.createDirectories(sources.resolve("B")).resolve("C.lean"), "module\n");
        var dotted = Files.writeString(sources.resolve("B.C.lean"), "module\n");
        assertThatThrownBy(() -> LeanModules.dependencyOrder(sources, List.of(dotted)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Multiple Lean sources map to module B.C");
    }

    private record Graph(List<String> edges, int root) {}
}
