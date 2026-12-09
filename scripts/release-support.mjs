import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { execFileSync } from "node:child_process";
import { appendFile, readFile } from "node:fs/promises";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { setTimeout } from "node:timers/promises";

const artifact = "formal-verification-support";
const groupPath = "io/github/rahulsom";

export function releaseVersion(tag) {
    assert.match(
        tag ?? "",
        /^v(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-rc\.(0|[1-9]\d*))?$/,
        "Expected a release tag such as v1.2.3 or v1.2.3-rc.1"
    );
    return tag.slice(1);
}

export async function releaseFiles(tag, root = "build/repos/releases") {
    const version = releaseVersion(tag);
    const base = `${groupPath}/${artifact}/${version}/${artifact}-${version}`;
    const paths = [".pom", ".module", ".jar", "-sources.jar", "-javadoc.jar"].flatMap((suffix) => [
        base + suffix,
        base + suffix + ".asc",
    ]);
    return Promise.all(
        paths.map(async (path) => {
            const bytes = await readFile(resolve(root, path));
            assert.ok(bytes.length > 0, `Empty release artifact: ${path}`);
            return { path, sha256: createHash("sha256").update(bytes).digest("hex") };
        })
    );
}

export async function centralStatus(files, request = fetch) {
    let present = 0;
    for (const file of files) {
        const response = await request(`https://repo.maven.apache.org/maven2/${file.path}`, {
            signal: AbortSignal.timeout(30_000),
        });
        if (response.status === 404) continue;
        assert.ok(response.ok, `Central returned HTTP ${response.status} for ${file.path}`);
        const digest = createHash("sha256")
            .update(Buffer.from(await response.arrayBuffer()))
            .digest("hex");
        assert.equal(digest, file.sha256, `Central artifact differs from the staged release: ${file.path}`);
        present++;
    }
    return present === files.length ? "present" : present === 0 ? "absent" : "partial";
}

export async function waitForCentral(
    files,
    { timeoutMs = 30 * 60_000, status = centralStatus, pause = setTimeout, now = Date.now } = {}
) {
    const deadline = now() + timeoutMs;
    do {
        // Transport failures and mismatched content fail closed; retry this job after investigating.
        if ((await status(files)) === "present") return;
        console.log("Waiting for the signed support release to be available from Maven Central...");
        await pause(30_000);
    } while (now() < deadline);
    throw new Error("Support release is not fully available from Maven Central; plugin publication remains blocked");
}

export function releaseCommit(tag, directory = process.cwd()) {
    releaseVersion(tag);
    return execFileSync("git", ["rev-parse", "--verify", `refs/tags/${tag}^{commit}`], {
        cwd: directory,
        encoding: "utf8",
        stdio: ["ignore", "pipe", "pipe"],
    }).trim();
}

export async function validateSource(run, { repository, commit }) {
    assert.equal(run.repository.full_name, repository, "Release artifacts must come from this repository");
    assert.equal(run.event, "push", "Release artifacts must come from a tag push");
    assert.equal(run.path, ".github/workflows/build.yml", "Release artifacts must come from the Build workflow");
    assert.equal(run.head_sha, commit, "Artifact source does not match the release tag");
}

async function main() {
    const mode = process.argv[2];
    const version = releaseVersion(process.env.RELEASE_TAG);
    if (mode === "validate-source") {
        assert.match(process.env.ARTIFACT_RUN_ID ?? "", /^\d+$/, "Expected the original Build run ID");
        const repository = process.env.GITHUB_REPOSITORY;
        const response = await fetch(
            `https://api.github.com/repos/${repository}/actions/runs/${process.env.ARTIFACT_RUN_ID}`,
            {
                headers: { Authorization: `Bearer ${process.env.GITHUB_TOKEN}`, Accept: "application/vnd.github+json" },
                signal: AbortSignal.timeout(30_000),
            }
        );
        assert.ok(response.ok, `Cannot validate artifact source: HTTP ${response.status}`);
        await validateSource(await response.json(), {
            repository,
            commit: releaseCommit(process.env.RELEASE_TAG),
        });
        return;
    }
    const files = await releaseFiles(process.env.RELEASE_TAG);
    if (mode === "validate") return;
    if (mode === "probe") {
        const status = await centralStatus(files);
        // A partial release may still be propagating; never submit another deployment in that case.
        if (status === "partial") await waitForCentral(files);
        await appendFile(process.env.GITHUB_OUTPUT, `available=${status !== "absent"}\nversion=${version}\n`);
    } else if (mode === "wait") {
        await waitForCentral(files);
    } else {
        throw new Error(`Unknown command: ${mode}`);
    }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
    await main();
}
