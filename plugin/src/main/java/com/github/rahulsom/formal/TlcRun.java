package com.github.rahulsom.formal;

import io.github.rahulsom.formal.support.TlcStates;
import java.io.File;
import java.io.IOException;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.gradle.api.GradleException;
import org.gradle.process.ExecOperations;

record TlcRun(
        File configuration,
        File launchModule,
        String moduleArgument,
        File sources,
        File reportDirectory,
        File scratchDirectory,
        File exports,
        List<String> launcher,
        List<String> arguments,
        boolean disableTraceFiles,
        boolean exportStates,
        boolean exportCounterexamples,
        String monitoringClasspath)
        implements Serializable {

    Path log() {
        return reportDirectory.toPath().resolve("verification.log");
    }

    String name() {
        return sources.toPath().relativize(configuration.toPath()).toString();
    }

    int run(ExecOperations operations, Consumer<String> onLine) throws IOException {
        var specification = configuration.toPath();
        var report = reportDirectory.toPath();
        var log = log();
        var exportRoot = exports == null ? null : exports.toPath();
        var module = TlcScenario.moduleFor(configuration);
        if (!module.isFile()) {
            Files.writeString(log, "Missing TLA+ module " + module.getName() + System.lineSeparator());
            return 1;
        }
        var scenario = TlcScenario.from(specification);
        boolean exportTrace =
                exportCounterexamples && !scenario.expectedViolation().isEmpty();
        // TLC extracts and deletes standard modules by name.
        Files.createDirectories(scratchDirectory.toPath());
        var command = new ArrayList<>(launcher);
        command.add(1, "-Djava.io.tmpdir=" + scratchDirectory.getAbsolutePath());
        if (exportTrace) {
            scenario.requireUnaliasedTrace();
            for (var option : List.of("-continue", "-dfid", "-difftrace", "-terse", "-view")) {
                if (arguments.contains(option)) {
                    throw new GradleException("TLC counterexample exports require full traces without " + option);
                }
            }
            if (!arguments.contains("-tool")) command.add("-tool");
        }
        // Tool-mode stdout carries structured messages used for counterexample exports.
        if (!monitoringClasspath.isEmpty() && !command.contains("-tool") && !arguments.contains("-tool")) {
            command.subList(command.size() - 2, command.size()).clear();
            command.addAll(List.of("-cp", monitoringClasspath, TlcMonitor.class.getName()));
        }
        command.addAll(arguments);
        if (disableTraceFiles) command.addAll(List.of("-noGenerateSpecTE", "-noGenerateSpecTEBin"));
        command.addAll(List.of("-metadir", report.resolve("states").toString(), "-config", specification.toString()));
        if (exportStates
                && specification.equals(scenario.module()
                        .resolveSibling(
                                scenario.module().getFileName().toString().replace(".tla", ".cfg")))) {
            var relativeModule = sources.toPath().relativize(scenario.module());
            var dump = TlcStates.dumpPrefix(exportRoot, relativeModule);
            Files.createDirectories(dump.getParent());
            command.addAll(List.of("-dump", dump.toString()));
        }
        command.add(moduleArgument());
        var relative = sources.toPath().relativize(specification);
        var status = VerifierProcess.execute(
                operations, command, launchModule.toPath().getParent(), log, onLine);
        var output = Files.readString(log);
        if (!scenario.accepts(status, output)) return 1;
        if (exportTrace) {
            var trace = TlcStates.counterexamplePath(exportRoot, relative);
            Files.createDirectories(trace.getParent());
            Files.writeString(trace, TlcCounterexample.dump(output, scenario.expectedViolation()));
        }
        return 0;
    }
}
