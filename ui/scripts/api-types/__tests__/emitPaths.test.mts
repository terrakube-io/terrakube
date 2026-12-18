// Tests for the paths emitter, plus a check that the committed apiPaths.ts matches API_SCHEMA.
import { strict as assert } from "node:assert";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { generatePaths, type SchemaType } from "../lib/emitPaths.mts";
import { PATHS_FILE, RESOURCES_FILE } from "../lib/paths.mts";
import { loadSchema, renderPaths } from "../lib/writePaths.mts";

const schema: Record<string, SchemaType> = {
  widget: {
    root: true,
    attributes: ["name"],
    relationships: {
      parts: { type: "part", many: true, required: false },
      owner: { type: "federated_claim", many: false, required: true },
      maker: { type: "part", many: false, required: false },
    },
  },
  part: { root: false, attributes: ["size"], relationships: {} },
  federated_claim: { root: false, attributes: [], relationships: {} },
};

test("exposes every type on fields", () => {
  const source = generatePaths(schema);
  assert.match(source, /part: fragmentBuilder\("part"\),/);
  assert.match(source, /federated_claim: fragmentBuilder\("federated_claim"\),/);
  assert.match(source, /widget: fragmentBuilder\("widget"\),/);
});

test("sorts types by code unit, not locale", () => {
  const source = generatePaths({
    alpha: { root: true, attributes: [], relationships: {} },
    Zulu: { root: true, attributes: [], relationships: {} },
  });
  assert.ok(source.indexOf("  Zulu: fragmentBuilder") < source.indexOf("  alpha: fragmentBuilder"));
});

test("refuses __proto__ as a type name", () => {
  assert.throws(
    () => generatePaths(JSON.parse('{"__proto__": {"root": true, "attributes": [], "relationships": {}}}')),
    /Type "__proto__" cannot be a generated object key/
  );
});

test("imports from the given locations", () => {
  const source = generatePaths(schema, { api: "../../api" });
  assert.match(source, /from "\.\.\/\.\.\/api\/fieldSelection";/);
});

test("the committed apiPaths.ts is what API_SCHEMA generates", async () => {
  const expected = await renderPaths(await loadSchema(RESOURCES_FILE));
  assert.equal(readFileSync(PATHS_FILE, "utf8"), expected, "run `yarn api-types:paths`");
});
