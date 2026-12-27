// Tests for the model-driven emitter: a hand-built ResourceModel in, prettier-free source out.
import { strict as assert } from "node:assert";
import { test } from "node:test";
import { emitResources } from "../lib/emitResources.mts";
import type { AttributeModel, RelationshipModel, ResourceModel, TypeModel } from "../lib/resourceModel.mts";

const attr = (name: string, extra: Partial<AttributeModel> = {}): AttributeModel => ({
  name,
  type: { kind: "string" },
  nullable: true,
  optional: false,
  ...extra,
});

const enumAttr = (field: string, name: string, values: string[]) =>
  attr(field, { type: { kind: "enum", name, values } });

const rel = (name: string, extra: Partial<RelationshipModel> = {}): RelationshipModel => ({
  name,
  many: true,
  required: false,
  ...extra,
});

const type = (name: string, extra: Partial<TypeModel> = {}): TypeModel => ({
  name,
  root: true,
  idType: "string",
  attributes: [],
  relationships: [],
  ...extra,
});

const model = (types: TypeModel[]): ResourceModel => ({ types });

test("binds the identifier and persisted scalars with only their enabled flags", () => {
  const attributes = [
    attr("name"),
    attr("size", { type: { kind: "number" }, nullable: false, optional: false }),
    attr("active", { type: { kind: "boolean" }, nullable: false, optional: true }),
    attr("created", { type: { kind: "datetime", format: "seconds-utc" }, optional: false }),
  ];
  const source = emitResources(model([type("widget", { idType: "uuid", attributes })]), []);
  assert.match(source, /export const API_SCHEMA = literal\(\{/);
  assert.match(source, /bind: <T,>\(f: FieldBuilder<T>\) => \(\{/);
  assert.match(source, /id: f\("id", "uuid"\),/);
  assert.match(source, /name: f\("name", "string", "nullable"\),/);
  assert.match(source, /size: f\("size", "number"\),/);
  assert.match(source, /active: \["boolean", "optional"\],/);
  assert.doesNotMatch(source, /f\("active"/);
  assert.match(source, /created: f\("created", \{ datetime: "seconds-utc" \}, "nullable"\),/);
  assert.match(source, /selectOnly: \{\s*active:/);
  assert.ok(source.includes('"widget": ResourceAttributes<(typeof API_FIELDS)["widget"]>;'));
});

test("keeps computed, collection and unknown domains in selectOnly without binding paths", () => {
  const attributes = [
    attr("duration", { type: { kind: "number", format: "int64" }, computed: true }),
    attr("ids", { type: { kind: "array", items: { kind: "string", format: "uuid" } } }),
    attr("costs", { type: { kind: "map", values: { kind: "number", format: "decimal" } } }),
    attr("payload", { type: { kind: "unknown" }, nullable: false, optional: false }),
  ];
  const source = emitResources(model([type("widget", { attributes })]), []);
  assert.doesNotMatch(source, /f\("(?:duration|ids|costs|payload)"/);
  assert.match(source, /selectOnly: \{\s*duration: \["int64", "nullable", "computed"\],/);
  assert.match(source, /ids: \[\{ array: "uuid" \}, "nullable"\],/);
  assert.match(source, /costs: \[\{ map: "decimal" \}, "nullable"\],/);
  assert.match(source, /payload: \["unknown"\],/);
});

test("exports a named enum once and references it in scalar and nested domains", () => {
  const status = enumAttr("status", "WidgetStatus", ["pending", "failed"]);
  const history = attr("history", { type: { kind: "map", values: { kind: "array", items: status.type } } });
  const source = emitResources(
    model([type("widget", { attributes: [status] }), type("gadget", { attributes: [history] })]),
    []
  );
  assert.equal(source.split("export const WidgetStatus").length, 2);
  assert.match(source, /export const WidgetStatus = literal\(\{/);
  assert.match(source, /  pending: "pending",/);
  assert.match(source, /export type WidgetStatus = \(typeof WidgetStatus\)\[keyof typeof WidgetStatus\];/);
  assert.match(source, /status: f\("status", \{ enum: WidgetStatus \}, "nullable"\),/);
  assert.match(source, /history: \[\{ map: \{ array: \{ enum: WidgetStatus \} \} \}, "nullable"\],/);
});

test("an unnamed enum keeps its inline values", () => {
  const status = attr("status", { type: { kind: "enum", values: ["in-progress", "done"] } });
  const source = emitResources(model([type("widget", { attributes: [status] })]), []);
  assert.match(source, /status: f\("status", \{ enum: \["in-progress",\s*"done"\] \}, "nullable"\),/);
});

test("one enum name with different values throws", () => {
  assert.throws(
    () =>
      emitResources(
        model([
          type("widget", { attributes: [enumAttr("status", "Status", ["pending", "failed"])] }),
          type("gadget", { attributes: [enumAttr("state", "Status", ["on", "off"])] }),
        ]),
        []
      ),
    /enum Status has different values on widget\.status/
  );
});

test("an enum name that is not an identifier throws", () => {
  const status = enumAttr("status", "Widget-Status", ["a"]);
  assert.throws(
    () => emitResources(model([type("widget", { attributes: [status] })]), []),
    /enum name is not a TypeScript identifier: "Widget-Status"/
  );
});

test("an enum cannot shadow generated exports, imports or local bindings", () => {
  for (const name of [
    "API_SCHEMA",
    "API_FIELDS",
    "ApiAttributes",
    "ApiTypeName",
    "FieldBuilder",
    "ResourceAttributes",
    "literal",
    "f",
  ]) {
    const status = enumAttr("status", name, ["ON"]);
    assert.throws(() => emitResources(model([type("widget", { attributes: [status] })]), []), {
      message: `enum name conflicts with generated export: ${name}`,
    });
  }
});

test("quotes attribute and relationship names that are not identifiers", () => {
  const source = emitResources(
    model([type("widget", { attributes: [attr("display-name")], relationships: [rel("owned-by")] })]),
    []
  );
  assert.match(source, /"display-name": f\("display-name", "string", "nullable"\),/);
  assert.match(source, /"owned-by": \{ type:/);
});

test("sorts types and enums by code unit, not locale", () => {
  const source = emitResources(
    model([
      type("alpha", { attributes: [enumAttr("kind", "alphaKind", ["a"])] }),
      type("Zulu", { attributes: [enumAttr("kind", "ZuluKind", ["z"])] }),
    ]),
    []
  );
  assert.match(source, /"Zulu": \{.*"alpha": \{/s);
  assert.match(source, /export const ZuluKind.*export const alphaKind/s);
});

test("API_SCHEMA carries root and relationship facts", () => {
  const source = emitResources(
    model([
      type("part", {
        root: false,
        relationships: [rel("owner", { target: "widget", many: false, required: true })],
      }),
    ]),
    []
  );
  assert.match(source, /    root: false,/);
  assert.match(source, /      owner: \{ type: "widget", many: false, required: true \},/);
});

test("a relationship without a target is typed string", () => {
  const source = emitResources(model([type("part", { relationships: [rel("owner")] })]), []);
  assert.match(source, /type: "string"/);
});

test("header lines lead the file", () => {
  const source = emitResources(model([type("widget")]), ["// a", "// b"]);
  assert.equal(source.startsWith("// a\n// b\n\n"), true);
});
