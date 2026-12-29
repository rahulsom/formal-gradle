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
        ALLIUM(".allium", StateTable.class),
        LEAN(".lean", StateTable.class);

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
    private static final Set<String> RESERVED_TYPE_NAMES = Set.of("java", "io");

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
                null,
                null);
    }

    static void generate(Format format, Path source, Path output, List<Path> schemas, String packageName, Path reports)
            throws IOException {
        var bindingPaths = new java.util.TreeSet<>(schemas);
        var sources = new LinkedHashMap<Path, String>();
        for (var schema : bindingPaths) {
            var relative = source.relativize(schema);
            var module = schema.getFileName().toString().replaceFirst("\\.bindings$", "");
            if (format != Format.LEAN) requireIdentifier(module, schema);
            Path model = sibling(schema, format.extension);
            Path plan = sibling(schema, ".export");
            var lines = Files.isRegularFile(schema) ? schemaLines(schema) : List.<String>of();
            var binding = read(format, schema, module + "State", packageName, lines, () -> {
                if (format == Format.LEAN) throw invalid(schema, "Declare the type of each Lean case column");
                return BindingInference.infer(format, model, plan);
            });
            var modulePath = sibling(relative, format.extension).toString().replace(java.io.File.separatorChar, '/');
            if (format == Format.LEAN) {
                validateLeanReport(reports, modulePath, binding);
            } else if (format != Format.TLC) {
                validateColumns(format, schema, binding, plan);
            }
            addSource(
                    sources,
                    output,
                    schema,
                    binding.packageName(),
                    binding.className(),
                    binding.javaSource(format, modulePath));
            if (format == Format.TLC) {
                var cases = module + "Cases";
                addSource(
                        sources, output, schema, binding.packageName(), cases, binding.casesSource(cases, modulePath));
            }
        }
        writeSources(output, sources);
    }

    private static void validateLeanReport(Path reports, String modulePath, Binding binding) throws IOException {
        var report = reports == null ? null : reports.resolve(modulePath).resolve("verification.log");
        if (report == null || !Files.isRegularFile(report) || Files.size(report) == 0) {
            throw new IllegalArgumentException(
                    "No case data in the Lean report for " + modulePath + ". Have the Lean file print a TSV table.");
        }
        var columns = binding.fields().stream().map(Field::name).toList();
        try (var rows = StateTable.stream(report, columns)) {
            rows.count();
        } catch (IllegalArgumentException e) {
            throw invalid(report, e.getMessage());
        }
    }

    private static void writeSources(Path output, Map<Path, String> sources) throws IOException {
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
            Map<Path, String> sources, Path output, Path schema, String packageName, String name, String contents) {
        if (packageName.equals(TlcStates.class.getPackageName())
                && TlcStates.class.getResource(name + ".class") != null) {
            throw invalid(
                    schema, "Generated type " + packageName + "." + name + " conflicts with a verifier support class");
        }
        var directory = output.resolve(packageName.replace('.', '/'));
        if (sources.putIfAbsent(directory.resolve(name + ".java"), contents) != null) {
            throw invalid(schema, "Duplicate generated type " + directory.resolve(name));
        }
    }

    static Path sibling(Path path, String extension) {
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

    private static List<String> schemaLines(Path schema) throws IOException {
        return Files.readAllLines(schema).stream()
                .map(String::strip)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .toList();
    }

    private static Binding read(
            Format format,
            Path schema,
            String defaultName,
            String defaultPackage,
            List<String> lines,
            InferredFields inference)
            throws IOException {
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
        String className = defaultName;
        if (!lines.isEmpty() && lines.get(0).startsWith("record ")) {
            className = lines.get(0).substring("record ".length()).strip();
            lines = lines.subList(1, lines.size());
        }
        requireIdentifier(className, schema);
        if (RESERVED_TYPE_NAMES.contains(className)) {
            throw invalid(schema, "Reserved record name " + className);
        }
        Map<String, String> inferred = null;
        if (lines.isEmpty()) {
            inferred = inference.read();
            lines = inferred.keySet().stream().toList();
        }
        var fields = new ArrayList<Field>();
        var names = new HashSet<String>();
        var enumNames = new HashSet<>(Set.of("List", "String", "Integer", "Stream", "TlcStates", "StateTable"));
        enumNames.addAll(RESERVED_TYPE_NAMES);
        enumNames.add(className);
        for (var line : lines) {
            var tokens = line.split("\\s+");
            var field = tokens[0];
            requireIdentifier(field, schema);
            if (RESERVED_FIELDS.contains(field) || !names.add(field)) {
                throw invalid(schema, "Duplicate or reserved field " + field);
            }
            if (className.equals("List") && field.equals("java")) {
                throw invalid(schema, "Field java is reserved in record List");
            }
            if (className.equals(format.reader.getSimpleName()) && field.equals("io")) {
                throw invalid(schema, "Field io is reserved in record " + className);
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
        return new Binding(packageName, className, fields);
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
        CodeBlock decode(String stateParameter) {
            return enumType == null
                    ? CodeBlock.of("$N.$N($S)", stateParameter, reader, name)
                    : CodeBlock.of("$N.$N($S, $T::fromExport)", stateParameter, reader, name, enumType.type());
        }
    }

    private record Binding(String packageName, String className, List<Field> fields) {
        String javaSource(Format format, String modulePath) {
            var record = ClassName.get(packageName, className);
            var constructor = MethodSpec.constructorBuilder();
            var spec = TypeSpec.recordBuilder(record)
                    .addModifiers(Modifier.PUBLIC)
                    // Types in the generated package take precedence over implicit java.lang imports.
                    .alwaysQualify("String", "Integer", "IllegalArgumentException");
            var enumNames = new HashSet<String>();
            for (var field : fields) {
                constructor.addParameter(field.javaType(), field.name());
                if (field.enumType() != null) {
                    spec.addType(field.enumType().spec());
                    enumNames.add(field.enumType().type().simpleName());
                }
            }
            String stateParameter = "state";
            while (enumNames.contains(stateParameter)) {
                stateParameter = "_" + stateParameter;
            }
            spec.recordConstructor(constructor.build()).addMethod(stream(format, modulePath, record, stateParameter));
            if (format == Format.TLC) {
                spec.addMethod(MethodSpec.methodBuilder("bindState")
                                .addModifiers(Modifier.STATIC)
                                .returns(record)
                                .addParameter(TlcState.class, stateParameter)
                                .addStatement("return $L", construct(record, stateParameter))
                                .build())
                        .addMethod(counterexample(record));
            }
            return javaFile(spec.build());
        }

        String casesSource(String name, String modulePath) {
            var record = ClassName.get(packageName, className);
            var filterParameter = className.equals("filter") ? "predicate" : "filter";
            var returns = streamType(record);
            var spec = TypeSpec.classBuilder(name)
                    .addModifiers(Modifier.PUBLIC, Modifier.FINAL)
                    .addMethod(MethodSpec.constructorBuilder()
                            .addModifiers(Modifier.PRIVATE)
                            .build())
                    .addMethod(MethodSpec.methodBuilder("matching")
                            .addModifiers(Modifier.PUBLIC, Modifier.STATIC)
                            .returns(returns)
                            .addParameter(ParameterizedTypeName.get(Predicate.class, TlcState.class), filterParameter)
                            .addStatement(
                                    "return $T.streamWhere($S, $T.of($L), $N, $T::bindState)",
                                    TlcStates.class,
                                    modulePath,
                                    List.class,
                                    requiredVariables(),
                                    filterParameter,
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

        private MethodSpec stream(Format format, String modulePath, ClassName record, String stateParameter) {
            var binding = format == Format.TLC
                    ? CodeBlock.of("state -> bindState(state)")
                    : CodeBlock.of("$N -> $L", stateParameter, construct(record, stateParameter));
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

        private CodeBlock construct(ClassName record, String stateParameter) {
            var conversions = CodeBlock.join(
                    fields.stream().map(field -> field.decode(stateParameter)).toList(), ",\n");
            return CodeBlock.of("new $T(\n$>$L$<)", record, conversions);
        }
    }
}
