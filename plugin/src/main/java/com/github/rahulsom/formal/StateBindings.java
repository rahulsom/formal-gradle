package com.github.rahulsom.formal;

import io.github.rahulsom.formal.support.AlliumTable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import javax.lang.model.SourceVersion;

final class StateBindings {
    enum Format {
        TLC(".tla", "TlcStates"),
        ALLOY(".als", "StateTable"),
        ALLIUM(".allium", "StateTable");

        final String extension;
        final String reader;

        Format(String extension, String reader) {
            this.extension = extension;
            this.reader = reader;
        }

        String streamArguments(String modelPath) {
            return this == TLC
                    ? quote(modelPath)
                    : quote(name().toLowerCase(java.util.Locale.ROOT)) + ", " + quote(modelPath);
        }
    }

    private static final Set<String> RESERVED_FIELDS = Set.of(
            "clone",
            "finalize",
            "getClass",
            "hashCode",
            "notify",
            "notifyAll",
            "toString",
            "wait",
            "stream",
            "List",
            "TlcStates",
            "StateTable");

    private StateBindings() {}

    // The plugin build uses this entry point to generate bindings for its own tests.
    public static void main(String[] args) throws IOException {
        Path source = Path.of(args[0]);
        generate(
                Format.TLC,
                source,
                Path.of(args[1]),
                List.of(args).subList(2, args.length).stream()
                        .map(source::resolve)
                        .toList(),
                List.of(),
                null);
    }

