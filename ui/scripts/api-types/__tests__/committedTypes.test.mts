// Compare the committed schema with the API export, both as generated source and as runtime metadata.
import { strict as assert } from "node:assert";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import type { Domain, FieldSpec } from "../../../src/domain/api/resourceSchema.ts";
import {
  API_FIELDS,
  API_SCHEMA,
  ExecutionMode,
  JobStatus,
  NotificationEventType,
} from "../../../src/domain/generated/apiResources.ts";
import { readModel, type TypeDescriptorJson } from "../lib/modelJson.mts";
import { MODEL_FILE, RESOURCES_FILE } from "../lib/paths.mts";
import { renderResources } from "../lib/renderResources.mts";

const readCommittedModel = () => readModel(JSON.parse(readFileSync(MODEL_FILE, "utf8")));

test("committed apiResources.ts equals a render of the committed model", async () => {
  assert.equal(await renderResources(readCommittedModel()), readFileSync(RESOURCES_FILE, "utf8"));
});

test("rendering is deterministic", async () => {
  assert.equal(await renderResources(readCommittedModel()), await renderResources(readCommittedModel()));
});

const expectedDomain = (type: TypeDescriptorJson): Domain => {
  switch (type.kind) {
    case "number":
    case "string":
      return type.format ?? type.kind;
    case "boolean":
    case "unknown":
      return type.kind;
    case "datetime":
      return { datetime: type.format };
    case "enum":
      return { enum: type.name ? Object.fromEntries(type.values.map((value) => [value, value])) : type.values };
    case "array":
      return { array: expectedDomain(type.items) };
    case "map":
      return { map: expectedDomain(type.values) };
  }
};

const describeField = <const S extends FieldSpec>(name: string, ...spec: S) => ({ name, spec });

test("every exported resource retains its relationships, field bindings and select-only attributes", () => {
  const resources = new Map(readCommittedModel().types.map((resource) => [resource.name, resource]));
  assert.deepEqual(Object.keys(API_SCHEMA), [...resources.keys()].sort());
  assert.deepEqual(Object.keys(API_FIELDS), Object.keys(API_SCHEMA));
  const graph = new Map(Object.entries(API_SCHEMA));
  for (const [resourceName, schema] of Object.entries(API_FIELDS)) {
    const resource = resources.get(resourceName);
    assert.ok(resource, resourceName);
    assert.equal(graph.get(resourceName)?.root, resource.root, `${resourceName}.root`);
    const relationships = resource.relationships.map(({ name, target, many, required }) => [
      name,
      { type: target ?? "string", many, required },
    ]);
    assert.deepEqual(
      graph.get(resourceName)?.relationships,
      Object.fromEntries(relationships),
      `${resourceName}.relationships`
    );

    const fields: Record<string, { name: string; spec: FieldSpec }> = {
      id: { name: "id", spec: [resource.idType] },
    };
    const selectOnly: Record<string, FieldSpec> = {};
    for (const { name, type, nullable, optional, computed } of resource.attributes) {
      const spec: [...FieldSpec] = [expectedDomain(type)];
      if (nullable) {
        spec.push("nullable");
      }
      if (optional) {
        spec.push("optional");
      }
      if (computed) {
        spec.push("computed");
      }
      if (optional || computed || ["array", "map", "unknown"].includes(type.kind)) {
        selectOnly[name] = spec;
      } else {
        fields[name] = { name, spec };
      }
    }
    assert.deepEqual(schema.bind(describeField), fields, `${resourceName}.fields`);
    assert.deepEqual(schema.selectOnly, selectOnly, `${resourceName}.selectOnly`);
  }
});

test("field specs distinguish Java identifiers and scalar formats from their wire types", () => {
  const workspace = API_FIELDS.workspace.bind(describeField);
  assert.deepEqual(API_FIELDS.action.bind(describeField).id.spec, ["string"]);
  assert.deepEqual(API_FIELDS.job.bind(describeField).id.spec, ["int32"]);
  assert.deepEqual(workspace.id.spec, ["uuid"]);
  assert.deepEqual(API_FIELDS.project_summary.bind(describeField).organizationId.spec, ["uuid", "nullable"]);
  assert.deepEqual(API_FIELDS.workspacetag.bind(describeField).tagId.spec, ["string"]);
  assert.deepEqual(workspace.driftJobId.spec, ["int32", "nullable"]);
  assert.deepEqual(workspace.currentMonthlyCost.spec, ["decimal", "nullable"]);
});

test("field specs retain enum references, date precision and independent response flags", () => {
  const job = API_FIELDS.job.bind(describeField);
  assert.equal(job.status.spec[0].enum, JobStatus);
  assert.equal(API_FIELDS.workspace.selectOnly.effectiveExecutionMode[0].enum, ExecutionMode);
  assert.deepEqual(job.createdDate.spec, [{ datetime: "rfc3339-seconds-utc" }, "nullable"]);
  assert.deepEqual(API_FIELDS.announcement.bind(describeField).startsAt.spec, [
    { datetime: "rfc3339-fraction-utc" },
    "nullable",
  ]);
  assert.deepEqual(API_FIELDS.job.selectOnly.output, ["string", "nullable", "optional"]);
  assert.equal(Object.hasOwn(API_FIELDS.notification_configuration.bind(describeField), "signingSecret"), false);
  assert.deepEqual(API_FIELDS.job.selectOnly.planDurationMs, ["int64", "nullable", "computed"]);
  assert.deepEqual(API_FIELDS.job.selectOnly.variables, [{ map: "string" }, "nullable", "optional", "computed"]);
});

test("notification triggers require an event type and allow a null job status", () => {
  const trigger = API_FIELDS.notification_trigger.bind(describeField);
  assert.deepEqual(trigger.eventType.spec, [{ enum: NotificationEventType }]);
  assert.deepEqual(trigger.jobStatus.spec, [{ enum: JobStatus }, "nullable"]);
});
