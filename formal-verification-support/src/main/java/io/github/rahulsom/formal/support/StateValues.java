package io.github.rahulsom.formal.support;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Provides typed access to values in one verifier export row or state. */
public class StateValues {
    private final Map<String, String> values;

    private final boolean tlc;

    StateValues(Map<String, String> values, boolean tlc) {
        this.values = values;
        this.tlc = tlc;
    }

    /**
     * Reads text, decoding quoted strings in TLC dumps.
     * @param variable the variable name
     * @return its value
     */
    public String text(String variable) {
        return decode(variable, this::decodeText);
    }

    /**
     * Decodes an integer that fits a Java int.
     * @param variable the variable name
     * @return its value
     */
    public int integer(String variable) {
        return decode(variable, Integer::parseInt);
    }

    /**
     * Decodes an exported Boolean.
     * @param variable the variable name
     * @return its value
     */
    public boolean bool(String variable) {
        return decode(variable, value -> switch (value) {
            case "TRUE" -> true;
            case "FALSE" -> false;
            default -> throw new IllegalArgumentException("Expected TRUE or FALSE");
        });
    }

    /**
     * Decodes a flat TLC tuple or JSON array of integers.
     * @param variable the variable name
     * @return the immutable tuple elements
     */
    public List<Integer> integers(String variable) {
        return decode(variable, tlc ? TlcStates::integerTuple : StringValues::integers);
    }

    /**
     * Decodes a flat TLC tuple or JSON array of strings.
     * @param variable the variable name
     * @return the immutable tuple elements
     */
    public List<String> strings(String variable) {
        return decode(variable, this::decodeStrings);
    }

    /**
     * Maps an exported string to an application value.
     * @param variable the variable name
     * @param mapper the string mapping
     * @param <T> the mapped type
     * @return the mapped value
     */
    public <T> T mappedText(String variable, Function<String, T> mapper) {
        return decode(variable, value -> mapper.apply(decodeText(value)));
    }

    /**
     * Maps the elements of a string tuple or JSON array to application values.
     * @param variable the variable name
     * @param mapper the string mapping
     * @param <T> the mapped type
     * @return the immutable mapped elements
     */
    public <T> List<T> mappedStrings(String variable, Function<String, T> mapper) {
        return decode(
                variable, value -> decodeStrings(value).stream().map(mapper).toList());
    }

    private String decodeText(String value) {
        return tlc ? StringValues.scalar(value) : value;
    }

    private List<String> decodeStrings(String value) {
        return tlc ? TlcStates.stringTuple(value) : StringValues.list(value);
    }

    private <T> T decode(String variable, Function<String, T> decoder) {
        String value = values.get(variable);
        if (value == null) {
            throw new IllegalArgumentException("Missing state value " + variable);
        }
        try {
            return decoder.apply(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid state value for " + variable + ": " + value, e);
        }
    }
}
