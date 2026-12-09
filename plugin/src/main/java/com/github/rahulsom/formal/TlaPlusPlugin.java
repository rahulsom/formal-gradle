package com.github.rahulsom.formal;

/**
 * Registers the {@code tlaplus} extension, {@code tlaplusTool} configuration, and {@code tlc} task.
 * The task checks configuration files recursively under {@code src/main/tlaplus} with same-named sibling {@code .tla} modules
 * by default and participates in {@code check}.
 */
public class TlaPlusPlugin extends VerificationPlugin {
    /** Creates the plugin for TLA+ model checking with TLC. */
    public TlaPlusPlugin() {
        super("tlaplus", "tlc", "Checks TLA+ models with TLC.", "**/*.cfg",
            VerificationTask.Tool.TLC);
    }
}
