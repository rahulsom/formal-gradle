package com.github.rahulsom.formal;

import java.util.List;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;

/** Configures Java source selection and the managed OpenJML distribution shared by ESC and RAC tasks. */
public abstract class OpenJmlExtension {
    /** Creates the extension with the current OpenJML release and no additional compiler arguments. */
    public OpenJmlExtension() {
        getVersion().convention(OpenJmlDistribution.VERSION);
        getDownloadBaseUrl().convention(OpenJmlDistribution.DOWNLOAD_BASE_URL);
        getArguments().convention(List.of());
    }

    /** {@return the OpenJML release version, defaulting to 21.0.29} */
    public abstract Property<String> getVersion();

    /** {@return the HTTPS or file release mirror, defaulting to the upstream GitHub release repository} */
    public abstract Property<String> getDownloadBaseUrl();

    /** {@return an optional SHA-256 pin overriding upstream or mirror checksum lookup} */
    public abstract Property<String> getToolSha256();

    /** {@return the Java files to verify, defaulting to the main Java source set} */
    public abstract ConfigurableFileCollection getSources();

    /** {@return directories containing separate JML specifications, defaulting to the main Java source roots} */
    public abstract ConfigurableFileCollection getSpecificationPath();

    /** {@return additional compiler options shared by ESC and RAC, defaulting to an empty list} */
    public abstract ListProperty<String> getArguments();
}
