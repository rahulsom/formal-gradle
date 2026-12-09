package io.github.rahulsom.formal.support;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Executes Allium commands and validates their JSON diagnostics independently of application models. */
public final class AlliumCli {
    private AlliumCli() {}

    /**
     * Finds a uniquely provisioned Allium executable beneath a tool directory.
     * @param directory the extracted distribution directory
     * @return the single executable
     * @throws IOException if the directory cannot be read or contains zero or multiple launchers
     */
    public static Path findExecutable(Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            var binaries = paths.filter(Files::isRegularFile)
                    .filter(path -> List.of("allium", "allium.exe")
                            .contains(path.getFileName().toString()))
                    .toList();
            if (binaries.size() != 1)
                throw new IOException(
                        "Expected one provisioned Allium executable; clean after changing tool versions: " + binaries);
            return binaries.get(0);
        }
    }

    /**
     * Executes a command, saves combined output, and rejects nonzero exits, error diagnostics, or analysis findings.
     * @param binary the provisioned Allium executable
     * @param command a CLI command such as check, analyse, plan, or parse
     * @param model the specification to examine
     * @param report the destination for combined output
     * @return the parsed JSON object
     * @throws IOException if execution, JSON parsing, or verification fails
     * @throws InterruptedException if the command is interrupted
     */
    public static Map<String, Object> run(Path binary, String command, Path model, Path report)
            throws IOException, InterruptedException {
        Files.createDirectories(report.toAbsolutePath().getParent());
        var builder = new ProcessBuilder(binary.toString(), command, model.toString())
                .redirectErrorStream(true)
                .redirectOutput(report.toFile());
        builder.environment().remove("GITHUB_TOKEN");
        builder.environment().remove("FORMAL_ALLIUM_GITHUB_TOKEN");
        var process = builder.start();
        try {
            return readReport(report, process.waitFor());
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    /**
     * Validates an existing report, including errors reported by CLI versions that exit successfully.
     * @param report the UTF-8 JSON output file
     * @param exitCode the CLI exit status
     * @return the parsed JSON object
     * @throws IOException if the report is invalid or indicates verification failure
     */
    public static Map<String, Object> readReport(Path report, int exitCode) throws IOException {
        if (exitCode != 0) throw new IOException("Allium failed (exit " + exitCode + "); see " + report);
        try (var parser = new JsonFactory().createParser(Files.readString(report))) {
            parser.nextToken();
            var parsed = read(parser);
            if (!(parsed instanceof Map<?, ?> object) || parser.nextToken() != null) {
                throw new IOException("Expected one Allium JSON object: " + report);
            }
            var result = new LinkedHashMap<String, Object>();
            object.forEach((key, value) -> result.put((String) key, value));
            var diagnostics = array(result, "diagnostics", report);
            for (var diagnostic : diagnostics) {
                if (!(diagnostic instanceof Map<?, ?> item))
                    throw new IOException("Invalid Allium diagnostic: " + report);
                if ("error".equalsIgnoreCase(String.valueOf(item.get("severity"))))
                    throw new IOException("Allium diagnostic error; see " + report);
            }
            if (!array(result, "findings", report).isEmpty())
                throw new IOException("Allium process-analysis findings; see " + report);
            return result;
        }
    }

    private static List<?> array(Map<String, Object> report, String name, Path path) throws IOException {
        var value = report.getOrDefault(name, List.of());
        if (value instanceof List<?> list) return list;
        throw new IOException("Invalid Allium " + name + ": " + path);
    }

    private static Object read(JsonParser parser) throws IOException {
        var token = parser.currentToken();
        if (token == null) throw new IOException("Unexpected end of JSON");
        return switch (token) {
            case START_OBJECT -> {
                var object = new LinkedHashMap<String, Object>();
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    if (parser.currentToken() != JsonToken.FIELD_NAME) throw new IOException("Expected JSON field");
                    var key = parser.currentName();
                    parser.nextToken();
                    if (object.containsKey(key)) throw new IOException("Duplicate JSON field: " + key);
                    object.put(key, read(parser));
                }
                yield object;
            }
            case START_ARRAY -> {
                var array = new ArrayList<Object>();
                while (parser.nextToken() != JsonToken.END_ARRAY) array.add(read(parser));
                yield array;
            }
            case VALUE_STRING -> parser.getText();
            case VALUE_TRUE -> true;
            case VALUE_FALSE -> false;
            case VALUE_NULL -> null;
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> parser.getNumberValue();
            default -> throw new IOException("Unexpected JSON token: " + token);
        };
    }
}
