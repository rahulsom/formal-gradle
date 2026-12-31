package io.github.rahulsom.formal.support;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Reads formal directives from native line comments, with compatibility for legacy manifests. */
public final class ModelDirectives {
    private static final Map<String, String> EXTENSIONS =
            Map.of("binding", ".bindings", "export", ".export", "mutation", ".mutations");
    /** The native syntax to use when a caller already knows the model language. */
    public enum Language {
        /** TLA+ specifications checked with TLC. */
        TLC(".tla", "\\*"),
        /** Allium specifications, including public-verifier inputs with arbitrary filenames. */
        ALLIUM(".allium", "--"),
        /** Alloy specifications. */
        ALLOY(".als", "//"),
        /** Lean specifications with directives restricted to the leading comment preamble. */
        LEAN(".lean", "--");

        private final String extension;
        private final String comment;

        Language(String extension, String comment) {
            this.extension = extension;
            this.comment = comment;
        }

        private static Language infer(Path model) {
            var name = model.getFileName().toString().toLowerCase(Locale.ROOT);
            for (var language : values()) {
                if (name.endsWith(language.extension)) return language;
            }
            return ALLIUM;
        }
    }

    private static final Pattern REPLACEMENT = Pattern.compile("^(replace\\s+\\S+\\s[^ ]* )(.*)\\z", Pattern.DOTALL);
    private static final Pattern TLA_MODULE = Pattern.compile("-{4,} *MODULE");

    private final Path source;
    private final Path model;
    private final Language language;
    private final String kind;
    private final List<String> lines = new ArrayList<>();
    private final List<Integer> numbers = new ArrayList<>();
    private boolean present;
    private boolean invalidDirectives;
    private boolean unreadableInput;

    private ModelDirectives(Path model, Language language, String kind, Path source) {
        this.model = model;
        this.language = language;
        this.kind = kind;
        this.source = source;
    }

    /**
     * Reads one kind of directive, rejecting mixed inline and legacy declarations.
     * Only standalone native line comments are directives; strings and block comments are ignored.
     * Lean directives belong in the leading ordinary comment preamble, before documentation, imports or other commands.
     * @param model the original model, which may be absent when reading a legacy manifest
     * @param kind {@code binding}, {@code export}, or {@code mutation}
     * @return declarations in source order, including their original locations
     * @throws IOException if an existing input cannot be read
     * @throws IllegalArgumentException if directives are malformed or mixed with a legacy manifest
     */
    public static ModelDirectives read(Path model, String kind) throws IOException {
        return readAll(model, Set.of(kind)).get(kind);
    }

    /**
     * Reads multiple declaration kinds in one model scan, checking their legacy sidecars separately.
     * @param model original model
     * @param kinds declaration kinds to consume
     * @return declarations keyed by kind
     * @throws IOException if inputs cannot be read
     */
    public static Map<String, ModelDirectives> readAll(Path model, Set<String> kinds) throws IOException {
        return readAll(model, Language.infer(model), kinds);
    }

    /**
     * Reads multiple declaration kinds using a known language rather than the filename.
     * @param model original model
     * @param language native model language
     * @param kinds declaration kinds to consume
     * @return declarations keyed by kind
     * @throws IOException if inputs cannot be read
     */
    public static Map<String, ModelDirectives> readAll(Path model, Language language, Set<String> kinds)
            throws IOException {
        try {
            return read(model, language, kinds, true);
        } catch (IOException failure) {
            throw new IOException(
                    "Cannot read @formal." + String.join("/@formal.", kinds) + " directives for " + model + ": "
                            + failure.getMessage(),
                    failure);
        }
    }

    /**
     * Detects declarations without validating them, so discovery can defer malformed or unreadable inputs until after output cleanup.
     * @param model the original model
     * @param kind {@code binding}, {@code export}, or {@code mutation}
     * @return declaration presence and invalid directive metadata
     */
    public static ModelDirectives discover(Path model, String kind) {
        return discoverAll(model, Set.of(kind)).get(kind);
    }

