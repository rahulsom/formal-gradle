package io.github.rahulsom.formal.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Checks finite Allium snapshots and named guard mutations using model-owned export plans. */
public final class AlliumVerifier {
    private AlliumVerifier() {}

    /**
     * Evaluates one parsed model, exports its cases, and checks its optional mutation directives.
     * {@code @formal.export} comments define finite input domains, output columns and witnesses.
     * Each {@code @formal.mutation} comment names a true guard and its expected invariant violation.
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
        return verify(
                binary,
                model,
                ast,
                reports,
                output,
                message -> System.getLogger(AlliumVerifier.class.getName()).log(System.Logger.Level.WARNING, message));
    }

    /**
     * Evaluates snapshots and mutations using the caller's migration-warning logger.
     * @param binary provisioned Allium executable
     * @param model original Allium specification
     * @param ast validated CLI parse report
     * @param reports report destination
     * @param output exported TSV destination
     * @param warning migration-warning logger
     * @return number of original snapshots examined
     * @throws IOException if inputs or outputs cannot be accessed
     * @throws InterruptedException if a verifier process is interrupted
     */
    public static long verify(
            Path binary, Path model, Map<String, Object> ast, Path reports, Path output, Consumer<String> warning)
            throws IOException, InterruptedException {
        var declarations =
                ModelDirectives.readAll(model, ModelDirectives.Language.ALLIUM, Set.of("export", "mutation"));
        return verify(
                binary, model, ast, reports, output, declarations.get("export"), declarations.get("mutation"), warning);
    }

    /**
     * Evaluates snapshots using declarations already read by the caller.
     * @param binary provisioned Allium executable
     * @param model original Allium specification
     * @param ast validated CLI parse report
     * @param reports report destination
     * @param output exported TSV destination
     * @param exports previously read export declarations
     * @param mutations previously read mutation declarations
     * @param warning migration-warning logger
     * @return number of original snapshots examined
     * @throws IOException if inputs or outputs cannot be accessed
     * @throws InterruptedException if a verifier process is interrupted
     */
    public static long verify(
            Path binary,
            Path model,
            Map<String, Object> ast,
            Path reports,
            Path output,
            ModelDirectives exports,
            ModelDirectives mutations,
            Consumer<String> warning)
            throws IOException, InterruptedException {
        var name = model.getFileName().toString().replaceFirst("\\.allium$", "");
        if (!exports.present())
            throw new NoSuchFileException(
                    model.resolveSibling(name + ".export").toString(), null, "Missing @formal.export directives");
        exports.warnIfLegacy(warning);
        var plan = AlliumTable.readPlan(exports);
        mutations.warnIfLegacy(warning);
        Files.createDirectories(reports);
        Files.createDirectories(output.toAbsolutePath().getParent());
        var table = new AlliumTable(ast, plan);
        var staged = Files.createTempFile(output.toAbsolutePath().getParent(), ".formal-allium-", ".tmp");
        try {
            var total = table.verifyAndExport(staged, "");
            if (mutations.present()) {
                var source = Files.readString(model);
                var mutationLines = mutations.lines();
                var occurrences = new HashMap<String, Integer>();
                for (var i = 0; i < mutationLines.size(); i++) {
                    try {
                        var line = mutationLines.get(i);
                        var parts = line.trim().split("\\s+");
                        if (parts.length != 2 || !parts[0].matches("[A-Za-z_][A-Za-z_0-9]*"))
                            throw new IllegalArgumentException("Invalid mutation: " + line);
                        table.requireMutationGuard(parts[0]);
                        // Restrict mutation to a complete true-valued field assignment, never comments or derived
                        // expressions.
                        var guard = Pattern.compile("(?m)^(\\h*" + Pattern.quote(parts[0]) + ":\\h*)true\\h*$");
                        if (guard.matcher(source).results().count() != 1)
                            throw new IllegalStateException("Mutation must name exactly one true guard: " + line);
                        var occurrence = occurrences.merge(parts[0], 1, Integer::sum);
                        var suffix = occurrence == 1 ? "" : "-" + occurrence;
                        var mutant = reports.resolve(name + "-without-" + parts[0] + suffix + ".allium");
                        Files.writeString(mutant, guard.matcher(source).replaceFirst("$1false"));
                        AlliumCli.run(binary, "check", mutant, reports.resolve(mutant.getFileName() + ".check.json"));
                        var parsed = AlliumCli.run(
                                binary, "parse", mutant, reports.resolve(mutant.getFileName() + ".parse.json"));
                        new AlliumTable(parsed, plan)
                                .verifyAndExport(
                                        reports.resolve(mutant.getFileName() + ".counterexample.tsv"), parts[1]);
                    } catch (IOException failure) {
                        throw new IOException(mutations.location(i) + ": " + failure.getMessage(), failure);
                    } catch (IllegalArgumentException failure) {
                        throw new IllegalArgumentException(
                                mutations.location(i) + ": " + failure.getMessage(), failure);
                    } catch (IllegalStateException failure) {
                        throw new IllegalStateException(mutations.location(i) + ": " + failure.getMessage(), failure);
                    }
                }
            }
            Files.move(staged, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return total;
        } finally {
            Files.deleteIfExists(staged);
        }
    }
}
