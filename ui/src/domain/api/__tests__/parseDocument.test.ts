import { parseApiDocument } from "../parseDocument";

describe("parseApiDocument", () => {
  it.each([
    ["a single resource", { data: { id: "p1", type: "provider", attributes: { name: "x" } } }],
    ["a list with included", { data: [{ id: "p1", type: "provider" }], included: [{ id: "v1", type: "version" }] }],
    ["null data", { data: null }],
    ["a primary resource without its type, which the read already knows", { data: { id: "p1" } }],
    [
      "relationship linkage",
      {
        data: {
          id: "p1",
          type: "provider",
          relationships: { version: { data: [{ type: "version", id: "v1" }] }, owner: { data: null }, team: {} },
        },
      },
    ],
  ])("accepts %s", (_, body) => {
    expect(parseApiDocument(body)).toBe(body);
  });

  it.each([
    ["a string body", "<html></html>"],
    ["missing data", {}],
    ["a resource without an id", { data: { type: "provider" } }],
    ["non-object attributes", { data: { id: "p1", type: "provider", attributes: "x" } }],
    ["linkage without ids", { data: { id: "p1", type: "provider", relationships: { version: { data: [{}] } } } }],
    ["a non-array included", { data: null, included: {} }],
    ["an included resource without the type it is looked up by", { data: null, included: [{ id: "v1" }] }],
    ["a non-string type", { data: { id: "p1", type: 7 } }],
    ["a non-string linkage type", { data: { id: "p1", relationships: { version: { data: { id: "v1", type: 7 } } } } }],
    ["a JSON:API error body", { errors: [] }],
    ["array attributes", { data: { id: "p1", attributes: [] } }],
    ["array relationships", { data: { id: "p1", relationships: [{ data: null }] } }],
    ["an array as a linkage identifier", { data: { id: "p1", relationships: { r: { data: [[]] } } } }],
    // eslint-disable-next-line no-sparse-arrays
    ["a sparse data list", { data: [, { id: "p1" }] }],
    // eslint-disable-next-line no-sparse-arrays
    ["a sparse included list", { data: null, included: [, { id: "v1", type: "version" }] }],
    // eslint-disable-next-line no-sparse-arrays
    ["sparse linkage", { data: { id: "p1", relationships: { r: { data: [, { id: "v1" }] } } } }],
  ])("rejects %s", (_, body) => {
    expect(() => parseApiDocument(body)).toThrow("Expected a JSON:API document");
  });
});
