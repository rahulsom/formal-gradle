package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class VerifierProcessTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void filtersEnvironmentUsingPlatformCaseRules(boolean windows) {
        var environment = new HashMap<String, Object>(Map.of(
                "FORMAL_OPENJML_GITHUB_TOKEN",
                "secret",
                "Formal_OpenJml_GitHub_Token",
                "alias",
                "OPENJML_INSTALL",
                "stale",
                "OpenJml_Install",
                "alias",
                "PATH",
                "retained"));
        VerifierProcess.filterEnvironment(environment, List.of("OPENJML_INSTALL"), windows);
        assertThat(environment).doesNotContainKeys("FORMAL_OPENJML_GITHUB_TOKEN", "OPENJML_INSTALL");
        assertThat(environment.containsKey("Formal_OpenJml_GitHub_Token")).isEqualTo(!windows);
        assertThat(environment.containsKey("OpenJml_Install")).isEqualTo(!windows);
        assertThat(environment).containsEntry("PATH", "retained");
    }
}
