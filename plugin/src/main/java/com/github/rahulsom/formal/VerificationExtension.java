package com.github.rahulsom.formal;

import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.ListProperty;

/**
 * Configures source selection and an optional local launcher for a verifier.
 * Each language plugin registers its own extension and supplies the language-specific defaults.
 */
public abstract class VerificationExtension {
    /** Creates an extension whose managed properties and conventions are supplied by Gradle and the plugin. */
    public VerificationExtension() {}

    /**
     * Returns the root against which source patterns are evaluated.
     * Defaults to {@code src/main/allium}, {@code src/main/tlaplus}, or {@code src/main/alloy}.
     *
     * @return the verifier's source directory
     */
    public abstract DirectoryProperty getSourceDirectory();

    /**
     * Returns the Ant-style include patterns relative to the source directory.
     * Defaults to the language's file pattern: <code>**&#47;*.allium</code>, <code>**&#47;*.cfg</code>, or <code>**&#47;*.als</code>.
     * Custom patterns further restrict that language's files.
     *
     * @return the source include patterns
     */
    public abstract ListProperty<String> getIncludes();

    /**
     * Returns the Ant-style exclude patterns relative to the source directory.
     * Defaults to an empty list.
     *
     * @return the source exclude patterns
     */
    public abstract ListProperty<String> getExcludes();

    /**
     * Returns a launcher and any arguments that precede the generated verification arguments.
     * An empty list, the default, selects the distribution from the language's tool configuration.
     * A custom command bypasses distribution resolution and must include any subcommand such as
     * {@code allium check} or {@code alloy exec}.
     *
     * @return the optional launcher command and argument prefix
     */
    public abstract ListProperty<String> getCommandLine();
}
