// Tests for the JSON reader: the exported model's JSON shape in, the emitter's model out, descriptors mapped to TS types.
import { strict as assert } from "node:assert";
import { test } from "node:test";
import { readModel, tsTypeOf, type ModelJson, type TypeDescriptorJson } from "../lib/modelJson.mts";

const json = (types: ModelJson["types"]): ModelJson => ({
  formats: {},
  types,
  problems: [],
});

test("scalar kinds and datetime map to their TS names", () => {
  assert.equal(tsTypeOf({ kind: "string" }), "string");
  assert.equal(tsTypeOf({ kind: "number" }), "number");
  assert.equal(tsTypeOf({ kind: "boolean" }), "boolean");
  assert.equal(tsTypeOf({ kind: "unknown" }), "unknown");
  assert.equal(tsTypeOf({ kind: "datetime", format: "rfc3339-seconds-utc" }), "string");
});

test("named enum keeps its name and values", () => {
  const type: TypeDescriptorJson = { kind: "enum", name: "Category", values: ["TERRAFORM", "ENV"] };
  assert.equal(tsTypeOf(type), '"TERRAFORM" | "ENV"');
  const [attribute] =
    readModel(
      json([
        {
          name: "workspace",
          root: true,
          idType: { kind: "string", format: "uuid" },
          attributes: [{ name: "category", type, nullable: false, optional: false }],
          relationships: [],
        },
      ])
    ).types[0]?.attributes ?? [];
  assert.equal(attribute?.enumName, "Category");
  assert.deepEqual(attribute?.enumValues, ["TERRAFORM", "ENV"]);
  assert.equal(attribute?.tsType, '"TERRAFORM" | "ENV"');
});

test("unnamed enum is an inline union", () => {
  const type: TypeDescriptorJson = { kind: "enum", values: ["pending", "failed"] };
  assert.equal(tsTypeOf(type), '"pending" | "failed"');
  const [attribute] =
    readModel(
      json([
        {
          name: "job",
          root: true,
          idType: { kind: "number", format: "int32" },
          attributes: [{ name: "status", type, nullable: true, optional: true }],
          relationships: [],
        },
      ])
    ).types[0]?.attributes ?? [];
  assert.equal(attribute?.enumName, undefined);
  assert.equal(attribute?.enumValues, undefined);
  assert.equal(attribute?.tsType, '"pending" | "failed"');
});

test("nested array and map", () => {
  assert.equal(tsTypeOf({ kind: "array", items: { kind: "number" } }), "number[]");
  assert.equal(tsTypeOf({ kind: "map", values: { kind: "boolean" } }), "Record<string, boolean>");
  assert.equal(
    tsTypeOf({ kind: "map", values: { kind: "array", items: { kind: "enum", values: ["x"] } } }),
    'Record<string, "x"[]>'
  );
  assert.equal(
    tsTypeOf({ kind: "array", items: { kind: "map", values: { kind: "string" } } }),
    "Record<string, string>[]"
  );
});

test("an array of a multi-value enum parenthesises the union", () => {
  assert.equal(tsTypeOf({ kind: "array", items: { kind: "enum", values: ["A", "B"] } }), '("A" | "B")[]');
  assert.equal(
    tsTypeOf({ kind: "array", items: { kind: "enum", name: "Letter", values: ["A", "B"] } }),
    '("A" | "B")[]'
  );
});

test("an enum with no values is never", () => {
  assert.equal(tsTypeOf({ kind: "enum", values: [] }), "never");
  assert.equal(tsTypeOf({ kind: "array", items: { kind: "enum", values: [] } }), "never[]");
});

test("an unsupported kind throws and names it", () => {
  const descriptor: TypeDescriptorJson = JSON.parse('{"kind":"tuple"}');
  assert.throws(() => tsTypeOf(descriptor), /unsupported type descriptor kind: tuple/);
});

test("readModel keeps order and flags", () => {
  const model = readModel(
    json([
      {
        name: "zebra",
        root: false,
        idType: { kind: "number", format: "int32" },
        attributes: [
          { name: "zeta", type: { kind: "string", format: "uuid" }, nullable: true, optional: true },
          {
            name: "alpha",
            type: { kind: "number", format: "int64" },
            nullable: false,
            optional: false,
            computed: true,
          },
        ],
        relationships: [
          { name: "ownee", target: "alpha", many: true, required: false },
          { name: "owner", many: false, required: true },
        ],
      },
      {
        name: "alpha",
        root: true,
        idType: { kind: "string", format: "uuid" },
        attributes: [
          { name: "when", type: { kind: "datetime", format: "rfc3339-seconds-utc" }, nullable: false, optional: true },
        ],
        relationships: [],
      },
    ])
  );
  assert.deepEqual(
    model.types.map((type) => type.name),
    ["zebra", "alpha"]
  );
  const zebra = model.types[0];
  assert.deepEqual(
    zebra?.attributes.map((attribute) => attribute.name),
    ["zeta", "alpha"]
  );
  assert.equal(zebra?.idType, "int32");
  assert.equal(zebra?.attributes[0]?.format, "uuid");
  assert.equal(zebra?.attributes[0]?.tsType, "string");
  assert.equal(zebra?.attributes[1]?.format, "int64");
  assert.equal(zebra?.attributes[1]?.tsType, "number");
  assert.equal(zebra?.attributes[1]?.computed, true);
  assert.equal(zebra?.attributes[0]?.nullable, true);
  assert.equal(zebra?.attributes[0]?.optional, true);
  assert.equal(zebra?.attributes[1]?.nullable, false);
  assert.equal(zebra?.attributes[1]?.optional, false);
  assert.equal(zebra?.root, false);
  assert.deepEqual(zebra?.relationships, [
    { name: "ownee", target: "alpha", many: true, required: false },
    { name: "owner", target: undefined, many: false, required: true },
  ]);
  assert.equal(model.types[1]?.root, true);
  assert.equal(model.types[1]?.idType, "uuid");
  assert.equal(model.types[1]?.attributes[0]?.tsType, "string");
});

