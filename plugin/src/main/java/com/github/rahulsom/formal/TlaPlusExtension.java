package com.github.rahulsom.formal;

import java.util.List;
import org.gradle.api.Action;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.jvm.toolchain.JavaLauncher;

/** Configures TLA+ verification and optional Java conformance bindings. */
public abstract class TlaPlusExtension extends VerificationExtension {
    private Action<String> tlapsRepository;
    private Action<String> quintRepository;
    private Action<String> apalacheRepository;

    /** Creates the TLA+ extension. */
    public TlaPlusExtension() {
        getQuintDownloadBaseUrl().convention(TlaToolDistribution.QUINT_DOWNLOAD_BASE_URL);
        getQuintEnabled().convention(false);
        getQuintVersion().convention("0.35.1");
        getQuintIncludes().convention(List.of("**/*.qnt"));
        getQuintExcludes().convention(List.of());
        getQuintCommandLine().convention(List.of());
        getQuintArguments().convention(List.of("test", "--seed=1", "--backend=typescript"));
        getApalacheDownloadBaseUrl().convention(TlaToolDistribution.APALACHE_DOWNLOAD_BASE_URL);
        getApalacheEnabled().convention(false);
        getApalacheVersion().convention("0.63.0");
        getApalacheIncludes().convention(List.of("**/*.tla"));
        getApalacheExcludes().convention(List.of());
        getApalacheCommandLine().convention(List.of());
        getApalacheArguments().convention(List.of("check", "--length=10"));
        getExportCounterexamples().convention(false);
        getTlapsEnabled().convention(false);
        getTlapsDirectGitHubDownload().convention(false);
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
     * Opts in to downloading the default rolling TLAPS release by GitHub asset ID.
     * This mode uses GitHub's published SHA-256 digest and bypasses Gradle dependency resolution for that archive.
     *
     * @return whether to use direct GitHub provisioning, defaulting to false
     */
    public abstract Property<Boolean> getTlapsDirectGitHubDownload();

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
     * Optional SHA-256 digest for the resolved TLAPS archive. With direct GitHub provisioning,
     * the pin must match the selected asset's published digest.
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

    /** {@return whether Gradle's check lifecycle runs Quint, defaulting to false} */
    public abstract Property<Boolean> getQuintEnabled();

    /** {@return the Quint release version, defaulting to 0.35.1} */
    public abstract Property<String> getQuintVersion();

    /** {@return source-relative Ant-style Quint include patterns} */
    public abstract ListProperty<String> getQuintIncludes();

    /** {@return source-relative Ant-style Quint exclude patterns} */
    public abstract ListProperty<String> getQuintExcludes();

    /** {@return a local Quint launcher prefix, or an empty list for automatic provisioning} */
    public abstract ListProperty<String> getQuintCommandLine();

    /** {@return the Quint subcommand and options preceding the module path} */
    public abstract ListProperty<String> getQuintArguments();

    /** {@return an optional SHA-256 pin overriding repository checksum lookup} */
    public abstract Property<String> getQuintToolSha256();

    /** {@return the HTTPS or file base URL for checksum lookup, independent of repository registration} */
    public abstract Property<String> getQuintDownloadBaseUrl();

    void quintRepository(Action<String> configure) {
        quintRepository = configure;
    }

    /** Registers the upstream Quint release repository explicitly. */
    public void quintRepository() {
        quintRepository(TlaToolDistribution.QUINT_DOWNLOAD_BASE_URL);
    }

    /**
     * Registers an exclusive Quint mirror repository and uses it for checksum lookup.
     * @param url the HTTPS or file repository base URL
     */
    public void quintRepository(String url) {
        quintRepository.execute(url);
        getQuintDownloadBaseUrl().set(url);
    }

    /**
     * Selects a Quint distribution dependency.
     * @param version the release version without a leading v
     * @return the dependency notation for Quint
     */
    public String quintDistribution(String version) {
        return TlaToolDistribution.quint().dependencyNotation(version);
    }

    /** {@return the Java launcher for managed Apalache, defaulting to a Java 21 toolchain} */
    public abstract Property<JavaLauncher> getApalacheJavaLauncher();

    /** {@return whether Gradle's check lifecycle runs Apalache, defaulting to false} */
    public abstract Property<Boolean> getApalacheEnabled();

    /** {@return the Apalache release version, defaulting to 0.63.0} */
    public abstract Property<String> getApalacheVersion();

    /** {@return source-relative Ant-style Apalache include patterns} */
    public abstract ListProperty<String> getApalacheIncludes();

    /** {@return source-relative Ant-style Apalache exclude patterns} */
    public abstract ListProperty<String> getApalacheExcludes();

    /** {@return a local Apalache launcher prefix, or an empty list for automatic provisioning} */
    public abstract ListProperty<String> getApalacheCommandLine();

    /** {@return the Apalache subcommand and options preceding the module path} */
    public abstract ListProperty<String> getApalacheArguments();

    /** {@return an optional SHA-256 pin overriding repository checksum lookup} */
    public abstract Property<String> getApalacheToolSha256();

    /** {@return the HTTPS or file base URL for checksum lookup, independent of repository registration} */
    public abstract Property<String> getApalacheDownloadBaseUrl();

    void apalacheRepository(Action<String> configure) {
        apalacheRepository = configure;
    }

    /** Registers the upstream Apalache release repository explicitly. */
    public void apalacheRepository() {
        apalacheRepository(TlaToolDistribution.APALACHE_DOWNLOAD_BASE_URL);
    }

    /**
     * Registers an exclusive Apalache mirror repository and uses it for checksum lookup.
     * @param url the HTTPS or file repository base URL
     */
    public void apalacheRepository(String url) {
        apalacheRepository.execute(url);
        getApalacheDownloadBaseUrl().set(url);
    }

    /**
     * Selects an Apalache distribution dependency.
     * @param version the release version without a leading v
     * @return the dependency notation for Apalache
     */
    public String apalacheDistribution(String version) {
        return TlaToolDistribution.apalache().dependencyNotation(version);
    }
}