    /**
     * Discovers multiple declaration kinds in one model scan, deferring validation until task execution.
     * @param model original model
     * @param kinds declaration kinds to discover
     * @return declarations keyed by kind
     */
    public static Map<String, ModelDirectives> discoverAll(Path model, Set<String> kinds) {
        return discoverAll(model, Language.infer(model), kinds);
    }

    /**
     * Discovers declarations using a known language rather than the filename.
     * @param model original model
     * @param language native model language
     * @param kinds declaration kinds to discover
     * @return declarations keyed by kind
     */
    public static Map<String, ModelDirectives> discoverAll(Path model, Language language, Set<String> kinds) {
        try {
            return read(model, language, kinds, false);
        } catch (IOException unreadable) {
            var result = new LinkedHashMap<String, ModelDirectives>();
            for (var kind : kinds) {
                var declarations = new ModelDirectives(model, language, kind, model);
                declarations.invalidDirectives = true;
                declarations.unreadableInput = true;
                result.put(kind, declarations);
            }
            return result;
        }
    }

    private static Map<String, ModelDirectives> read(Path model, Language language, Set<String> kinds, boolean validate)
            throws IOException {
        var declarations = new LinkedHashMap<String, ModelDirectives>();
        for (var kind : kinds) {
            if (!EXTENSIONS.containsKey(kind)) throw new IllegalArgumentException("Unknown directive kind: " + kind);
            declarations.put(kind, new ModelDirectives(model, language, kind, model));
        }
        if (declarations.isEmpty()) return declarations;
        var inline = declarations.values().iterator().next();
        if (Files.isRegularFile(model)) {
            if (language == Language.LEAN) {
                try (var reader = Files.newBufferedReader(model)) {
                    inline.readLeanPreamble(reader, validate, declarations.values());
                } catch (IOException failure) {
                    throw new IOException("Cannot read " + model + ": " + failure.getMessage(), failure);
                }
            } else {
                inline.readInline(readContents(model, inline.allium()), validate, declarations.values());
            }
        }
        var result = new LinkedHashMap<String, ModelDirectives>();
        for (var entry : declarations.entrySet())
            result.put(entry.getKey(), entry.getValue().readLegacy(validate));
        return result;
    }

    private record LegacyCandidates(Path canonical, Path historical, Path owner) {}

    /**
     * Lists sidecars and owning models that can affect legacy metadata resolution, including absent paths.
     * @param model original model
     * @param kind {@code binding}, {@code export}, or {@code mutation}
     * @return canonical and historical sidecars, plus the historical sidecar's owner when applicable
     */
    public static List<Path> legacyInputs(Path model, String kind) {
        var candidates = legacyCandidates(model, Language.infer(model), kind);
        var result = new ArrayList<Path>();
        result.add(candidates.canonical());
        if (candidates.historical() != null) {
            if (!result.contains(candidates.historical())) result.add(candidates.historical());
            result.add(candidates.owner());
        }
        return List.copyOf(result);
    }

    private static LegacyCandidates legacyCandidates(Path model, Language language, String kind) {
        if (!EXTENSIONS.containsKey(kind)) throw new IllegalArgumentException("Unknown directive kind: " + kind);
        var filename = model.getFileName().toString();
        var stripSuffix = language == Language.ALLIUM && !kind.equals("binding")
                ? filename.endsWith(language.extension)
                : filename.toLowerCase(Locale.ROOT).endsWith(language.extension);
        var stem = stripSuffix ? filename.substring(0, filename.length() - language.extension.length()) : filename;
        var canonical = model.resolveSibling(stem + EXTENSIONS.get(kind));
        if (language == Language.ALLOY && kind.equals("export") && filename.endsWith(".als")) {
            var historical = model.resolveSibling(filename.replace(".als", ".export"));
            var owner = historical.resolveSibling(
                    historical.getFileName().toString().replaceFirst("\\.export$", ".als"));
            return new LegacyCandidates(canonical, historical, owner);
        }
        return new LegacyCandidates(canonical, null, null);
    }

