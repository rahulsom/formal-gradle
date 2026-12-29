package com.github.rahulsom.formal;

import java.io.File;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import javax.inject.Inject;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.ValueSource;

abstract class ConformanceSources implements ValueSource<ConformanceSources.Discovery, ConformanceSources.Parameters> {
    @Inject
    public ConformanceSources() {}

    interface Parameters extends VerifierSources.SelectionParameters {
        Property<VerificationTask.Tool> getTool();

        Property<Boolean> getInferBindings();
    }

    record Discovery(List<String> schemas, boolean automaticExports) implements Serializable {}

    @Override
    public Discovery obtain() {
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
        var schemas = new TreeSet<String>();
        if (!lean) {
            var explicit = directory.getAsFileTree().matching(patterns -> patterns.include("**/*.bindings"));
            for (var path : VerifierSources.relativePaths(directory, explicit)) {
                schemas.add(path.replace(File.separatorChar, '/'));
            }
        }
        boolean hasExportableBinding = false;
        boolean alliumPlansComplete = true;
        for (var path : VerifierSources.relativePaths(directory, selected)) {
            var model = Path.of(path);
            var schema = StateBindings.sibling(model, ".bindings");
            boolean ready = switch (tool) {
                case TLC -> Files.isRegularFile(root.resolve(StateBindings.sibling(model, ".tla")));
                case ALLOY, ALLIUM -> Files.isRegularFile(root.resolve(StateBindings.sibling(model, ".export")));
                case LEAN -> true;
            };
            if (tool == VerificationTask.Tool.ALLIUM && !ready) {
                // Allium automatic exports require plans for every selected model.
                alliumPlansComplete = false;
            }
            if (ready && (infer || Files.isRegularFile(root.resolve(schema)))) {
                schemas.add(schema.toString().replace(File.separatorChar, '/'));
                hasExportableBinding = true;
            }
        }
        return new Discovery(List.copyOf(schemas), !lean && hasExportableBinding && alliumPlansComplete);
    }

    static Set<String> bindingInputs(List<String> schemas, StateBindings.Format format) {
        var inputs = new HashSet<>(schemas);
        for (var name : schemas) {
            var schema = Path.of(name);
            if (format != StateBindings.Format.LEAN) {
                inputs.add(StateBindings.sibling(schema, format.extension)
                        .toString()
                        .replace(File.separatorChar, '/'));
            }
            if (format == StateBindings.Format.ALLOY || format == StateBindings.Format.ALLIUM) {
                inputs.add(StateBindings.sibling(schema, ".export").toString().replace(File.separatorChar, '/'));
            }
        }
        return inputs;
    }
}
