package io.github.rahulsom.formal.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Pattern;

/** Checks finite Allium snapshots and named guard mutations using model-owned export plans. */
public final class AlliumVerifier {
    private AlliumVerifier() {}

    /**
     * Evaluates one parsed model, exports its cases, and checks its optional mutation manifest.
     * A sibling {@code .export} file defines the finite input domains, output columns and witnesses.
     * Each nonblank {@code .mutations} line names a true guard and its expected invariant violation.
     * @param binary provisioned Allium executable
     * @param model original Allium specification
     * @param ast validated CLI parse report for the specification
     * @param reports directory for mutated specifications, CLI reports and counterexamples
     * @param output destination for the original model's TSV cases
     * @return number of original model snapshots examined
     * @throws IOException if specifications, reports or exports cannot be read or written
     * @throws InterruptedException if the Allium process is interrupted
     * @throws IllegalArgumentException if the model or export plan uses unsupported constructs
     * @throws IllegalStateException if verification fails or an expected counterexample is absent
     */
    public static long verify(Path binary, Path model, Map<String, Object> ast, Path reports, Path output)
            throws IOException, InterruptedException {
        var name = model.getFileName().toString().replaceFirst("\\.allium$", "");
        var plan = Files.readAllLines(model.resolveSibling(name + ".export"));
        Files.createDirectories(reports);
        Files.createDirectories(output.toAbsolutePath().getParent());
        var table = new AlliumTable(ast, plan);
        var total = table.verifyAndExport(output, "");
        var mutations = model.resolveSibling(name + ".mutations");
        if (Files.exists(mutations)) {
            var source = Files.readString(model);
            for (var line : Files.readAllLines(mutations)) {
                if (line.isBlank()) continue;
                var parts = line.trim().split("\\s+");
                if (parts.length != 2 || !parts[0].matches("[A-Za-z_][A-Za-z_0-9]*"))
                    throw new IllegalArgumentException("Invalid mutation: " + line);
                table.requireMutationGuard(parts[0]);
                // Restrict mutation to a complete true-valued field assignment, never comments or derived expressions.
                var guard = Pattern.compile("(?m)^(\\h*" + Pattern.quote(parts[0]) + ":\\h*)true\\h*$");
                if (guard.matcher(source).results().count() != 1)
                    throw new IllegalStateException("Mutation must name exactly one true guard: " + line);
                var mutant = reports.resolve(name + "-without-" + parts[0] + ".allium");
                Files.writeString(mutant, guard.matcher(source).replaceFirst("$1false"));
                AlliumCli.run(binary, "check", mutant, reports.resolve(mutant.getFileName() + ".check.json"));
                var parsed =
                        AlliumCli.run(binary, "parse", mutant, reports.resolve(mutant.getFileName() + ".parse.json"));
                new AlliumTable(parsed, plan)
                        .verifyAndExport(reports.resolve(mutant.getFileName() + ".counterexample.tsv"), parts[1]);
            }
        }
        return total;
    }
}