    private ModelDirectives readLegacy(boolean validate) throws IOException {
        var inline = this;
        var candidates = legacyCandidates(model, language, kind);
        var legacy = candidates.canonical();
        if (candidates.historical() != null) {
            var older = candidates.historical();
            var owner = candidates.owner();
            var available = owner.equals(model) || !Files.isRegularFile(owner);
            if (available
                    && Files.isRegularFile(legacy)
                    && Files.isRegularFile(older)
                    && !legacy.equals(older)
                    && validate)
                throw new IllegalArgumentException(model + ": Found both legacy export plans " + legacy + " and "
                        + older + "; keep the intended plan or move its declarations into @formal.export comments");
            if ((available || !inline.present())
                    && !Files.exists(legacy, NOFOLLOW_LINKS)
                    && Files.exists(older, NOFOLLOW_LINKS)) legacy = older;
        }
        if (Files.exists(legacy, NOFOLLOW_LINKS) && !Files.isRegularFile(legacy)) {
            if (validate) throw new IllegalArgumentException(legacy + ": Expected a regular file for @formal." + kind);
            inline.invalidDirectives = true;
            return inline;
        }
        if (!Files.isRegularFile(legacy)) return inline;
        if (inline.present()) {
            if (!validate) return inline;
            throw new IllegalArgumentException(inline.location(0) + ": Declare @formal." + kind
                    + " either inline or in " + legacy + "; declarations exist both inline and in the legacy file");
        }
        var result = new ModelDirectives(model, language, kind, legacy);
        result.invalidDirectives = inline.invalidDirectives;
        result.present = true;
        if (!validate) return result;
        var contents = readContents(legacy, false);
        for (var i = 0; i < contents.size(); i++) {
            var line = kind.equals("export") ? contents.get(i) : contents.get(i).strip();
            if (!line.isBlank() && !line.stripLeading().startsWith("#")) result.add(line, i + 1);
        }
        return result;
    }

    private static List<String> readContents(Path source, boolean preserveCarriageReturns) throws IOException {
        try {
            return preserveCarriageReturns
                    ? List.of(Files.readString(source).split("\n", -1))
                    : Files.readAllLines(source);
        } catch (IOException failure) {
            throw new IOException("Cannot read " + source + ": " + failure.getMessage(), failure);
        }
    }

    private void add(String line, int number) {
        lines.add(line);
        numbers.add(number);
    }

    private String comment() {
        return language.comment;
    }

    private boolean allium() {
        return language == Language.ALLIUM;
    }

