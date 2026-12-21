// Runs the generate script end to end, so one command keeps both committed generated files current.
import { strict as assert } from "node:assert";
import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { test } from "node:test";
import { API_DIR, importSpecifier, PATHS_FILE, RESOURCES_FILE, UI_ROOT } from "../lib/paths.mts";

const generateInto = (dir: string) =>
  execFileSync(
    process.execPath,
    [resolve(UI_ROOT, "scripts/api-types/generate.mts"), "--out", join(dir, "apiResources.ts")],
    { stdio: "pipe" }
  );

const IMPORT = /^import [^;]*;\n/gm;

// Only the import specifiers depend on where the file is written, so the rest must match the committed file exactly.
test("generate.mts writes apiResources.ts and apiPaths.ts as committed", () => {
  const dir = mkdtempSync(join(tmpdir(), "api-types-"));
  try {
    generateInto(dir);
    const resources = readFileSync(join(dir, "apiResources.ts"), "utf8");
    assert.ok(resources.includes(`from "${importSpecifier(dir, API_DIR)}/resourceSchema";`));
    assert.equal(resources.replace(IMPORT, ""), readFileSync(RESOURCES_FILE, "utf8").replace(IMPORT, ""));
    const written = readFileSync(join(dir, "apiPaths.ts"), "utf8");
    const committed = readFileSync(PATHS_FILE, "utf8");
    const committedImports = committed.match(IMPORT) ?? [];
    assert.equal(written.match(IMPORT)?.length, committedImports.length);
    let index = 0;
    const rewritten = written.replace(IMPORT, () => committedImports[index++] ?? "");
    assert.equal(rewritten, committed);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("apiPaths.ts written elsewhere imports the query layer from where it is", () => {
  const dir = mkdtempSync(join(tmpdir(), "api-types-"));
  try {
    generateInto(dir);
    const source = readFileSync(join(dir, "apiPaths.ts"), "utf8");
    const api = importSpecifier(dir, API_DIR);
    assert.ok(source.includes(`from "${api}/fieldSelection";`), source.slice(0, 600));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
