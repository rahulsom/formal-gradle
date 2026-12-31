package com.github.rahulsom.formal;

import io.github.rahulsom.formal.support.ModelDirectives;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.inject.Inject;
import org.apache.tools.ant.types.selectors.SelectorUtils;
import org.gradle.api.file.Directory;
import org.gradle.api.file.FileTree;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.ValueSource;
import org.gradle.api.tasks.util.PatternSet;

abstract class ConformanceSources implements ValueSource<Map<String, List<String>>, ConformanceSources.Parameters> {
    static final String BINDINGS = "bindings";
    static final String AUTOMATIC_EXPORTS = "automaticExports";
    static final String VALIDATION = "validation";
    static final String VALIDATION_INPUTS = "validationInputs";

    @Inject
    public ConformanceSources() {}

    interface Parameters extends VerifierSources.SelectionParameters {
        Property<VerificationTask.Tool> getTool();

        Property<Boolean> getInferBindings();
    }

    @Override
    public Map<String, List<String>> obtain() {
        var parameters = getParameters();
        var tool = parameters.getTool().get();
        boolean lean = tool == VerificationTask.Tool.LEAN;
        boolean infer = !lean && parameters.getInferBindings().get();
        var directory = parameters.getDirectory().get();
        var selected = VerifierSources.matching(
                directory,
                parameters.getFilePattern().get(),
                parameters.getIncludes().get(),
                parameters.getExcludes().get());
        var root = directory.getAsFile().toPath();
        var identities = new ModelIdentities();
        var selectedPaths = new ArrayList<>(VerifierSources.relativePaths(directory, selected));
        // Primary configuration spelling must match the state dump paths used by generated readers.
        if (tool == VerificationTask.Tool.TLC)
            selectedPaths.sort(Comparator.comparing(
                    path -> !Files.isRegularFile(root.resolve(StateBindings.sibling(Path.of(path), ".tla")))));
        var selectedModules = new HashSet<String>();
        var schemas = new TreeSet<String>();
        var validation = new TreeSet<String>();
        var validationInputs = new TreeSet<String>();
        var bindingDeclarations = new LinkedHashMap<String, ModelDirectives>();
        var modelDeclarations = new LinkedHashMap<String, Map<String, ModelDirectives>>();
        if (!lean) {
            var explicit = directory.getAsFileTree().matching(patterns -> patterns.include("**/*.bindings"));
            for (var path : VerifierSources.relativePaths(directory, explicit)) {
                schemas.add(path.replace(File.separatorChar, '/'));
                if (tool == VerificationTask.Tool.ALLIUM || tool == VerificationTask.Tool.ALLOY) {
                    var model = StateBindings.sibling(
                            root.resolve(path), StateBindings.Format.valueOf(tool.name()).extension);
                    if (modelDeclarations
                            .computeIfAbsent(model.normalize().toString(), ConformanceSources::bindingAndExport)
                            .get("export")
                            .requiresValidation())
                        validation.add(root.relativize(model).toString().replace(File.separatorChar, '/'));
                }
            }
        }
        if (tool == VerificationTask.Tool.TLC) {
            var configurations = directory.getAsFileTree().matching(patterns -> patterns.include("**/*.cfg"));
            var configuredModules = configurations.getFiles().stream()
                    .map(VerificationTask::tlcModuleFor)
                    .map(File::toPath)
                    .map(identities::identity)
                    .collect(Collectors.toSet());
            // TLC selects configurations, but inline bindings live in the corresponding modules.
            var modulePatterns = new PatternSet();
            modulePatterns.setCaseSensitive(false);
            modulePatterns.include("**/*.tla");
            modulePatterns.exclude(
                    file -> !file.isDirectory() && !file.getFile().isFile());
            var modules = directory.getAsFileTree().matching(modulePatterns);
            for (var path : VerifierSources.relativePaths(directory, modules)) {
                var alias = StateBindings.sibling(Path.of(path), ".tla");
                if (!Files.isRegularFile(root.resolve(alias))
                        || !identities.identity(root.resolve(path)).equals(identities.identity(root.resolve(alias))))
                    continue;
                var configuration =
                        StateBindings.sibling(alias, ".cfg").toString().replace(File.separatorChar, '/');
                if (matches(configuration, parameters.getIncludes().get(), true)
                        && !excluded(configuration, parameters.getExcludes().get())
                        && !configuredModules.contains(identities.identity(root.resolve(alias)))) {
                    var bindings = bindingDeclarations.computeIfAbsent(
                            root.resolve(alias).normalize().toString(), model -> directives(Path.of(model), "binding"));
                    if (bindings.requiresValidation())
                        validation.add(alias.toString().replace(File.separatorChar, '/'));
                    if (bindings.present())
                        schemas.add(StateBindings.sibling(alias, ".bindings")
                                .toString()
                                .replace(File.separatorChar, '/'));
                }
            }
        }
        var exportableSchemas = new TreeSet<String>();
        boolean alliumPlansComplete = true;
        for (var path : selectedPaths) {
            var model = Path.of(path);
            var original = tool == VerificationTask.Tool.TLC
                    ? root.relativize(
                            VerificationTask.tlcModuleFor(root.resolve(model).toFile())
                                    .toPath())
                    : model;
            if (tool == VerificationTask.Tool.TLC && !selectedModules.add(identities.identity(root.resolve(original))))
                continue;
            var schema = StateBindings.sibling(original, ".bindings");
            var bindings = bindingDeclarations.computeIfAbsent(
                    root.resolve(original).normalize().toString(),
                    source -> tool == VerificationTask.Tool.ALLIUM || tool == VerificationTask.Tool.ALLOY
                            ? modelDeclarations
                                    .computeIfAbsent(source, ConformanceSources::bindingAndExport)
                                    .get("binding")
                            : directives(Path.of(source), "binding"));
            if (bindings.requiresValidation()) {
                validation.add(original.toString().replace(File.separatorChar, '/'));
                validationInputs.add(path.replace(File.separatorChar, '/'));
            }
            boolean ready = switch (tool) {
                case TLC -> Files.isRegularFile(root.resolve(StateBindings.sibling(model, ".tla")));
                case ALLOY, ALLIUM -> {
                    var exports = modelDeclarations
                            .computeIfAbsent(
                                    root.resolve(original).normalize().toString(), ConformanceSources::bindingAndExport)
                            .get("export");
                    if ((infer || bindings.present()) && exports.requiresValidation())
                        validation.add(original.toString().replace(File.separatorChar, '/'));
                    yield exports.present() || exports.requiresValidation();
                }
                case LEAN -> true;
            };
            if (tool == VerificationTask.Tool.ALLIUM && !ready) {
                // Allium automatic exports require plans for every selected model.
                alliumPlansComplete = false;
            }
            if ((ready && (infer || (!lean && bindings.unreadable()))) || bindings.present()) {
                var schemaPath = schema.toString().replace(File.separatorChar, '/');
                schemas.add(schemaPath);
                if (!lean && ready) exportableSchemas.add(schemaPath);
            }
        }
        if (!lean) {
            var unique = new LinkedHashMap<String, String>();
            var extension = StateBindings.Format.valueOf(tool.name()).extension;
            Stream.concat(exportableSchemas.stream(), schemas.stream()).forEach(schema -> {
                var manifest = root.resolve(schema);
                var model = StateBindings.sibling(manifest, extension);
                var identity = identities.identity(Files.isRegularFile(model) ? model : manifest);
                unique.putIfAbsent(identity, schema);
            });
            schemas.clear();
            schemas.addAll(unique.values());
        }
        return result(schemas, alliumPlansComplete ? exportableSchemas : List.of(), validation, validationInputs);
    }