    private void readInline(List<String> contents, boolean validate, Collection<ModelDirectives> declarations) {
        if (!contents.isEmpty() && contents.get(0).startsWith("\ufeff")) {
            contents = new ArrayList<>(contents);
            contents.set(0, contents.get(0).substring(1));
        }
        var tla = language == Language.TLC;
        var alloy = language == Language.ALLOY;
        var allium = allium();
        var open = tla ? "(*" : "/*";
        var close = tla ? "*)" : "*/";
        var depth = 0;
        var string = false;
        var moduleLine = -1;
        var moduleColumn = 0;
        var modules = 0;
        if (tla) {
            var source = String.join("\n", contents);
            var header = tlaModuleStart(source);
            if (header >= 0) {
                var preamble = source.substring(0, header);
                readTlaProse(preamble.lines().toList(), 0, 0, validate, declarations);
                moduleLine = (int)
                        preamble.chars().filter(character -> character == '\n').count();
                moduleColumn = preamble.length() - preamble.lastIndexOf('\n') - 1;
            }
        }
        var lineComment = comment();
        for (var number = Math.max(0, moduleLine); number < contents.size(); number++) {
            var line = contents.get(number);
            var backtick = false;
            var escapedNewline = false;
            // Allium escapes consume the CR in CRLF, but directive values exclude that line terminator.
            var commentEnd =
                    allium && number + 1 < contents.size() && line.endsWith("\r") ? line.length() - 1 : line.length();
            var startOfCode = 0;
            if (number == moduleLine) {
                depth = 0;
                string = false;
                startOfCode = moduleColumn;
            }
            for (var i = startOfCode; i < line.length(); i++) {
                if (depth > 0) {
                    if (line.startsWith(close, i)) {
                        depth--;
                        i++;
                    } else if (tla && line.startsWith(open, i)) {
                        depth++;
                        i++;
                    }
                } else if (backtick) {
                    if (line.charAt(i) == '`' || line.charAt(i) == '\r') backtick = false;
                } else if (string) {
                    if (line.charAt(i) == '\\') {
                        escapedNewline = allium && i + 1 == line.length();
                        i++;
                    } else if (line.charAt(i) == '"') string = false;
                } else if (line.startsWith(lineComment, i) || (alloy && line.startsWith("--", i))) {
                    if (line.substring(0, i).isBlank()) {
                        readComment(
                                line.substring(i + 2, commentEnd).stripLeading(), number + 1, validate, declarations);
                    }
                    break;
                } else if (tla
                        && line.charAt(i) == '-'
                        && (i == 0 || line.charAt(i - 1) != '-')
                        && TLA_MODULE.matcher(line).region(i, line.length()).lookingAt()) {
                    modules++;
                } else if (tla && modules > 0 && line.startsWith("====", i)) {
                    if (--modules == 0) {
                        readTlaProse(contents, number, i, validate, declarations);
                        return;
                    }
                    while (i + 1 < line.length() && line.charAt(i + 1) == '=') i++;
                } else if ((tla || alloy) && line.startsWith(open, i)) {
                    depth++;
                    i++;
                } else if (allium && line.charAt(i) == '`') {
                    backtick = true;
                } else if (line.charAt(i) == '"') {
                    string = true;
                }
            }
            if (allium && !escapedNewline) string = false;
        }
    }

    private record CommentRange(int start, int end) {}

    private void readTlaProse(
            List<String> contents,
            int firstLine,
            int firstColumn,
            boolean validate,
            Collection<ModelDirectives> declarations) {
        var source =
                String.join("\n", contents.subList(firstLine, contents.size())).substring(firstColumn);
        var comments = balancedTlaComments(source);
        var offset = 0;
        var comment = 0;
        for (var number = firstLine; number < contents.size(); number++) {
            var line = number == firstLine ? contents.get(number).substring(firstColumn) : contents.get(number);
            var text = line.stripLeading();
            var position = offset + line.length() - text.length();
            while (comment < comments.size() && comments.get(comment).end() <= position) comment++;
            if (text.startsWith("\\*")
                    && (comment == comments.size() || comments.get(comment).start() > position))
                readComment(text.substring(2).stripLeading(), number + 1, validate, declarations);
            offset += line.length() + 1;
        }
    }

    private static List<CommentRange> balancedTlaComments(String source) {
        // Pair comments first so an unmatched prose opener cannot hide the remaining directives.
        var openings = new ArrayDeque<Integer>();
        var comments = new ArrayList<CommentRange>();
        for (var i = 0; i < source.length(); i++) {
            if (source.startsWith("(*", i)) {
                openings.push(i++);
            } else if (source.startsWith("*)", i) && !openings.isEmpty()) {
                var start = openings.pop();
                while (!comments.isEmpty() && comments.get(comments.size() - 1).start() >= start)
                    comments.remove(comments.size() - 1);
                comments.add(new CommentRange(start, i + 2));
                i++;
            } else if (openings.isEmpty() && source.startsWith("\\*", i)) {
                var newline = source.indexOf('\n', i);
                if (newline < 0) break;
                i = newline;
            }
        }
        return comments;
    }

