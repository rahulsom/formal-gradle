package com.github.rahulsom.formal;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** A deterministic subprocess keeps batch conformance independent of TLC's own model checker. */
public final class VerificationProcess {
    private VerificationProcess() {}

    public static void main(String[] args) throws Exception {
        var configuration = Path.of(args[Arrays.asList(args).indexOf("-config") + 1]);
        System.out.println("fixture executed");
        System.exit(Files.readString(configuration).equals("pass") ? 0 : 1);
    }
}
