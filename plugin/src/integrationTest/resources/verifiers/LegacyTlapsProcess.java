import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Exercises legacy zero-exit failure reporting and staged source lookup. */
class LegacyTlapsProcess {
    public static void main(String[] args) throws Exception {
        var options = Arrays.asList(args);
        if (options.contains("--strict") || options.contains("--cache-dir") || !options.contains("--nofp")) {
            throw new AssertionError("Unsupported legacy options: " + options);
        }
        if (System.getenv("FORMAL_TLAPS_GITHUB_TOKEN") != null) {
            throw new AssertionError("Download credentials must not reach TLAPS");
        }
        var module = Path.of(args[args.length - 1]);
        if (!module.toString().contains("build")
                || !Files.readString(module.resolveSibling("Helper.tla")).equals("helper")) {
            throw new AssertionError("Proof sources must be staged with their imports");
        }
        if (!options.contains("+examples")) {
            throw new AssertionError("Standard-library-relative includes must be preserved");
        }
        var include = options.indexOf("-I");
        if (include >= 0
                && !Files.readString(Path.of(args[include + 1]).resolve("External.tla"))
                        .equals("external")) {
            throw new AssertionError("Relative includes must retain their original source-directory meaning");
        }
        var name = module.getFileName().toString().replaceFirst("\\.tla$", "");
        Files.createDirectories(Path.of(".tlacache", name + ".tlaps"));
        var proof = Files.readString(module);
        if (options.contains("--summary")) {
            System.out.println("---- summary of module \"" + name + "\" ----\n  obligations_count = 1");
            if (proof.equals("OMITTED")) System.out.println("  omitted_proofs_count = 1");
            if (proof.equals("MISSING")) System.out.println("  missing_proofs_count = 1");
            System.out.println("====");
        } else if (proof.equals("FAILED")) {
            System.out.println("[ERROR]: 1/1 obligation failed.");
        } else if (!proof.equals("NO_RESULT")) {
            System.out.println("File \"" + module + "\", line 1, character 1:");
            System.out.println("[INFO]: All 1 obligation proved.");
        }
    }
}
