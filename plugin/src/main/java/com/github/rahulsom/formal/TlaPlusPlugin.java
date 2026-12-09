package com.github.rahulsom.formal;

public class TlaPlusPlugin extends VerificationPlugin {
    public TlaPlusPlugin() {
        super("tlaplus", "tlc", "Checks TLA+ models with TLC.", "**/*.cfg",
            VerificationTask.Tool.TLC);
    }
}