    private void readLeanPreamble(BufferedReader reader, boolean validate, Collection<ModelDirectives> declarations)
            throws IOException {
        // Lean macros can extend string syntax, so metadata must precede code rather than lexing arbitrary terms.
        var depth = 0;
        String line;
        var number = 0;
        while ((line = readPhysicalLine(reader)) != null) {
            number++;
            if (number == 1 && line.startsWith("\ufeff")) line = line.substring(1);
            for (var i = 0; i < line.length(); i++) {
                if (depth == 0 && (line.startsWith("/-!", i) || line.startsWith("/--", i))) {
                    return;
                } else if (line.startsWith("/-", i)) {
                    depth++;
                    i++;
                } else if (depth > 0) {
                    if (line.startsWith("-/", i)) {
                        depth--;
                        i++;
                    }
                } else if (line.startsWith("--", i)) {
                    if (line.substring(0, i).isBlank())
                        readComment(line.substring(i + 2).stripLeading(), number, validate, declarations);
                    break;
                } else if (!Character.isWhitespace(line.charAt(i))) {
                    return;
                }
            }
        }
    }

    private static String readPhysicalLine(BufferedReader reader) throws IOException {
        // A bare carriage return is part of a Lean line comment, not a new physical line.
        var line = new StringBuilder();
        int character;
        while ((character = reader.read()) != -1 && character != '\n') line.append((char) character);
        if (character == -1 && line.isEmpty()) return null;
        if (character == '\n' && !line.isEmpty() && line.charAt(line.length() - 1) == '\r')
            line.setLength(line.length() - 1);
        return line.toString();
    }

    private static int tlaModuleStart(String source) {
        // SANY treats all pre-module text as prose, even unmatched comment delimiters.
        var header = TLA_MODULE.matcher(source);
        for (var i = 0; i < source.length(); i++) {
            if (source.charAt(i) == '-'
                    && (i == 0 || source.charAt(i - 1) != '-')
                    && header.region(i, source.length()).lookingAt()) return i;
        }
        return -1;
    }

    private static void readComment(
            String text, int number, boolean validate, Collection<ModelDirectives> declarations) {
        for (var declaration : declarations) declaration.readComment(text, number, validate);
    }

    private void readComment(String text, int number, boolean validate) {
        if (!text.startsWith("@formal.")) return;
        var parts = text.substring("@formal.".length()).split("\\s+", 2);
        if (EXTENSIONS.containsKey(parts[0]) && !parts[0].equals(kind)) return;
        if (!validate) {
            if (!EXTENSIONS.containsKey(parts[0]) || parts.length != 2 || parts[1].isBlank()) invalidDirectives = true;
            else if (parts[0].equals(kind)) present = true;
            return;
        }
        if (!EXTENSIONS.containsKey(parts[0]) || parts.length != 2 || parts[1].isBlank()) {
            throw new IllegalArgumentException(model + ":" + number
                    + ": Expected @formal.binding, @formal.export, or @formal.mutation followed by a declaration");
        }
        if (parts[0].equals(kind)) {
            present = true;
            var payload = kind.equals("export") ? parts[1].stripLeading() : parts[1].strip();
            var operation = payload.split("\\s+", 2)[0];
            if (kind.equals("export") && operation.equals("map")) payload = stripMappingSpaces(payload);
            else if (kind.equals("export")
                    && !List.of("replace", "constant").contains(operation)
                    && !(allium() && List.of("initial", "witness").contains(operation)))
                payload = payload.stripTrailing();
            if (kind.equals("export") && operation.equals("replace")) payload = decodeReplacement(payload, number);
            add(payload, number);
        }
    }

    private static String stripMappingSpaces(String payload) {
        var end = payload.length();
        while (end > 0 && payload.charAt(end - 1) == ' ') end--;
        return payload.substring(0, end);
    }

    private String decodeReplacement(String payload, int number) {
        var replacement = REPLACEMENT.matcher(payload);
        if (!replacement.matches()) return payload;
        var destination = replacement.group(2);
        if (destination.equals("\"\"")) destination = "";
        else if (destination.startsWith("json:")) {
            try {
                destination = StringValues.scalar(destination.substring("json:".length()));
            } catch (IllegalArgumentException failure) {
                throw new IllegalArgumentException(
                        model + ":" + number + ": Invalid JSON replacement destination", failure);
            }
        }
        if (destination.indexOf('\t') >= 0 || destination.indexOf('\n') >= 0 || destination.indexOf('\r') >= 0)
            throw new IllegalArgumentException(
                    model + ":" + number + ": Replacement destinations cannot contain TSV tabs or line breaks");
        return replacement.group(1) + destination;
    }

