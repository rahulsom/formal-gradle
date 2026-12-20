package com.github.rahulsom.formal;

import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.provider.ValueSource;
import org.gradle.api.provider.ValueSourceParameters;

/** Tracks the proof task's actual module selection as a configuration-cache input. */
public abstract class ProofSources implements ValueSource<Boolean, ProofSources.Parameters> {
    /** Creates a source query whose parameters are supplied by Gradle. */
    public ProofSources() {}

    /** Supplies the final module collection, including task-level overrides. */
    public interface Parameters extends ValueSourceParameters {
        /** {@return the proof task's selected module files} */
        ConfigurableFileCollection getModules();
    }

    /** {@return whether any selected module requires a proof checker} */
    @Override
    public Boolean obtain() {
        return !getParameters().getModules().isEmpty();
    }
}
