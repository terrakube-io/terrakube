// The drift test: the committed generated file is exactly what the committed model renders to, so neither side can
// change without the other.
import { strict as assert } from "node:assert";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { API_FIELD_METADATA, API_SCHEMA } from "../../../src/domain/generated/apiResources.ts";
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

test("field metadata retains Java identifier and attribute domains separately from wire types", () => {
  assert.deepEqual(Object.keys(API_FIELD_METADATA), Object.keys(API_SCHEMA));
  assert.equal(API_FIELD_METADATA.action.idType, "string");
  assert.equal(API_FIELD_METADATA.job.idType, "int32");
  assert.equal(API_FIELD_METADATA.workspace.idType, "uuid");
  assert.equal(API_FIELD_METADATA.project_summary.formats.organizationId, "uuid");
  assert.equal(Object.hasOwn(API_FIELD_METADATA.workspacetag.formats, "tagId"), false);
  assert.equal(API_FIELD_METADATA.workspace.formats.driftJobId, "int32");
  assert.equal(API_FIELD_METADATA.workspace.formats.currentMonthlyCost, "decimal");
  assert.equal(API_FIELD_METADATA.job.formats.planDurationMs, "int64");
  assert.deepEqual(API_FIELD_METADATA.job.computed, ["applyDurationMs", "planDurationMs", "variables"]);
});
