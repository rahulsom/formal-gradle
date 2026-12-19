package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.rahulsom.formal.AlliumOutcomeState.Diagnostics;
import com.github.rahulsom.formal.AlliumOutcomeState.Phase;
import com.github.rahulsom.formal.AlliumOutcomeState.Schema;
import io.github.rahulsom.formal.support.AlliumCli;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class AlliumOutcomeConformanceTest {
    @TempDir
    Path directory;

    static List<AlliumOutcomeState> decisions() {
        SelfVerification.exports();
        try (var states = AlliumOutcomeState.stream()) {
            return states.filter(state -> state.phase() == Phase.DECIDED).toList();
        }
    }

    static Stream<AlliumOutcomeState> outcomes() {
        return decisions().stream();
    }

    @ParameterizedTest
    @MethodSource("outcomes")
    void reportAcceptanceMatchesTheModel(AlliumOutcomeState state) throws Exception {
        var report = Files.writeString(directory.resolve("report.json"), report(state));
        var exitCode = state.exitCode();
        if (state.accepted()) {
            assertThatCode(() -> AlliumCli.readReport(report, exitCode)).doesNotThrowAnyException();
        } else {
            assertThatThrownBy(() -> AlliumCli.readReport(report, exitCode)).isInstanceOf(IOException.class);
        }
    }

    private static String report(AlliumOutcomeState state) {
        var diagnostics = switch (state.diagnostics()) {
            case NONE -> "[]";
            case WARNING -> "[{\"severity\":\"warning\"}]";
            case ERROR -> "[{\"severity\":\"error\"}]";
            case MIXED_CASE -> "[{\"severity\":\"eRrOr\"}]";
            case MIXED -> "[{\"severity\":\"warning\"},{\"severity\":\"error\"}]";
        };
        var findings = state.findings() ? "[{\"reason\":\"cycle\"}]" : "[]";
        var body = "\"diagnostics\":" + diagnostics + ",\"findings\":" + findings;
        return switch (state.schema()) {
            case OBJECT -> "{" + body + "}";
            case MALFORMED -> "{" + body;
            case ARRAY -> "[{" + body + "}]";
            case TRAILING -> "{" + body + "} {}";
            case DUPLICATE -> "{\"module\":1,\"module\":2," + body + "}";
            case INVALID_DIAGNOSTICS -> "{\"diagnostics\":{},\"findings\":" + findings + "}";
            case INVALID_FINDINGS -> "{\"diagnostics\":" + diagnostics + ",\"findings\":null}";
            case INVALID_DIAGNOSTIC -> "{\"diagnostics\":[null],\"findings\":" + findings + "}";
        };
    }

    @Test
    void coversEveryInputCombinationIncludingWarningsAndMixedDiagnostics() {
        var states = decisions();
        var expected = Set.of(0, 1, 12, 255).stream()
                .flatMap(exit -> Stream.of(Schema.values())
                        .flatMap(schema -> Stream.of(Diagnostics.values())
                                .flatMap(diagnostic -> Stream.of(true, false)
                                        .map(findings -> List.of(exit, schema, diagnostic, findings)))))
                .collect(Collectors.toSet());
        assertThat(states).hasSize(320);
        assertThat(states.stream()
                        .map(state -> List.of(state.exitCode(), state.schema(), state.diagnostics(), state.findings()))
                        .collect(Collectors.toSet()))
                .isEqualTo(expected);
        assertThat(states.stream().filter(AlliumOutcomeState::accepted)).hasSize(2);
    }
}
