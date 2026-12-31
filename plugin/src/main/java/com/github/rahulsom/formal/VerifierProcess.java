package com.github.rahulsom.formal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import org.gradle.process.ExecOperations;

final class VerifierProcess {
    private VerifierProcess() {}

    static List<String> runtimeIdentity() {
        return List.of("os.name", "os.arch", "os.version", "java.vendor", "java.runtime.version").stream()
                .map(System::getProperty)
                .toList();
    }

    static boolean hasInjectedJvmOptions() {
        return List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS").stream()
                .anyMatch(name -> !System.getenv().getOrDefault(name, "").isBlank());
    }

    static boolean interrupted(Throwable failure) {
        for (var cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException || cause instanceof InterruptedIOException) {
                Thread.currentThread().interrupt();
                return true;
            }
        }
        return false;
    }

    static int execute(ExecOperations operations, List<String> command, Path workingDirectory, Path log)
            throws IOException {
        return execute(operations, command, workingDirectory, log, null);
    }

    static int execute(
            ExecOperations operations, List<String> command, Path workingDirectory, Path log, Consumer<String> onLine)
            throws IOException {
        return execute(operations, command, workingDirectory, log, onLine, List.of());
    }

    static int execute(
            ExecOperations operations,
            List<String> command,
            Path workingDirectory,
            Path log,
            Consumer<String> onLine,
            List<String> excludedEnvironment)
            throws IOException {
        return execute(operations, command, workingDirectory, log, onLine, excludedEnvironment, Map.of());
    }

    static int execute(
            ExecOperations operations,
            List<String> command,
            Path workingDirectory,
            Path log,
            Consumer<String> onLine,
            List<String> excludedEnvironment,
            Map<String, String> environmentOverrides)
            throws IOException {
        try (var output = Files.newOutputStream(log)) {
            // Gradle closes stdout and stderr separately. Keep the shared log open until both finish.
            var sharedLog = new OutputStream() {
                @Override
                public void write(int value) throws IOException {
                    output.write(value);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    output.write(bytes, offset, length);
                }
            };
            return operations
                    .exec(spec -> {
                        spec.workingDir(workingDirectory);
                        spec.commandLine(command);
                        filterEnvironment(
                                spec.getEnvironment(),
                                excludedEnvironment,
                                System.getProperty("os.name")
                                        .toLowerCase(Locale.ROOT)
                                        .startsWith("windows"));
                        spec.environment(environmentOverrides);
                        spec.setStandardOutput(onLine == null ? sharedLog : new LineObserver(sharedLog, onLine));
                        spec.setErrorOutput(sharedLog);
                        spec.setIgnoreExitValue(true);
                    })
                    .getExitValue();
        }
    }

    static void filterEnvironment(Map<String, ?> environment, List<String> excluded, boolean windows) {
        var names = new ArrayList<>(List.of(
                AlliumDistribution.GITHUB_TOKEN_ENV,
                TlapsDistribution.GITHUB_TOKEN_ENV,
                TlaToolDistribution.QUINT_GITHUB_TOKEN_ENV,
                TlaToolDistribution.APALACHE_GITHUB_TOKEN_ENV,
                OpenJmlDistribution.GITHUB_TOKEN_ENV));
        names.add(LeanDistribution.GITHUB_TOKEN_ENV);
        names.addAll(excluded);
        environment
                .keySet()
                .removeIf(key -> windows ? names.stream().anyMatch(key::equalsIgnoreCase) : names.contains(key));
    }

    /** Observes bounded lines on stdout while preserving every byte in the shared log. */
    private static final class LineObserver extends OutputStream {
        private static final int MAX_LINE_BYTES = 2048;

        private final OutputStream log;
        private final Consumer<String> onLine;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private boolean truncated;

        LineObserver(OutputStream log, Consumer<String> onLine) {
            this.log = log;
            this.onLine = onLine;
        }

        @Override
        public void write(int value) throws IOException {
            log.write(value);
            observe(value & 0xff);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            log.write(bytes, offset, length);
            for (int index = offset; index < offset + length; index++) {
                observe(bytes[index] & 0xff);
            }
        }

        private void observe(int value) {
            if (value == '\n') {
                if (truncated) {
                    var characters = CharBuffer.allocate(MAX_LINE_BYTES);
                    StandardCharsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(CodingErrorAction.REPLACE)
                            .onUnmappableCharacter(CodingErrorAction.REPLACE)
                            .decode(ByteBuffer.wrap(line.toByteArray()), characters, false);
                    onLine.accept(characters.flip().toString().stripTrailing() + " [truncated; see verification log]");
                } else onLine.accept(line.toString(StandardCharsets.UTF_8).stripTrailing());
                line.reset();
                truncated = false;
            } else if (line.size() < MAX_LINE_BYTES) {
                line.write(value);
            } else {
                truncated = true;
            }
        }
    }
}
