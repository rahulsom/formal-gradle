package io.github.rahulsom.formal.support;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

final class StringValues {
    private static final JsonFactory JSON = new JsonFactory();

    private StringValues() {}

    static String scalar(String value) {
        try (var parser = JSON.createParser(value)) {
            if (parser.nextToken() != JsonToken.VALUE_STRING) {
                throw new IllegalArgumentException("Expected a quoted string: " + value);
            }
            var text = parser.getText();
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException("Unexpected content after string: " + value);
            }
            return text;
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid quoted string: " + value, e);
        }
    }

    static List<String> list(String value) {
        try (var parser = JSON.createParser(value)) {
            if (parser.nextToken() != JsonToken.START_ARRAY) {
                throw new IllegalArgumentException("Expected a JSON string list: " + value);
            }
            var strings = new ArrayList<String>();
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                if (parser.currentToken() != JsonToken.VALUE_STRING) {
                    throw new IllegalArgumentException("Expected a JSON string element: " + value);
                }
                strings.add(parser.getText());
            }
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException("Unexpected content after string list: " + value);
            }
            return List.copyOf(strings);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid JSON string list: " + value, e);
        }
    }

    static List<Integer> integers(String value) {
        try (var parser = JSON.createParser(value)) {
            if (parser.nextToken() != JsonToken.START_ARRAY) {
                throw new IllegalArgumentException("Expected an integer array: " + value);
            }
            var integers = new ArrayList<Integer>();
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                if (parser.currentToken() != JsonToken.VALUE_NUMBER_INT) {
                    throw new IllegalArgumentException("Expected an integer element: " + value);
                }
                integers.add(parser.getIntValue());
            }
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException("Unexpected content after integer array: " + value);
            }
            return List.copyOf(integers);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid integer array: " + value, e);
        }
    }
}
