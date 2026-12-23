package com.github.rahulsom.formal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.gradle.api.GradleException;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.process.ExecOperations;

/** Compatibility with the installer layout and proof reporting in TLAPS 1.5.0. */
final class LegacyTlaps {
    private static final Pattern PAYLOAD_SIZE = Pattern.compile("tail -c\\s+(\\d+)");
    private static final Pattern INCOMPLETE = Pattern.compile(
            "(?m)^\\s*(?:(?:missing|omitted)_proofs_count|suppressed_obligations_count) = [1-9][0-9]*\\s*$");

    private LegacyTlaps() {}

    static void extract(Path installer, Path destination, ArchiveOperations archives, FileSystemOperations files)
            throws IOException {
        // The published executable appends a gzip archive and embeds its length in its extraction command.
        // Read the payload directly so provisioning never runs the legacy installer or its uninstaller.
        long length;
        try (var input = Files.newInputStream(installer)) {
            var header = new String(input.readNBytes(4 * 1024 * 1024), StandardCharsets.ISO_8859_1);
            var size = PAYLOAD_SIZE.matcher(header);
            if (!size.find()) throw new IOException("TLAPS 1.5.0 installer has no payload length");
            try {
                length = Long.parseLong(size.group(1));
            } catch (NumberFormatException invalid) {
                throw new IOException("Invalid TLAPS 1.5.0 payload length", invalid);
            }
        }
        var offset = Files.size(installer) - length;
        if (length <= 0 || offset <= 0) throw new IOException("Invalid TLAPS 1.5.0 payload length");
        var payload = Files.createTempFile(destination.getParent(), "tlaps-1.5-", ".tar.gz");
        try {
            try (var input = Files.newInputStream(installer);
                    var output = Files.newOutputStream(payload)) {
                input.skipNBytes(offset);
                if (input.read() != 0x1f || input.read() != 0x8b) {
                    throw new IOException("TLAPS 1.5.0 payload is not gzip");
                }
                output.write(0x1f);
                output.write(0x8b);
                input.transferTo(output);
            }
            // Isabelle's old distribution needs a separate initialization and contains platform-specific symlinks.
            // Provision the standalone proof manager, modules, and SMT/Zenon/PTL backends only.
            files.copy(copy -> copy.from(archives.tarTree(payload.toFile()))
                    .include(
                            "bin/tlapm",
                            "lib/tlaps/*.tla",
                            "lib/tlaps/bin/z3",
                            "lib/tlaps/bin/zenon",
                            "lib/tlaps/bin/ls4",
                            "lib/tlaps/bin/ptl_to_trp",
                            "lib/tlaps/bin/translate")
                    .into(destination));
        } finally {
            Files.deleteIfExists(payload);
        }
    }

    static boolean completeSummary(String output, String module) {
        return Pattern.compile("(?ms)^---- summary of module \"" + Pattern.quote(module)
                                + "\" ----\\R\\s*obligations_count = [0-9]+[^\\r\\n]*\\R.*?^====[ \\t]*$")
                        .matcher(output)
                        .find()
                && !INCOMPLETE.matcher(output).find();
    }

    static boolean proved(String output, String module) {
        // Imported modules also emit success messages, even when the target never finishes.
        return Pattern.compile("(?m)^File \"(?:[^\\r\\n]*[/\\\\])?" + Pattern.quote(module + ".tla")
                        + "\", [^\\r\\n]*\\R\\[INFO\\]: All [0-9]+ obligations? proved\\.[ \\t]*$")
                .matcher(output)
                .find();
    }

    static List<String> resolveLauncher(List<String> launcher, Path originalDirectory, Path sources, Path staged) {
        var resolved = new ArrayList<>(launcher);
        var executable = Path.of(resolved.get(0));
        if (!executable.isAbsolute() && executable.getNameCount() > 1) {
            resolved.set(
                    0,
                    originalDirectory
                            .resolve(executable)
                            .toAbsolutePath()
                            .normalize()
                            .toString());
        }
        for (int index = 1; index < resolved.size(); index++) {
            var option = resolved.get(index);
            if (option.equals("-I")) {
                if (index + 1 == resolved.size()) throw new GradleException("TLAPS -I requires an include directory");
                index++;
                resolved.set(index, includeDirectory(resolved.get(index), originalDirectory, sources, staged));
            } else if (option.startsWith("-I=")) {
                resolved.set(index, "-I=" + includeDirectory(option.substring(3), originalDirectory, sources, staged));
            }
        }
        return resolved;
    }

    private static String includeDirectory(String value, Path originalDirectory, Path sources, Path staged) {
        // TLAPM expands '+' against its own standard-library directory.
        if (value.startsWith("+")) return value;
        // Preserve the launcher's lookup semantics while keeping in-tree imports in the staged snapshot.
        var directory = originalDirectory.resolve(value).toAbsolutePath().normalize();
        return (directory.startsWith(sources) ? staged.resolve(sources.relativize(directory)) : directory).toString();
    }

    static int prove(List<String> launcher, Path module, Path report, ExecOperations operations, Path log)
            throws IOException {
        if (launcher.stream()
                .map(argument -> argument.split("=", 2)[0])
                .anyMatch(List.of("--summary", "-N", "--noproving", "--toolbox", "--line")::contains)) {
            throw new GradleException(
                    "TLAPS 1.5.0 requires full proof checking; remove proof-skipping launcher options");
        }
        var name = module.getFileName().toString().replaceFirst("\\.tla$", "");
        var summary = report.resolve("summary.log");
        var command = new ArrayList<>(launcher);
        command.add("--summary");
        command.add("--verbose");
        command.add("--nofp");
        command.add(module.toString());
        int status = VerifierProcess.execute(operations, command, module.getParent(), summary);
        if (status != 0 || !completeSummary(Files.readString(summary), name)) {
            Files.copy(summary, log);
            return status == 0 ? 1 : status;
        }
        command = new ArrayList<>(launcher);
        command.add("--nofp");
        command.add(module.toString());
        status = VerifierProcess.execute(operations, command, module.getParent(), log);
        return status == 0 && !proved(Files.readString(log), name) ? 1 : status;
    }
}
