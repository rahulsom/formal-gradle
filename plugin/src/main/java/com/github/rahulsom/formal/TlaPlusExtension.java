package com.github.rahulsom.formal;

import org.gradle.api.provider.Property;

/** Configures TLA+ verification and optional Java conformance bindings. */
public abstract class TlaPlusExtension extends VerificationExtension {
    /** Creates the TLA+ extension. */
    public TlaPlusExtension() {
        getExportCounterexamples().convention(false);
    }

    /**
     * Whether to export ordered witness states from expected TLC counterexamples.
     *
     * @return the opt-in counterexample export setting
     */
    public abstract Property<Boolean> getExportCounterexamples();
}
