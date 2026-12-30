package com.github.rahulsom.formal;

import org.gradle.api.Action;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;

/**
 * Configures source selection and an optional local launcher for a verifier.
 * Each language plugin registers its own extension and supplies the language-specific defaults.
 */
public abstract class VerificationExtension {
    private Action<String> repository;
    private String upstreamRepository;

    void repositories(Action<String> configure, String upstream) {
        repository = configure;
        upstreamRepository = upstream;
    }

    /**
     * Adds an exclusive repository for this verifier using its upstream distribution URL.
     * Repository registration is explicit so settings-owned repositories remain supported.
     */
    public void repository() {
        repository(upstreamRepository);
    }

    /**
     * Adds an exclusive repository for this verifier's distribution using a mirror URL.
     * Allium uses the same URL for checksum lookup unless overridden afterwards.
     * Call once during project configuration; centralized builds can instead declare their repository in settings.
     *
     * @param url the HTTPS or file repository base URL
     */
    public void repository(String url) {
        repository.execute(url);
    }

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

    /**
     * SHA-256 pin for a resolved tool distribution; TLC supplies a pin for its default release.
     * Overrides remain optional, and custom launchers bypass this check.
     *
     * @return optional SHA-256 pin for a resolved tool distribution; custom launchers bypass this check
     */
    public abstract Property<String> getToolSha256();

    /**
     * Arguments for forked JVM verifiers; defaults to a 512 MB maximum heap.
     *
     * @return arguments for forked JVM verifiers; defaults to a 512 MB maximum heap
     */
    public abstract ListProperty<String> getJvmArguments();

    /**
     * TLC arguments; defaults to one worker, seed 1, fingerprint 0, and a 0.1 fingerprint-memory fraction.
     *
     * @return additional TLC arguments, such as worker count and fingerprint settings
     */
    public abstract ListProperty<String> getArguments();

    /**
     * Whether primary TLC configurations and Alloy or Allium export plans produce conformance data.
     * When enabled, Java tests depend on verification, track dump and TSV exports, and receive
     * {@code formal.<language>.exportDirectory}.
     * Allium finite snapshot exports require an export plan for each selected model,
     * preferably declared with {@code @formal.export} comments.
     * Defaults to enabled for Java projects with generated binding consumers and eligible models,
     * unless binding generation is disabled or a custom launcher is configured.
     * All selected Allium specifications must have export plans for automatic exports.
     *
     * @return whether the verifier produces conformance data
     */
    public abstract Property<Boolean> getExportStates();

    /**
     * Generates Java test bindings from {@code @formal.binding} comments in selected models. Enabled by default.
     * @return whether to generate Java test bindings
     */
    public abstract Property<Boolean> getGenerateBindings();

    /**
     * Overrides the Java package and enables automatic binding discovery from selected specifications.
     * Without this option, bindings use the project group when it is a valid Java package,
     * otherwise {@code formal.generated.<language>}.
     * An explicit {@code @formal.binding package} declaration takes precedence.
     * @return the optional Java package override and source-discovery opt-in
     */
    public abstract Property<String> getBindingPackage();

    /**
     * Directory for exported data; defaults to {@code build/formal/<language>}.
     *
     * @return directory for exported data; defaults to {@code build/formal/<language>}
     */
    public abstract DirectoryProperty getExportDirectory();

    /**
     * Whether Alloy commands must explicitly declare and satisfy {@code expect 0} or {@code expect 1}.
     *
     * @return whether Alloy commands must explicitly declare and satisfy {@code expect 0} or {@code expect 1}
     */
    public abstract Property<Boolean> getRequireExpectations();
}