    /**
     * Identifies the source containing these declarations.
     * @return the model or legacy manifest
     */
    public Path source() {
        return source;
    }

    /**
     * Reports whether declarations came from a legacy sidecar.
     * @return whether a sidecar supplied these declarations
     */
    public boolean legacy() {
        return !source.equals(model);
    }

    /**
     * Returns declarations in source order.
     * @return declaration text without comment markers
     */
    public List<String> lines() {
        return List.copyOf(lines);
    }

    /**
     * Reports whether this kind of metadata was supplied.
     * @return whether inline declarations or a legacy manifest exist
     */
    public boolean present() {
        return present;
    }

    /**
     * Identifies invalid directives discovered without enabling bindings or exports.
     * @return whether task-time validation must report a malformed directive
     */
    public boolean requiresValidation() {
        return invalidDirectives;
    }

    /**
     * Identifies discovery failures caused by unreadable input rather than malformed declarations.
     * @return whether discovery could not read the inputs
     */
    public boolean unreadable() {
        return unreadableInput;
    }

    /**
     * Resolves a declaration's original source location.
     * @param index zero-based declaration index
     * @return a file and line number, or the model path when there are no declarations
     */
    public String location(int index) {
        return source + (numbers.isEmpty() ? "" : ":" + numbers.get(index));
    }

    private Path legacyExportOwner() {
        if (language != Language.ALLOY || !kind.equals("export")) return null;
        var owner = source.resolveSibling(source.getFileName().toString().replaceFirst("\\.export$", ".als"));
        return !owner.equals(model) && Files.isRegularFile(owner) ? owner : null;
    }

    private String legacyExportWarning() {
        var name = model.getFileName().toString();
        if (language != Language.ALLOY || !kind.equals("export") || !name.endsWith(".als")) return "";
        var command = " Inline Alloy export plans require exactly one command named Export with expect 1;"
                + " add or update that command when migrating.";
        var older = name.replace(".als", ".states.tsv");
        var current = name.substring(0, name.length() - ".als".length()) + ".states.tsv";
        if (older.equals(current)
                || !Files.isRegularFile(legacyCandidates(model, language, kind).historical())) return command;
        return command + " Export tables now use " + current + " instead of " + older
                + "; update readers of the old filename.";
    }

    /**
     * Emits a migration warning if declarations came from a legacy manifest.
     * @param warning the application's warning logger
     */
    public void warnIfLegacy(Consumer<String> warning) {
        if (!source.equals(model)) {
            if (kind.equals("binding") && lines.isEmpty() && language != Language.LEAN) {
                warning.accept(source + " is deprecated; this file enables field inference without declarations. Add '"
                        + comment() + " @formal.binding record <current generated name>' to " + model
                        + " before you remove the sidecar to keep inference enabled.");
                return;
            }
            var owner = legacyExportOwner();
            var alloyExport = language == Language.ALLOY && kind.equals("export");
            var action = owner != null ? "copy" : "move";
            warning.accept(source + " is deprecated; " + action + " its declarations into "
                    + model + " using '" + comment()
                    + " @formal." + kind + " <declaration>' comments."
                    + legacyExportWarning()
                    + (owner == null
                            ? ""
                            : " This plan is also owned by " + owner + "; leave " + source
                                    + " in place until that model's export declarations have migrated inline.")
                    + (owner == null && alloyExport
                            ? " Switch every fallback consumer to inline directives or its own canonical plan in the same change that removes "
                                    + source + "."
                            : "")
                    + (kind.equals("export")
                            ? " Inline replacements reserve \"\" for deletion; use json:<JSON string> to preserve literal quotes or a json: prefix."
                            : "")
                    + (language == Language.LEAN
                            ? " Place them in the leading ordinary comment preamble, before documentation, imports or other commands."
                            : ""));
        }
    }
}
