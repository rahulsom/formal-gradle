package com.github.rahulsom.formal;

import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;

/** Configures Allium sources, a local launcher, and the checksum repository for downloaded distributions. */
public abstract class AlliumExtension extends VerificationExtension {
    /** Creates the Allium extension with conventions supplied by {@link AlliumPlugin}. */
    public AlliumExtension() {}

    /**
     * Returns the repository base URL used to verify the resolved Allium archive's SHA-256 checksum.
     * Defaults to the {@code formal.allium.downloadBaseUrl} Gradle property, or the upstream GitHub Releases URL.
     * Mirrors must serve {@code v<version>/<archive>} with an {@code X-Checksum-Sha256} header or
     * a corresponding {@code .sha256} sidecar.
     * Changing this property does not configure Gradle's artifact repositories.
     *
     * @return the checksum repository's absolute HTTP, HTTPS, or file URL
     */
    public abstract Property<String> getDownloadBaseUrl();

    /**
     * CLI commands for {@code alliumCheck}; defaults to {@code check}.
     * Prefer {@code alliumAnalyse}, {@code alliumPlan}, and {@code alliumParse} for independent commands.
     * Checking a sibling finite export plan also requires {@code parse}, which the task adds automatically.
     *
     * @return CLI commands to execute and validate for each model; defaults to {@code check}
     */
    public abstract ListProperty<String> getCommands();

    /**
     * Selects dependency coordinates for an Allium release matching the operating system and architecture running Gradle.
     * Use the result as a dependency on {@code alliumTool} to override the default release.
     *
     * @param version the Allium release version without a leading {@code v}
     * @return the dependency notation including the platform classifier and archive extension
     * @throws org.gradle.api.GradleException if no bundled distribution supports the current platform
     */
    public String distribution(String version) {
        return AlliumDistribution.forHost().dependencyNotation(version);
    }
}
