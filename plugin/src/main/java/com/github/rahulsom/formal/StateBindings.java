package com.github.rahulsom.formal;

import com.palantir.javapoet.ClassName;
import com.palantir.javapoet.CodeBlock;
import com.palantir.javapoet.JavaFile;
import com.palantir.javapoet.MethodSpec;
import com.palantir.javapoet.ParameterizedTypeName;
import com.palantir.javapoet.TypeName;
import com.palantir.javapoet.TypeSpec;
import io.github.rahulsom.formal.support.AlliumTable;
import io.github.rahulsom.formal.support.StateTable;
import io.github.rahulsom.formal.support.TlcState;
import io.github.rahulsom.formal.support.TlcStates;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Modifier;

final class StateBindings {
    enum Format {
        TLC(".tla", TlcStates.class),
        ALLOY(".als", StateTable.class),
        ALLIUM(".allium", StateTable.class);

        final String extension;
        final Class<?> reader;

        Format(String extension, Class<?> reader) {
            this.extension = extension;
            this.reader = reader;
        }

        CodeBlock streamArguments(String modelPath) {
            return this == TLC
                    ? CodeBlock.of("$S", modelPath)
                    : CodeBlock.of("$S, $S", name().toLowerCase(Locale.ROOT), modelPath);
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
            var directory = output.resolve(binding.packageName().replace('.', '/'));
            addSource(sources, directory, schema, name, binding.javaSource(format, name, modulePath));
            if (format == Format.TLC) {
                var cases = module + "Cases";
                addSource(sources, directory, schema, cases, binding.casesSource(name, cases, modulePath));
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

    private static void addSource(
            Map<Path, String> sources, Path directory, Path schema, String name, String contents) {
        if (sources.putIfAbsent(directory.resolve(name + ".java"), contents) != null) {
            throw invalid(schema, "Duplicate generated type " + directory.resolve(name));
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
                            case "int" -> new Field(field, TypeName.INT, "integer", null);
                            case "boolean" -> new Field(field, TypeName.BOOLEAN, "bool", null);
                            case "string" -> new Field(field, ClassName.get(String.class), "text", null);
                            case "int[]" -> new Field(field, listOf(ClassName.get(Integer.class)), "integers", null);
                            case "string[]" -> new Field(field, listOf(ClassName.get(String.class)), "strings", null);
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
                var enumClass = ClassName.get(packageName, className, enumName);
                var type = new EnumType(enumClass, values);
                boolean tuple = tokens[1].equals("enum[]");
                fields.add(new Field(
                        field, tuple ? listOf(enumClass) : enumClass, tuple ? "mappedStrings" : "mappedText", type));
            } else {
                throw invalid(schema, "Expected '<variable> <type>' or an enum mapping");
            }
        }
        if (fields.isEmpty()) {
            throw invalid(schema, "Expected at least one field");
        }
        for (var field : fields) {
            if (field.enumType() != null
                    && names.contains(field.enumType().type().simpleName())) {
                throw invalid(
                        schema, "Field " + field.enumType().type().simpleName() + " conflicts with a binding enum");
            }
        }
        return new Binding(packageName, fields);
    }

    private static void requireIdentifier(String value, Path schema) {
        if (!isIdentifier(value)) {
            throw invalid(schema, "Invalid Java identifier " + value);
        }
    }

    static boolean isIdentifier(String value) {
        return SourceVersion.isIdentifier(value)
                && !SourceVersion.isKeyword(value)
                && !Set.of("var", "yield", "record", "sealed", "permits").contains(value);
    }

    private static IllegalArgumentException invalid(Path schema, String message) {
        return new IllegalArgumentException(schema + ": " + message);
    }

    private static ParameterizedTypeName listOf(TypeName element) {
        return ParameterizedTypeName.get(ClassName.get(List.class), element);
    }

    private record EnumType(ClassName type, Map<String, String> values) {
        TypeSpec spec() {
            String parameter = "value";
            while (values.containsKey(parameter)) {
                parameter = "_" + parameter;
            }
            var body =
                    CodeBlock.builder().add("return switch ($N) {\n", parameter).indent();
            var spec = TypeSpec.enumBuilder(type).addModifiers(Modifier.PUBLIC);
            for (var entry : values.entrySet()) {
                spec.addEnumConstant(entry.getKey());
                body.addStatement("case $S -> $N", entry.getValue(), entry.getKey());
            }
            body.addStatement(
                            "default -> throw new $T($S + $N)",
                            IllegalArgumentException.class,
                            "Unknown " + type.simpleName() + " value: ",
                            parameter)
                    .unindent()
                    .add("};\n");
            return spec.addMethod(MethodSpec.methodBuilder("fromExport")
                            .addModifiers(Modifier.PRIVATE, Modifier.STATIC)
                            .returns(type)
                            .addParameter(String.class, parameter)
                            .addCode(body.build())
                            .build())
                    .build();
        }
    }

    private record Field(String name, TypeName javaType, String reader, EnumType enumType) {
        CodeBlock decode() {
            return enumType == null
                    ? CodeBlock.of("state.$N($S)", reader, name)
                    : CodeBlock.of("state.$N($S, $T::fromExport)", reader, name, enumType.type());
        }
    }

    private record Binding(String packageName, List<Field> fields) {
        String javaSource(Format format, String name, String modulePath) {
            var record = ClassName.get(packageName, name);
            var constructor = MethodSpec.constructorBuilder();
            var spec = TypeSpec.recordBuilder(record).addModifiers(Modifier.PUBLIC);
            for (var field : fields) {
                constructor.addParameter(field.javaType(), field.name());
                if (field.enumType() != null) {
                    spec.addType(field.enumType().spec());
                }
            }
            spec.recordConstructor(constructor.build()).addMethod(stream(format, record, modulePath));
            if (format == Format.TLC) {
                spec.addMethod(MethodSpec.methodBuilder("bindState")
                                .addModifiers(Modifier.STATIC)
                                .returns(record)
                                .addParameter(TlcState.class, "state")
                                .addStatement("return $L", construct(record))
                                .build())
                        .addMethod(counterexample(record));
            }
            return javaFile(spec.build());
        }

        String casesSource(String stateName, String name, String modulePath) {
            var record = ClassName.get(packageName, stateName);
            var returns = streamType(record);
            var spec = TypeSpec.classBuilder(name)
                    .addModifiers(Modifier.PUBLIC, Modifier.FINAL)
                    .addMethod(MethodSpec.constructorBuilder()
                            .addModifiers(Modifier.PRIVATE)
                            .build())
                    .addMethod(MethodSpec.methodBuilder("matching")
                            .addModifiers(Modifier.PUBLIC, Modifier.STATIC)
                            .returns(returns)
                            .addParameter(ParameterizedTypeName.get(Predicate.class, TlcState.class), "filter")
                            .addStatement(
                                    "return $T.streamWhere($S, $T.of($L), filter, $T::bindState)",
                                    TlcStates.class,
                                    modulePath,
                                    List.class,
                                    requiredVariables(),
                                    record)
                            .build());
            return javaFile(spec.build());
        }

        private String javaFile(TypeSpec spec) {
            var file = JavaFile.builder(packageName, spec)
                    .skipJavaLangImports(true)
                    .indent("    ")
                    .build();
            // Keep a blank line between the file header and package for Checkstyle.
            return "// Generated from verifier sources.\n\n" + file;
        }

        private MethodSpec stream(Format format, ClassName record, String modulePath) {
            var binding = format == Format.TLC
                    ? CodeBlock.of("state -> bindState(state)")
                    : CodeBlock.of("state -> $L", construct(record));
            return MethodSpec.methodBuilder("stream")
                    .addModifiers(Modifier.PUBLIC, Modifier.STATIC)
                    .returns(streamType(record))
                    .addStatement(
                            "return $T.stream($L, $T.of($L), $L)",
                            format.reader,
                            format.streamArguments(modulePath),
                            List.class,
                            requiredVariables(),
                            binding)
                    .build();
        }

        private MethodSpec counterexample(ClassName record) {
            return MethodSpec.methodBuilder("counterexample")
                    .addModifiers(Modifier.PUBLIC, Modifier.STATIC)
                    .returns(streamType(record))
                    .addParameter(String.class, "configuration")
                    .addStatement(
                            "return $T.streamCounterexample(configuration, $T.of($L), state -> bindState(state))",
                            TlcStates.class,
                            List.class,
                            requiredVariables())
                    .build();
        }

        private ParameterizedTypeName streamType(ClassName record) {
            return ParameterizedTypeName.get(ClassName.get(Stream.class), record);
        }

        private CodeBlock requiredVariables() {
            return CodeBlock.join(
                    fields.stream()
                            .map(field -> CodeBlock.of("$S", field.name()))
                            .toList(),
                    ", ");
        }

        private CodeBlock construct(ClassName record) {
            var conversions = CodeBlock.join(fields.stream().map(Field::decode).toList(), ",\n");
            return CodeBlock.of("new $T(\n$>$L$<)", record, conversions);
        }
    }
}
