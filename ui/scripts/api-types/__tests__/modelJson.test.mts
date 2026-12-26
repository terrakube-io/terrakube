// Tests for the JSON reader: the exported model's JSON shape in, the emitter's model out, descriptors preserved.
import { strict as assert } from "node:assert";
import { test } from "node:test";
import { readModel, type ModelJson, type TypeDescriptorJson } from "../lib/modelJson.mts";

const json = (types: ModelJson["types"]): ModelJson => ({
  formats: {},
  types,
  problems: [],
});

const widget = (extra: Partial<ModelJson["types"][number]>): ModelJson["types"][number] => ({
  name: "widget",
  root: true,
  idType: { kind: "string" },
  attributes: [],
  relationships: [],
  ...extra,
});

const readWidget = (extra: Record<string, unknown>) => readModel({ types: [{ ...widget({}), ...extra }] });

const readWidgetType = (type: unknown) => {
  const attributes = [{ name: "value", type, nullable: false, optional: false }];
  return readWidget({ attributes }).types[0]?.attributes[0]?.type;
};

test("readModel defaults and validates exporter problems without consuming the formats table", () => {
  assert.deepEqual(readModel({ types: [] }), { types: [], problems: [] });
  const problems = ["unresolved attribute"];
  assert.deepEqual(readModel({ types: [], formats: {}, problems }), { types: [], problems });
  for (const invalid of [null, "error", ["error", 1], Array<unknown>(1)]) {
    assert.throws(() => readModel({ types: [], problems: invalid }), /Unsupported problems:/);
  }
});

test("readModel checks each container and name before using it", () => {
  assert.throws(() => readModel(null), /Unsupported model:/);
  assert.throws(() => readModel({ types: {} }), /Unsupported types:/);
  assert.throws(() => readModel({ types: Array<unknown>(1) }), /Unsupported types\[0\]:/);
  assert.throws(() => readModel({ types: [{ name: 1 }] }), /Unsupported types\[0\]\.name:/);
  for (const key of ["attributes", "relationships"]) {
    const read = (value: unknown) => readWidget({ [key]: value });
    assert.throws(() => read(null), { message: `Unsupported widget.${key}: null` });
    assert.throws(() => read([[]]), { message: `Unsupported widget.${key}[0]: []` });
    assert.throws(() => read([{ name: false }]), { message: `Unsupported widget.${key}[0].name: false` });
  }
});

test("readModel requires boolean flags and a string target when present", () => {
  const attribute = { name: "value", nullable: true, optional: false, type: { kind: "string" } };
  const relationship = { name: "owner", many: false, required: true };
  for (const value of [undefined, null, 0, "false"]) {
    assert.throws(() => readWidget({ root: value }), /Unsupported widget\.root:/);
    for (const key of ["nullable", "optional"]) {
      const attributes = [{ ...attribute, [key]: value }];
      assert.throws(() => readWidget({ attributes }), {
        message: `Unsupported widget.value.${key}: ${JSON.stringify(value)}`,
      });
    }

    for (const key of ["many", "required"]) {
      const relationships = [{ ...relationship, [key]: value }];
      assert.throws(() => readWidget({ relationships }), {
        message: `Unsupported widget.owner.${key}: ${JSON.stringify(value)}`,
      });
    }
  }

  const relationships = [{ ...relationship, target: null }];
  assert.throws(() => readWidget({ relationships }), /Unsupported widget\.owner\.target:/);
});

test("readModel rejects duplicate resource names and shared field names within a resource", () => {
  const attribute = { name: "value", nullable: true, optional: false, type: { kind: "string" } };
  const relationship = { name: "value", many: false, required: true };
  assert.throws(() => readModel(json([widget({}), widget({})])), /Duplicate Type "widget"/);
  assert.throws(() => readWidget({ attributes: [attribute, attribute] }), /Duplicate Attribute widget\.value/);
  assert.throws(
    () => readWidget({ relationships: [relationship, relationship] }),
    /Duplicate Relationship widget\.value/
  );
  assert.throws(
    () => readWidget({ attributes: [attribute], relationships: [relationship] }),
    /Duplicate Relationship widget\.value/
  );
  assert.throws(
    () => readWidget({ relationships: [{ ...relationship, name: "id" }] }),
    /Relationship widget\.id conflicts with the generated id key/
  );
});

test("readModel preserves scalar descriptors and datetime formats", () => {
  const types: TypeDescriptorJson[] = [
    { kind: "string" },
    { kind: "number" },
    { kind: "number", format: "decimal" },
    { kind: "boolean" },
    { kind: "unknown" },
    { kind: "datetime", format: "rfc3339-seconds-utc" },
  ];

  for (const type of types) {
    assert.deepEqual(readWidgetType(type), type);
  }
});

test("readModel preserves named, unnamed and empty enums, including inside arrays and maps", () => {
  const enums: TypeDescriptorJson[] = [
    { kind: "enum", name: "Category", values: ["TERRAFORM", "ENV"] },
    { kind: "enum", values: ["pending", "in-progress"] },
    { kind: "enum", values: [] },
  ];

  for (const type of enums) {
    assert.deepEqual(readWidgetType(type), type);
    const nested = { kind: "map", values: { kind: "array", items: type } };
    assert.deepEqual(readWidgetType(nested), nested);
  }
});

