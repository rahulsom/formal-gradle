import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import test from "node:test";
import { centralStatus, releaseVersion, validateSource, waitForCentral } from "./release-support.mjs";

const bytes = Buffer.from("signed release");
const files = [{ path: "library.jar", sha256: createHash("sha256").update(bytes).digest("hex") }];

test("accepts stable and release candidate tags", () => {
    for (const version of ["0.1.0", "1.2.3", "0.1.0-rc.1", "1.2.3-rc.0", "1.2.3-rc.12"]) {
        assert.equal(releaseVersion(`v${version}`), version);
    }
    for (const tag of [
        "main",
        "v01.2.3",
        "v1.2.3-SNAPSHOT",
        "../v1.2.3",
        undefined,
        "v1.2.3-rc",
        "v1.2.3-rc.01",
        "v1.2.3-rc.-1",
        "v1.2.3-rc.1.extra",
        "v1.2.3-beta.1",
    ]) {
        assert.throws(() => releaseVersion(tag));
    }
});

for (const [name, responses, expected] of [
    ["missing release", [404], "absent"],
    ["matching release", [200], "present"],
    ["partially propagated release", [200, 404], "partial"],
]) {
    test(name, async () => {
        const inputs = responses.map((_, index) => ({ ...files[0], path: `library-${index}.jar` }));
        assert.equal(
            await centralStatus(inputs, async () => {
                const status = responses.shift();
                return new Response(status === 200 ? bytes : null, { status });
            }),
            expected
        );
    });
}

for (const [name, response] of [
    ["mismatched immutable artifact", new Response("different bytes")],
    ["Central outage", new Response(null, { status: 503 })],
]) {
    test(`blocks publication for ${name}`, async () => {
        await assert.rejects(centralStatus(files, async () => response));
    });
}

test("waits until the entire release is downloadable", async () => {
    const states = ["absent", "partial", "present"];
    let pauses = 0;
    await waitForCentral(files, { status: async () => states.shift(), pause: async () => pauses++ });
    assert.equal(pauses, 2);
});

test("fails if Central never makes the release available", async () => {
    let time = 0;
    await assert.rejects(
        waitForCentral(files, {
            timeoutMs: 10,
            status: async () => "absent",
            now: () => time,
            pause: async () => {
                time += 10;
            },
        }),
        /publication remains blocked/
    );
});

test("recovery accepts only artifacts from the same release commit and trusted workflow", async () => {
    const source = {
        repository: { full_name: "rahulsom/formal-gradle" },
        event: "push",
        path: ".github/workflows/build.yml",
        head_sha: "release-commit",
    };
    const expected = { repository: "rahulsom/formal-gradle", commit: "release-commit" };
    await validateSource(source, expected);
    for (const change of [
        { head_sha: "another-commit" },
        { event: "pull_request" },
        { path: "other.yml" },
        { repository: { full_name: "a/fork" } },
    ]) {
        await assert.rejects(validateSource({ ...source, ...change }, expected));
    }
});

for (const version of ["0.1.0", "0.1.0-rc.1"]) {
    test(`requires the complete signed repository before publishing ${version}`, async (t) => {
        const { mkdtemp, mkdir, writeFile, rm } = await import("node:fs/promises");
        const { tmpdir } = await import("node:os");
        const { join } = await import("node:path");
        const { releaseFiles } = await import("./release-support.mjs");
        const root = await mkdtemp(join(tmpdir(), "formal-release-"));
        t.after(() => rm(root, { recursive: true, force: true }));
        const directory = join(root, `io/github/rahulsom/formal-verification-support/${version}`);
        await mkdir(directory, { recursive: true });
        await assert.rejects(releaseFiles(`v${version}`, root), /ENOENT/);
        const paths = [".pom", ".module", ".jar", "-sources.jar", "-javadoc.jar"].flatMap((suffix) => [
            suffix,
            suffix + ".asc",
        ]);
        for (const suffix of paths)
            await writeFile(join(directory, `formal-verification-support-${version}${suffix}`), bytes);
        const result = await releaseFiles(`v${version}`, root);
        assert.equal(result.length, 10);
        assert.ok(result.every((file) => file.sha256 === files[0].sha256));
        await writeFile(join(directory, `formal-verification-support-${version}.jar.asc`), "");
        await assert.rejects(releaseFiles(`v${version}`, root), /Empty release artifact/);
    });
}
