import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";
import { test } from "node:test";

const assets = new URL("../docs/build/highlightjs/", import.meta.url);
const context = vm.createContext({ console });
vm.runInContext(readFileSync(new URL("highlight.min.js", assets), "utf8"), context);
for (const language of ["tlaplus", "allium", "alloy", "formal", "gradle", "lean"]) {
    vm.runInContext(readFileSync(new URL(`languages/${language}.min.js`, assets), "utf8"), context);
}
const { hljs } = context;

for (const [language, fixture, keyword] of [
    ["tla+", "Counter.tla", "VARIABLE"],
    ["tlcconfig", "Passing.cfg", "INVARIANT"],
    ["allium", "Semantics.allium", "entity"],
    ["alloy", "TutorialItems.als", "sig"],
    ["lean", "lean/Discount.lean", "def"],
    ["lean", "lean/DiscountProof.lean", "theorem"],
    ["lean", "lean/DiscountCases.lean", "do"],
]) {
    test(`${language} highlights ${fixture}`, () => {
        const source = readFileSync(
            new URL(`../plugin/src/integrationTest/resources/verifiers/${fixture}`, import.meta.url),
            "utf8"
        );
        const highlighted = hljs.highlight(source, { language, ignoreIllegals: false });
        assert.equal(highlighted.illegal, false);
        assert.ok(highlighted.value.includes(`<span class="hljs-keyword">${keyword}</span>`));
    });
}

for (const [language, source] of [
    ["tlaplus", String.raw`\* VARIABLE "ignored" 42`],
    ["allium", '-- entity "ignored" 42'],
    ["alloy", '// sig "ignored" 42'],
    ["lean", '-- theorem "ignored" 42'],
]) {
    test(`${language} keeps keywords inside comments unhighlighted`, () => {
        const { value } = hljs.highlight(source, { language });
        assert.match(value, /^<span class="hljs-comment">/);
        assert.doesNotMatch(value, /hljs-keyword|hljs-string|hljs-number/);
    });
}

test("Lean highlights proof syntax after nested comments", () => {
    const source = '/- outer /- theorem -/ "ignored" 42 -/\ntheorem sample : 0 ≤ 1 := by decide';
    const { value } = hljs.highlight(source, { language: "lean" });
    const [comment, proof] = value.split("\n");
    assert.match(comment, /^<span class="hljs-comment">.*42 -\/<\/span>$/);
    assert.doesNotMatch(comment, /hljs-keyword|hljs-string|hljs-number/);
    assert.match(proof, /<span class="hljs-keyword">theorem<\/span>/);
    assert.match(proof, /<span class="hljs-number">0<\/span>/);
    assert.match(proof, /<span class="hljs-operator">≤<\/span>/);
    assert.match(proof, /<span class="hljs-keyword">decide<\/span>/);
});

test("Lean highlights evaluation commands and interpolated strings", () => {
    const { value } = hljs.highlight('#eval s!"{true}"', { language: "lean" });
    assert.match(value, /<span class="hljs-meta">#eval<\/span>/);
    assert.match(value, /<span class="hljs-string">s!&quot;\{true\}&quot;<\/span>/);
});

for (const language of ["kotlin", "java", "shell"]) {
    test(`the bundled highlighter retains ${language} support`, () => {
        assert.ok(hljs.getLanguage(language));
    });
}

test("Gradle Kotlin DSL highlights plugin declarations and configuration calls", () => {
    const source = readFileSync(
        new URL("../plugin/src/integrationTest/resources/examples/tutorial-allium.gradle.kts", import.meta.url),
        "utf8"
    );
    const { value } = hljs.highlight(source, { language: "kotlin" });
    for (const name of ["plugins", "id", "version", "allium", "repository"]) {
        assert.ok(value.includes(`<span class="hljs-built_in">${name}</span>`), name);
    }
});

test("refreshing a preview preserves Kotlin and Gradle DSL highlighting", () => {
    const source = 'plugins { id("sample") version "1.0" }\nval enabled = true';
    const before = hljs.highlight(source, { language: "kotlin" }).value;
    vm.runInContext(readFileSync(new URL("languages/gradle.min.js", assets), "utf8"), context);
    assert.equal(hljs.highlight(source, { language: "kotlin" }).value, before);
    assert.match(before, /class="hljs-keyword">val/);
    assert.match(before, /class="hljs-built_in">plugins/);
});

for (const [language, fixture, token, scope] of [
    ["formalbindings", "TutorialDecision.bindings", "boolean", "type"],
    ["formalexport", "TutorialAlliumDecision.export", "input", "keyword"],
    ["formalmutations", "Stock.mutations", "require_veto", "attr"],
]) {
    test(`${language} highlights ${fixture}`, () => {
        const source = readFileSync(
            new URL(`../plugin/src/integrationTest/resources/verifiers/${fixture}`, import.meta.url),
            "utf8"
        );
        const { value } = hljs.highlight(source, { language });
        assert.ok(value.includes(`<span class="hljs-${scope}">${token}</span>`));
    });
}

test("the local theme styles formal-language tokens", () => {
    const css = readFileSync(new URL("styles/github.min.css", assets), "utf8");
    for (const token of ["keyword", "number", "string", "comment", "literal", "built_in", "type", "attr"]) {
        assert.ok(css.includes(`.hljs-${token}`));
    }
});
