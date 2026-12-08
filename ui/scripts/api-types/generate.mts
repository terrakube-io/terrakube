#!/usr/bin/env node
// Regenerates the UI's JSON:API resource types from the model the API's ResourceModelExportTest exports, and the
// apiPaths.ts beside them.
//   node scripts/api-types/generate.mts [--model <file>] [--out <file>]
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { parseArgs } from "node:util";
import type { ModelJson } from "./lib/modelJson.mts";
import { MODEL_FILE, RESOURCES_FILE } from "./lib/paths.mts";
import { renderResources } from "./lib/renderResources.mts";
import { writePaths } from "./lib/writePaths.mts";

const { values } = parseArgs({
  options: {
    model: { type: "string" },
    out: { type: "string" },
  },
});
const model = values.model ?? MODEL_FILE;
const out = values.out ?? RESOURCES_FILE;

const json = JSON.parse(readFileSync(model, "utf8")) as ModelJson;
mkdirSync(dirname(out), { recursive: true });
writeFileSync(out, await renderResources(json));
console.error(`wrote ${out}`);
await writePaths(out, resolve(dirname(out), "apiPaths.ts"));
for (const problem of json.problems ?? []) {
  console.error(`warning: ${problem}`);
}