    private static final class ModelIdentities {
        private final SourcePaths paths = new SourcePaths();

        String identity(Path model) {
            try {
                return paths.canonical(model).toString();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private static boolean matches(String path, List<String> patterns, boolean whenEmpty) {
        if (patterns.isEmpty()) return whenEmpty;
        return patterns.stream().anyMatch(pattern -> {
            var normalized = pattern.replace('\\', '/');
            var recursive = (normalized.endsWith("/") ? normalized + "**" : normalized)
                    .replaceAll("^/+", "")
                    .replaceAll("/+", "/");
            return SelectorUtils.matchPath(
                    recursive.replace('/', File.separatorChar), path.replace('/', File.separatorChar));
        });
    }

    private static boolean excluded(String path, List<String> patterns) {
        if (matches(path, patterns, false)) return true;
        for (var parent = Path.of(path).getParent(); parent != null; parent = parent.getParent())
            if (matches(parent.toString().replace(File.separatorChar, '/'), patterns, false)) return true;
        return false;
    }

    private static ModelDirectives directives(Path model, String kind) {
        return ModelDirectives.discover(model, kind);
    }

    private static Map<String, ModelDirectives> bindingAndExport(String model) {
        return ModelDirectives.discoverAll(Path.of(model), Set.of("binding", "export"));
    }

    static Map<String, List<String>> result(Collection<String> schemas, Collection<String> exportableSchemas) {
        return result(schemas, exportableSchemas, List.of(), List.of());
    }

    private static Map<String, List<String>> result(
            Collection<String> schemas,
            Collection<String> exportableSchemas,
            Collection<String> validation,
            Collection<String> validationInputs) {
        // Gradle 8's configuration cache cannot restore the immutable collection proxies here.
        var result = new LinkedHashMap<String, List<String>>();
        result.put(BINDINGS, new ArrayList<>(schemas));
        result.put(AUTOMATIC_EXPORTS, new ArrayList<>(exportableSchemas));
        result.put(VALIDATION, new ArrayList<>(validation));
        var inputs = new TreeSet<>(validation);
        inputs.addAll(validationInputs);
        result.put(VALIDATION_INPUTS, new ArrayList<>(inputs));
        return result;
    }

    static Set<String> bindingInputs(List<String> schemas, StateBindings.Format format) {
        var inputs = new HashSet<>(schemas);
        for (var name : schemas) {
            var schema = Path.of(name);
            inputs.add(
                    StateBindings.sibling(schema, format.extension).toString().replace(File.separatorChar, '/'));
            if (format == StateBindings.Format.ALLOY || format == StateBindings.Format.ALLIUM) {
                for (var input :
                        ModelDirectives.legacyInputs(StateBindings.sibling(schema, format.extension), "export"))
                    inputs.add(input.toString().replace(File.separatorChar, '/'));
            }
        }
        return inputs;
    }

    static FileTree bindingFiles(Directory directory, Set<String> inputs, ObjectFactory objects) {
        var source = directory.getAsFile().toPath().normalize();
        var paths = new SourcePaths();
        var relativeInputs = new HashSet<String>();
        var external = new ArrayList<File>();
        for (var name : inputs) {
            var input = source.resolve(name).normalize();
            if (input.startsWith(source)) {
                relativeInputs.add(entryPath(paths, source, source.relativize(input)));
            } else {
                try {
                    external.add(paths.canonical(input).toFile());
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
        var ancestors = new HashSet<String>();
        for (var input : relativeInputs) {
            for (var parent = Path.of(input).getParent(); parent != null; parent = parent.getParent())
                ancestors.add(parent.toString().replace(File.separatorChar, '/'));
        }
        // Schema paths retain relative names in cache keys; explicit files avoid listing external parents.
        return directory
                .getAsFileTree()
                .matching(patterns -> patterns.include(file -> (file.isDirectory() ? ancestors : relativeInputs)
                        .contains(file.getRelativePath().getPathString())))
                .plus(objects.fileCollection().from(external).getAsFileTree());
    }

    static Map<String, StateBindingsTask.ExternalBindingInput> externalBindingInputs(
            Directory directory, Set<String> inputs) {
        var source = directory.getAsFile().toPath().normalize();
        var paths = new SourcePaths();
        var external = new LinkedHashMap<String, StateBindingsTask.ExternalBindingInput>();
        for (var name : inputs) {
            var input = source.resolve(name).normalize();
            if (input.startsWith(source)) continue;
            try {
                external.put(
                        source.relativize(input).toString().replace(File.separatorChar, '/'),
                        new StateBindingsTask.ExternalBindingInput(
                                paths.canonical(input).toFile()));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return external;
    }

    private static String entryPath(SourcePaths paths, Path base, Path input) {
        try {
            var relative = Path.of("");
            var current = base;
            for (var component : input) {
                var name = paths.canonical(current.resolve(component)).getFileName();
                relative = relative.resolve(name);
                current = current.resolve(name);
            }
            return relative.toString().replace(File.separatorChar, '/');
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
