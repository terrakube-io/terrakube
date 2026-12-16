// The drift test: the committed generated file is exactly what the committed model renders to, so neither side can
// change without the other.
import { strict as assert } from "node:assert";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import type { ModelJson } from "../lib/modelJson.mts";
import { MODEL_FILE, RESOURCES_FILE } from "../lib/paths.mts";
import { renderResources } from "../lib/renderResources.mts";

const render = async (): Promise<string> => renderResources(JSON.parse(readFileSync(MODEL_FILE, "utf8")) as ModelJson);

test("committed apiResources.ts equals a render of the committed model", async () => {
  assert.equal(await render(), readFileSync(RESOURCES_FILE, "utf8"));
});

test("rendering is deterministic", async () => {
  assert.deepEqual(await render(), await render());
});
