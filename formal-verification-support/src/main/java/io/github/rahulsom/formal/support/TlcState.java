package io.github.rahulsom.formal.support;

import java.util.Map;

/** Provides typed access to the raw values in one exported TLC state. */
public final class TlcState extends StateValues {
    TlcState(Map<String, String> values) {
        super(values, true);
    }
}
