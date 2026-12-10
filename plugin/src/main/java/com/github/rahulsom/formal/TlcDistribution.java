package com.github.rahulsom.formal;

import java.util.List;

final class TlcDistribution {
    static final String VERSION = "1.7.4";
    static final List<String> ARGUMENTS = List.of("-workers", "1", "-seed", "1", "-fp", "0", "-fpmem", "0.1");

    private TlcDistribution() {}

    static String checksum(String version) {
        // A version override must never be checked against a different release's digest.
        return VERSION.equals(version) ? "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88" : null;
    }
}