const widget = (extra: Partial<ModelJson["types"][number]>): ModelJson["types"][number] => ({
  name: "widget",
  root: true,
  idType: { kind: "string" },
  attributes: [],
  relationships: [],
  ...extra,
});

test("readModel preserves supported identifier kinds and formats", () => {
  const identifiers: ModelJson["types"][number]["idType"][] = [
    { kind: "string" },
    { kind: "string", format: "uuid" },
    { kind: "number" },
    { kind: "number", format: "int32" },
    { kind: "number", format: "int64" },
    { kind: "number", format: "decimal" },
  ];

  for (const idType of identifiers) {
    assert.equal(readModel(json([widget({ idType })])).types[0]?.idType, idType.format ?? idType.kind);
  }
});

test("readModel rejects unsupported or malformed identifier descriptors and names the resource", () => {
  for (const idType of [
    undefined,
    null,
    "uuid",
    {},
    { kind: "tuple" },
    { kind: "tuple", format: "uuid" },
    { kind: "string", format: "int32" },
    { kind: "number", format: "uuid" },
    { kind: "number", format: "float" },
    { kind: "string", format: null },
  ]) {
    const input: ModelJson = JSON.parse(JSON.stringify({ formats: {}, types: [{ ...widget({}), idType }] }));
    assert.throws(() => readModel(input), { message: `Unsupported widget.idType: ${JSON.stringify(idType)}` });
  }
});

test("readModel rejects incompatible attribute formats and names the field", () => {
  for (const type of [
    { kind: "number", format: "uuid" },
    { kind: "string", format: "int64" },
    { kind: "number", format: "float" },
    { kind: "string", format: null },
  ]) {
    const attributes = [{ name: "count", type, nullable: false, optional: false }];
    const input: ModelJson = JSON.parse(JSON.stringify({ formats: {}, types: [{ ...widget({}), attributes }] }));
    assert.throws(() => readModel(input), { message: `Unsupported widget.count.type: ${JSON.stringify(type)}` });
  }
});

test("readModel rejects incompatible scalar formats inside arrays and maps with the nested path", () => {
  const scalar = { kind: "number", format: "uuid" };
  const type = { kind: "array", items: { kind: "map", values: scalar } };
  const attributes = [{ name: "counts", type, nullable: false, optional: false }];
  const input: ModelJson = JSON.parse(JSON.stringify({ formats: {}, types: [{ ...widget({}), attributes }] }));
  assert.throws(() => readModel(input), {
    message: `Unsupported widget.counts.type.items.values: ${JSON.stringify(scalar)}`,
  });
});

test("readModel keeps nested scalar formats off the containing attribute", () => {
  const type: TypeDescriptorJson = {
    kind: "map",
    values: { kind: "array", items: { kind: "string", format: "uuid" } },
  };

  const attributes = [{ name: "ids", type, nullable: false, optional: false }];
  const attribute = readModel(json([widget({ attributes })])).types[0]?.attributes[0];
  assert.equal(attribute?.tsType, "Record<string, string[]>");
  assert.equal(attribute?.format, undefined);
});

test("readModel rejects nonboolean computed flags and names the field", () => {
  for (const computed of ["false", 0, null]) {
    const attributes = [{ name: "count", type: { kind: "number" }, nullable: false, optional: false, computed }];
    const input: ModelJson = JSON.parse(JSON.stringify({ formats: {}, types: [{ ...widget({}), attributes }] }));
    assert.throws(() => readModel(input), {
      message: `Unsupported widget.count.computed: ${JSON.stringify(computed)}`,
    });
  }
});

test("readModel refuses __proto__ as a type, attribute or relationship name", () => {
  assert.throws(
    () => readModel(json([widget({ name: "__proto__" })])),
    /Type "__proto__" cannot be a generated object key/
  );
  assert.throws(
    () =>
      readModel(
        json([
          widget({ attributes: [{ name: "__proto__", type: { kind: "string" }, nullable: true, optional: true }] }),
        ])
      ),
    /Attribute widget\.__proto__ cannot be a generated object key/
  );
  assert.throws(
    () =>
      readModel(
        json([widget({ relationships: [{ name: "__proto__", target: "widget", many: true, required: false }] })])
      ),
    /Relationship widget\.__proto__ cannot be a generated object key/
  );
});
