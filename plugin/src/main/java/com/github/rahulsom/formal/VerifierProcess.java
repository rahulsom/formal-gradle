package com.github.rahulsom.formal;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.gradle.process.ExecOperations;

final class VerifierProcess {
    private VerifierProcess() {}

    static int execute(ExecOperations operations, List<String> command, Path workingDirectory, Path log)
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
                        spec.getEnvironment().remove(AlliumDistribution.GITHUB_TOKEN_ENV);
                        spec.getEnvironment().remove(TlapsDistribution.GITHUB_TOKEN_ENV);
                        spec.setStandardOutput(sharedLog);
                        spec.setErrorOutput(sharedLog);
                        spec.setIgnoreExitValue(true);
                    })
                    .getExitValue();
        }
    }
}
