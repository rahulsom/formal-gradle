package com.github.rahulsom.formal;

import java.util.List;
import org.gradle.api.Action;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;

/** Configures TLA+ verification and optional Java conformance bindings. */
public abstract class TlaPlusExtension extends VerificationExtension {
    private Action<String> tlapsRepository;

    /** Creates the TLA+ extension. */
    public TlaPlusExtension() {
        getExportCounterexamples().convention(false);
        getTlapsEnabled().convention(false);
        getTlapsVersion().convention(TlapsDistribution.VERSION);
        getTlapsIncludes().convention(List.of("**/*.tla"));
        getTlapsExcludes().convention(List.of());
        getTlapsCommandLine().convention(List.of());
        getTlapsDownloadBaseUrl().convention(TlapsDistribution.DEFAULT_DOWNLOAD_BASE_URL);
    }

    /**
     * Whether to export ordered witness states from expected TLC counterexamples.
     *
     * @return the opt-in counterexample export setting
     */
    public abstract Property<Boolean> getExportCounterexamples();

    /**
     * Whether Gradle's {@code check} lifecycle also runs TLAPS. Defaults to false.
     *
     * @return the opt-in proof checking setting
     */
    public abstract Property<Boolean> getTlapsEnabled();

    /**
     * Selects the TLAPS version, including {@code 1.5.0} for older Linux systems.
     * Also selects the protocol used by a local launcher.
     *
     * @return the release version or tag, defaulting to {@code 1.6.0-pre}
     */
    public abstract Property<String> getTlapsVersion();

    /**
     * Selects the proof modules relative to the TLA+ source directory using Ant-style patterns.
     * Defaults to all {@code .tla} modules.
     *
     * @return the proof module include patterns
     */
    public abstract ListProperty<String> getTlapsIncludes();

    /**
     * Excludes modules from proof checking using source-relative Ant-style patterns.
     *
     * @return the proof module exclude patterns
     */
    public abstract ListProperty<String> getTlapsExcludes();

    /**
     * Sets a local TLAPS executable and optional argument prefix, bypassing automatic provisioning.
     * Defaults to an empty list, which provisions the distribution from {@code tlapsTool}.
     *
     * @return the command prefix for the TLA+ Proof Manager
     */
    public abstract ListProperty<String> getTlapsCommandLine();

    /**
     * Repository base URL for checking the downloaded TLAPS archive's SHA-256 digest.
     * Mirrors must serve an {@code X-Checksum-Sha256} header or a {@code .sha256} sidecar.
     * This property alone does not register an artifact repository.
     *
     * @return the upstream GitHub Releases URL or an HTTPS or file mirror
     */
    public abstract Property<String> getTlapsDownloadBaseUrl();

    /**
     * Optional SHA-256 digest for the resolved TLAPS archive, overriding release metadata or mirror lookup.
     *
     * @return the expected archive digest
     */
    public abstract Property<String> getTlapsToolSha256();

    void tlapsRepository(Action<String> configure) {
        tlapsRepository = configure;
    }

    /** Registers the upstream TLAPS distribution repository explicitly. */
    public void tlapsRepository() {
        tlapsRepository(TlapsDistribution.DEFAULT_DOWNLOAD_BASE_URL);
    }

    /**
     * Registers an exclusive TLAPS mirror repository and uses it for checksum lookup.
     * Call once during configuration; settings-owned repositories can be configured instead.
     *
     * @param url the HTTPS or file repository base URL
     */
    public void tlapsRepository(String url) {
        tlapsRepository.execute(url);
        getTlapsDownloadBaseUrl().set(url);
    }

    /**
     * Selects a TLAPS release for the current platform as a dependency on {@code tlapsTool}.
     *
     * @param version the TLAPS release tag
     * @return dependency notation with the platform classifier and archive extension
     */
    public String tlapsDistribution(String version) {
        return TlapsDistribution.forHost().dependencyNotation(version);
    }
}