    static void generate(
            Format format, Path source, Path output, List<Path> schemas, List<Path> specifications, String packageName)
            throws IOException {
        var bindingPaths = new java.util.TreeSet<>(schemas);
        if (packageName != null) {
            for (var specification : specifications) {
                Path model = format == Format.TLC ? sibling(specification, ".tla") : specification;
                Path plan = sibling(model, ".export");
                if (format == Format.TLC ? Files.isRegularFile(model) : Files.isRegularFile(plan)) {
                    bindingPaths.add(sibling(model, ".bindings"));
                }
            }
        }
        var sources = new LinkedHashMap<Path, String>();
        for (var schema : bindingPaths) {
            var relative = source.relativize(schema);
            var module = schema.getFileName().toString().replaceFirst("\\.bindings$", "");
            requireIdentifier(module, schema);
            var name = module + "State";
            Path model = sibling(schema, format.extension);
            Path plan = sibling(schema, ".export");
            boolean explicit = Files.isRegularFile(schema);
            var binding = read(schema, name, packageName, explicit, () -> BindingInference.infer(format, model, plan));
            if (format != Format.TLC) {
                validateColumns(format, schema, binding, plan);
            }
            var modulePath = sibling(relative, format.extension).toString().replace(java.io.File.separatorChar, '/');
            var target = output.resolve(binding.packageName().replace('.', '/')).resolve(name + ".java");
            if (sources.putIfAbsent(target, binding.javaSource(format, name, modulePath)) != null) {
                throw invalid(schema, "Duplicate generated type " + binding.packageName() + "." + name);
            }
        }
        if (Files.exists(output)) {
            try (var paths = Files.walk(output)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
        Files.createDirectories(output);
        for (var entry : sources.entrySet()) {
            Files.createDirectories(entry.getKey().getParent());
            Files.writeString(entry.getKey(), entry.getValue());
        }
    }

    private static Path sibling(Path path, String extension) {
        String name = path.getFileName().toString();
        return path.resolveSibling(name.substring(0, name.lastIndexOf('.')) + extension);
    }

    private static void validateColumns(Format format, Path schema, Binding binding, Path plan) throws IOException {
        if (!Files.isRegularFile(plan)) {
            throw invalid(schema, "Missing sibling export plan " + plan.getFileName());
        }
        List<String> columns;
        try {
            columns = format == Format.ALLIUM
                    ? AlliumTable.exportColumns(Files.readAllLines(plan))
                    : AlloyExportPlan.read(plan).columns().stream()
                            .map(column -> column[1])
                            .toList();
        } catch (IllegalArgumentException e) {
            throw invalid(schema, "Invalid export plan " + plan.getFileName() + ": " + e.getMessage());
        }
        if (columns.size() != new HashSet<>(columns).size()) {
            throw invalid(schema, "Duplicate columns in " + plan.getFileName() + ": " + columns);
        }
        for (var field : binding.fields()) {
            if (!columns.contains(field.name())) {
                throw invalid(
                        schema,
                        "Column '" + field.name() + "' is not exported by " + plan.getFileName()
                                + "; available columns: " + columns);
            }
        }
    }

    @FunctionalInterface
    private interface InferredFields {
        Map<String, String> read() throws IOException;
    }

    private static Binding read(
            Path schema, String className, String defaultPackage, boolean explicit, InferredFields inference)
            throws IOException {
        var lines = explicit
                ? Files.readAllLines(schema).stream()
                        .map(String::strip)
                        .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                        .toList()
                : List.<String>of();
        String packageName = defaultPackage;
        if (!lines.isEmpty() && lines.get(0).startsWith("package ")) {
            packageName = lines.get(0).substring("package ".length()).strip();
            lines = lines.subList(1, lines.size());
        }
        if (packageName == null) {
            throw invalid(schema, "Declare a package in the schema or configure bindingPackage");
        }
        for (var part : packageName.split("\\.", -1)) {
            requireIdentifier(part, schema);
        }
        Map<String, String> inferred = null;
        if (lines.isEmpty()) {
            inferred = inference.read();
            lines = inferred.keySet().stream().toList();
        }
        var fields = new ArrayList<Field>();
        var names = new HashSet<String>();
        var enumNames = new HashSet<>(
                Set.of(className, "List", "String", "Integer", "Stream", "TlcStates", "StateTable", "java"));
        for (var line : lines) {
            var tokens = line.split("\\s+");
            var field = tokens[0];
            requireIdentifier(field, schema);
            if (RESERVED_FIELDS.contains(field) || !names.add(field)) {
                throw invalid(schema, "Duplicate or reserved field " + field);
            }
            if (tokens.length == 1) {
                if (inferred == null) inferred = inference.read();
                if (!inferred.containsKey(field)) {
                    throw invalid(schema, "Unknown exported field '" + field + "'");
                }
                String type = inferred.get(field);
                if (type == null) {
                    throw invalid(
                            schema, "Cannot infer type for '" + field + "'. Declare it in " + schema.getFileName());
                }
                tokens = new String[] {field, type};
            }
            if (tokens.length == 2) {
                fields.add(
                        switch (tokens[1]) {
                            case "int" -> new Field(field, "int", "integer", null);
                            case "boolean" -> new Field(field, "boolean", "bool", null);
                            case "string" -> new Field(field, "String", "text", null);
                            case "int[]" -> new Field(field, "List<Integer>", "integers", null);
                            case "string[]" -> new Field(field, "List<String>", "strings", null);
                            default -> throw invalid(schema, "Unknown field type " + tokens[1]);
                        });
            } else if (tokens.length >= 4 && Set.of("enum", "enum[]").contains(tokens[1])) {
                String enumName = tokens[2];
                requireIdentifier(enumName, schema);
                if (!enumNames.add(enumName)) {
                    throw invalid(schema, "Duplicate or reserved enum " + enumName);
                }
                var values = new LinkedHashMap<String, String>();
                for (int i = 3; i < tokens.length; i++) {
                    var pair = tokens[i].split("=", 2);
                    if (pair.length != 2 || pair[1].isEmpty()) {
                        throw invalid(schema, "Expected enum mapping CONSTANT=exportedValue");
                    }
                    requireIdentifier(pair[0], schema);
                    if (values.containsValue(pair[1]) || values.putIfAbsent(pair[0], pair[1]) != null) {
                        throw invalid(schema, "Duplicate enum mapping " + tokens[i]);
                    }
                }
                var type = new EnumType(enumName, values);
                boolean tuple = tokens[1].equals("enum[]");
                fields.add(new Field(
                        field,
                        tuple ? "List<" + enumName + ">" : enumName,
                        tuple ? "mappedStrings" : "mappedText",
                        type));
            } else {
                throw invalid(schema, "Expected '<variable> <type>' or an enum mapping");
            }
        }
        if (fields.isEmpty()) {
            throw invalid(schema, "Expected at least one field");
        }
        for (var field : fields) {
            if (field.enumType() != null && names.contains(field.enumType().name())) {
                throw invalid(schema, "Field " + field.enumType().name() + " conflicts with a binding enum");
            }
        }
        return new Binding(packageName, fields);
    }

    private static void requireIdentifier(String value, Path schema) {
        if (!SourceVersion.isIdentifier(value)
                || SourceVersion.isKeyword(value)
                || Set.of("var", "yield", "record", "sealed", "permits").contains(value)) {
            throw invalid(schema, "Invalid Java identifier " + value);
        }
    }

    private static IllegalArgumentException invalid(Path schema, String message) {
        return new IllegalArgumentException(schema + ": " + message);
    }

    private static String quote(String value) {
        return "\""
                + value.replace("\\", "\\\\")
                        .replace("\"", "\\\"")
                        .replace("\n", "\\n")
                        .replace("\r", "\\r")
                        .replace("\t", "\\t")
                + "\"";
    }

    private record EnumType(String name, Map<String, String> values) {
        String javaSource() {
            String parameter = "value";
            while (values.containsKey(parameter)) {
                parameter = "_" + parameter;
            }
            var arms = values.entrySet().stream()
                    .map(entry -> "                case " + quote(entry.getValue()) + " -> " + entry.getKey() + ";")
                    .collect(Collectors.joining("\n"));
            return """
                        public enum %s {
                            %s;

                            private static %s fromExport(String %s) {
                                return switch (%s) {
                    %s
                                    default -> throw new java.lang.IllegalArgumentException("Unknown %s value: " + %s);
                                };
                            }
                        }
                    """.formatted(
                    name, String.join(", ", values.keySet()), name, parameter, parameter, arms, name, parameter);
        }
    }

    private record Field(String name, String javaType, String reader, EnumType enumType) {
        String decode() {
            return "state." + reader + "(" + quote(name)
                    + (enumType == null ? "" : ", " + enumType.name() + "::fromExport") + ")";
        }
    }

    private record Binding(String packageName, List<Field> fields) {
        String javaSource(Format format, String name, String modulePath) {
            var components = fields.stream()
                    .map(field -> field.javaType() + " " + field.name())
                    .collect(Collectors.joining(", "));
            var required = fields.stream().map(field -> quote(field.name())).collect(Collectors.joining(", "));
            var conversions = fields.stream().map(Field::decode).collect(Collectors.joining(",\n                "));
            var enums = fields.stream()
                    .map(Field::enumType)
                    .filter(java.util.Objects::nonNull)
                    .map(EnumType::javaSource)
                    .collect(Collectors.joining("\n"));
            return """
                    // Generated from verifier sources.
                    package %s;

                    import io.github.rahulsom.formal.support.%s;
                    import java.util.List;
                    import java.util.stream.Stream;

                    public record %s(%s) {
                        public static Stream<%s> stream() {
                            return %s.stream(%s, List.of(%s), state -> new %s(
                                    %s));
                        }
                    %s}
                    """.formatted(
                            packageName,
                            format.reader,
                            name,
                            components,
                            name,
                            format.reader,
                            format.streamArguments(modulePath),
                            required,
                            name,
                            conversions,
                            enums);
        }
    }
}
