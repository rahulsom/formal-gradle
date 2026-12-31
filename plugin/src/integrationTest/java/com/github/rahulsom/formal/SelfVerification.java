package com.github.rahulsom.formal;

import io.github.rahulsom.formal.support.StateExports;
import io.github.rahulsom.formal.support.TlcStates;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.gradle.testkit.runner.GradleRunner;

final class SelfVerification {
    private SelfVerification() {}

    static Path exports() {
        return VerifiedModels.EXPORTS;
    }

    static List<Map<String, String>> states(String model, String... columns) {
        try (var states = TlcStates.stream(exports().resolve(model + ".states.dump"), List.of(columns))) {
            return states.map(state ->
                            Stream.of(columns).collect(Collectors.toUnmodifiableMap(column -> column, state::get)))
                    .distinct()
                    .toList();
        }
    }

    private static final class VerifiedModels {
        private static final Path EXPORTS = verify();

        private static Path verify() {
            try {
                var testKitHome = Path.of(System.getProperty("formalGradleTestKitHome"));
                var project = Files.createTempDirectory(Files.createDirectories(testKitHome), "self-verification-");
                var models =
                        Path.of(System.getProperty("formalGradleCheckoutDir")).resolve("src/main/tlaplus");
                try (var paths = Files.walk(models)) {
                    for (var model : paths.filter(Files::isRegularFile).toList()) {
                        var target = project.resolve("src/main/tlaplus").resolve(models.relativize(model));
                        Files.createDirectories(target.getParent());
                        Files.copy(model, target);
                    }
                }
                Files.writeString(project.resolve("settings.gradle.kts"), /* language=kotlin */ """
                    rootProject.name = "self-verification"
                    """);
                Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
                    plugins {
                        id("io.github.rahulsom.formal.tlaplus")
                    }
                    tlaplus {
                        repository()
                        exportStates.set(true)
                        exportCounterexamples.set(true)
                    }
                    """);
                GradleRunner.create()
                        .withPluginClasspath()
                        .withProjectDir(project.toFile())
                        .withTestKitDir(testKitHome.resolve("shared").toFile())
                        .withArguments(
                                "tlc", "--configuration-cache", "--console=plain", "--max-workers=2", "--no-watch-fs")
                        .build();

                var exports = project.resolve("build/formal/tlaplus");
                System.setProperty(StateExports.directoryProperty("tlaplus"), exports.toString());
                return exports;
            } catch (IOException e) {
                throw new UncheckedIOException("Could not prepare the self-verification build", e);
            }
        }
    }
}