test("readModel names an unsupported kind and its nested path", () => {
  const type = { kind: "array", items: { kind: "map", values: { kind: "tuple" } } };
  assert.throws(
    () => readWidgetType(type),
    /unsupported type descriptor kind: tuple at widget\.value\.type\.items\.values/
  );
});

test("readModel rejects missing nested descriptors with their path", () => {
  assert.throws(() => readWidgetType({ kind: "map" }), /Unsupported widget\.value\.type\.values: undefined/);
  assert.throws(() => readWidgetType({ kind: "array", items: null }), /Unsupported widget\.value\.type\.items: null/);
});

test("readModel requires a string datetime format", () => {
  for (const format of [undefined, null, 123]) {
    const type = { kind: "array", items: { kind: "datetime", format } };
    assert.throws(() => readWidgetType(type), {
      message: `Unsupported widget.value.type.items.format: ${JSON.stringify(format)}`,
    });
  }
});

test("readModel rejects malformed enum names and values at the nested path", () => {
  for (const name of [null, 1, "", "Bad-Name", "class", "await", "yield"]) {
    const type = { kind: "map", values: { kind: "enum", name, values: ["ON"] } };
    assert.throws(() => readWidgetType(type), {
      message: `Unsupported widget.value.type.values.name: ${JSON.stringify(name)}`,
    });
  }

  for (const values of [undefined, null, "ON", {}]) {
    assert.throws(() => readWidgetType({ kind: "enum", values }), {
      message: `Unsupported widget.value.type.values: ${JSON.stringify(values)}`,
    });
  }

  for (const value of [null, 1, "ON"]) {
    const type = { kind: "array", items: { kind: "enum", name: "Status", values: ["ON", value] } };
    assert.throws(() => readWidgetType(type), {
      message: `Unsupported widget.value.type.items.values[1]: ${JSON.stringify(value)}`,
    });
  }
});

test("readModel rejects reserved TypeScript aliases even for nested named enums", () => {
  const reserved = [
    "any",
    "unknown",
    "never",
    "number",
    "bigint",
    "boolean",
    "string",
    "symbol",
    "void",
    "object",
    "undefined",
  ];

  for (const name of reserved) {
    const type = { kind: "array", items: { kind: "enum", name, values: ["ON"] } };
    assert.throws(() => readWidgetType(type), {
      message: `Unsupported widget.value.type.items.name: "${name}"`,
    });
  }
});

test("readModel accepts __proto__ once as an unnamed enum value", () => {
  const type = { kind: "enum", values: ["ON", "__proto__"] };
  assert.deepEqual(readWidgetType(type), type);
  assert.throws(() => readWidgetType({ ...type, values: ["__proto__", "__proto__"] }), {
    message: 'Unsupported widget.value.type.values[1]: "__proto__"',
  });
});

test("readModel refuses __proto__ as an enum name or member key", () => {
  assert.throws(
    () => readWidgetType({ kind: "enum", name: "__proto__", values: [] }),
    /widget\.value\.type\.name "__proto__" cannot be a generated object key/
  );
  assert.throws(
    () => readWidgetType({ kind: "enum", name: "Status", values: ["ON", "__proto__"] }),
    /widget\.value\.type\.values\[1\] "__proto__" cannot be a generated object key/
  );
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
  assert.deepEqual(zebra?.attributes[0]?.type, { kind: "string", format: "uuid" });
  assert.deepEqual(zebra?.attributes[1]?.type, { kind: "number", format: "int64" });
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
  assert.deepEqual(model.types[1]?.attributes[0]?.type, { kind: "datetime", format: "rfc3339-seconds-utc" });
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
    assert.throws(() => readWidget({ idType }), { message: `Unsupported widget.idType: ${JSON.stringify(idType)}` });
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
    assert.throws(() => readWidget({ attributes }), {
      message: `Unsupported widget.count.type: ${JSON.stringify(type)}`,
    });
  }
});

test("readModel rejects incompatible scalar formats inside arrays and maps with the nested path", () => {
  const scalar = { kind: "number", format: "uuid" };
  const type = { kind: "array", items: { kind: "map", values: scalar } };
  const attributes = [{ name: "counts", type, nullable: false, optional: false }];
  assert.throws(() => readWidget({ attributes }), {
    message: `Unsupported widget.counts.type.items.values: ${JSON.stringify(scalar)}`,
  });
});

test("readModel preserves nested scalar formats", () => {
  const type: TypeDescriptorJson = {
    kind: "map",
    values: { kind: "array", items: { kind: "string", format: "uuid" } },
  };

  assert.deepEqual(readWidgetType(type), type);
});

test("readModel rejects nonboolean computed flags and names the field", () => {
  for (const computed of ["false", 0, null]) {
    const attributes = [{ name: "count", type: { kind: "number" }, nullable: false, optional: false, computed }];
    assert.throws(() => readWidget({ attributes }), {
      message: `Unsupported widget.count.computed: ${JSON.stringify(computed)}`,
    });
  }
});

test("readModel rejects an attribute that conflicts with the generated id key", () => {
  const attributes: ModelJson["types"][number]["attributes"] = [
    { name: "id", type: { kind: "string" }, nullable: false, optional: false },
  ];
  assert.throws(
    () => readModel(json([widget({ attributes })])),
    /Attribute widget\.id conflicts with the generated id key/
  );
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
