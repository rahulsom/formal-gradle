import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/** A stand-in for the installed TLA+ Proof Manager. */
class TlapsProcess {
    public static void main(String[] args) throws Exception {
        if (System.getenv("FORMAL_ALLIUM_GITHUB_TOKEN") != null || System.getenv("FORMAL_TLAPS_GITHUB_TOKEN") != null) {
            throw new AssertionError("Download credentials must not reach verification subprocesses");
        }
        if (args.length != 6
                || !Arrays.asList(args).subList(0, 4).equals(List.of("--threads", "2", "--strict", "--cache-dir"))) {
            throw new AssertionError("Unexpected TLAPS arguments: " + Arrays.toString(args));
        }
        var module = Path.of(args[5]);
        var cache = Path.of(args[4]);
        if (!Files.isSameFile(module.getParent(), Path.of(""))
                || !cache.equals(module.getParent()
                        .getParent()
                        .getParent()
                        .resolve("build/reports/tlaps/nested")
                        .resolve(module.getFileName())
                        .resolve("cache"))) {
            throw new AssertionError("Unexpected working or cache directory");
        }
        if (Files.readString(module).contains("THEOREM FALSE")) {
            System.err.println("Unproved obligation in " + module.getFileName());
            System.exit(10);
        }
        System.out.println("Proved " + module.getFileName());
    }
}
