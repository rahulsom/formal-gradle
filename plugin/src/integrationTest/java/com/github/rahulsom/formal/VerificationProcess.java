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
        System.out.println("TMPDIR=" + System.getProperty("java.io.tmpdir"));
        var outcome = Files.readString(configuration);
        if (outcome.equals("wait")) {
            System.out.println("PID=" + ProcessHandle.current().pid());
            System.out.flush();
            Thread.sleep(60000);
        }
        var dump = Arrays.asList(args).indexOf("-dump");
        if (dump >= 0) Files.writeString(Path.of(args[dump + 1] + ".dump"), "State 1:\nvalue = TRUE\n");
        if (outcome.equals("block-report")) {
            var reports = Path.of(args[Arrays.asList(args).indexOf("-metadir") + 1])
                    .getParent()
                    .getParent();
            Files.createDirectories(reports.resolve("Z.cfg/verification.log"));
        }
        if (outcome.equals("pass")) System.out.println("Model checking completed. No error has been found.");
        System.exit(outcome.equals("pass") || outcome.equals("malformed") || outcome.equals("block-report") ? 0 : 1);
    }
}
