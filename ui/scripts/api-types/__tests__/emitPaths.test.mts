// Tests for the paths emitter, plus a check that the committed apiPaths.ts matches the resource model.
import { strict as assert } from "node:assert";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { generatePaths, type SchemaType } from "../lib/emitPaths.mts";
import { readModel } from "../lib/modelJson.mts";
import { MODEL_FILE, PATHS_FILE } from "../lib/paths.mts";
import { pathsSchema, renderPaths } from "../lib/writePaths.mts";

const schema: Record<string, SchemaType> = {
  widget: {
    root: true,
    relationships: {
      parts: { type: "part", many: true, required: false },
      owner: { type: "federated_claim", many: false, required: true },
      maker: { type: "part", many: false, required: false },
    },
  },
  part: { root: false, relationships: {} },
  federated_claim: { root: false, relationships: {} },
};

test("pathsSchema retains only root and relationship facts from the model", () => {
  const projected = pathsSchema({
    types: [
      {
        name: "widget",
        root: false,
        idType: "string",
        attributes: [{ name: "title", type: { kind: "string" }, nullable: false, optional: false }],
        relationships: [
          { name: "parts", target: "part", many: true, required: false },
          { name: "owner", many: false, required: true },
        ],
      },
    ],
  });
  assert.deepEqual(projected, {
    widget: {
      root: false,
      relationships: {
        parts: { type: "part", many: true, required: false },
        owner: { type: "string", many: false, required: true },
      },
    },
  });
});

test("exposes every type on fields", () => {
  const source = generatePaths(schema);
  assert.match(source, /part: fragmentBuilder\("part"\),/);
  assert.match(source, /federated_claim: fragmentBuilder\("federated_claim"\),/);
  assert.match(source, /widget: fragmentBuilder\("widget"\),/);
});

test("sorts types by code unit, not locale", () => {
  const source = generatePaths({
    alpha: { root: true, relationships: {} },
    Zulu: { root: true, relationships: {} },
  });
  assert.ok(source.indexOf("  Zulu: fragmentBuilder") < source.indexOf("  alpha: fragmentBuilder"));
});

test("refuses __proto__ as a type name", () => {
  assert.throws(
    () => generatePaths({ ["__proto__"]: { root: true, relationships: {} } }),
    /Type "__proto__" cannot be a generated object key/
  );
});

test("imports from the given locations", () => {
  const source = generatePaths(schema, { api: "../../api" });
  assert.match(source, /from "\.\.\/\.\.\/api\/fieldSelection";/);
});

test("the committed apiPaths.ts is what the committed model generates", async () => {
  const model = readModel(JSON.parse(readFileSync(MODEL_FILE, "utf8")));
  const expected = await renderPaths(pathsSchema(model));
  assert.equal(readFileSync(PATHS_FILE, "utf8"), expected, "run `yarn api-types:paths`");
});
