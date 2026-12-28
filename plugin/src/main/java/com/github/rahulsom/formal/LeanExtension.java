package com.github.rahulsom.formal;

import org.gradle.api.provider.Property;

/** Configures Lean source verification and its downloadable distribution. */
public abstract class LeanExtension extends VerificationExtension {
    /** Creates the Lean extension with conventions supplied by {@link LeanPlugin}. */
    public LeanExtension() {}

    /** {@return the Lean release version, defaulting to 4.37.1} */
    public abstract Property<String> getVersion();

    /**
     * Returns the release repository base URL used to resolve Lean distributions.
     * Changing this property does not configure Gradle's artifact repositories.
     *
     * @return the absolute HTTPS or file repository base URL
     */
    public abstract Property<String> getDownloadBaseUrl();

    /**
     * Selects a Lean release for the current platform as a dependency on {@code leanTool}.
     *
     * @param version the Lean release version without a leading v
     * @return the dependency notation including the platform classifier and ZIP extension
     */
    public String distribution(String version) {
        return LeanDistribution.forHost().dependencyNotation(version);
    }
}
