import { isArrayOf, isOneOf, isRecord, isStringArray, isUnknownArray, stringOrUndefined } from "../typeGuards";

describe("isRecord", () => {
  it("accepts plain and prototype-less objects", () => {
    expect(isRecord({})).toBe(true);
    expect(isRecord({ a: 1 })).toBe(true);
    expect(isRecord(Object.create(null))).toBe(true);
  });

  it("accepts class instances, since it checks only that properties can be read", () => {
    expect(isRecord(new Date(0))).toBe(true);
    expect(isRecord(new Map())).toBe(true);
  });

  it.each([
    ["an empty array", []],
    ["an array of objects", [{}]],
    ["null", null],
    ["undefined", undefined],
    ["a string", "a"],
    ["a function", () => ({})],
  ])("rejects %s", (_, value) => {
    expect(isRecord(value)).toBe(false);
  });
});

describe("isArrayOf", () => {
  const isNumber = (item: unknown): item is number => typeof item === "number";

  it("accepts arrays whose every element passes the guard", () => {
    expect(isArrayOf([1, 2], isNumber)).toBe(true);
    expect(isArrayOf([], isNumber)).toBe(true);
  });

  it("rejects a failing element and a non-array", () => {
    expect(isArrayOf([1, "2"], isNumber)).toBe(false);
    expect(isArrayOf({ 0: 1, length: 1 }, isNumber)).toBe(false);
  });

  it("checks a sparse array's holes as undefined", () => {
    // eslint-disable-next-line no-sparse-arrays
    expect(isArrayOf([1, , 2], isNumber)).toBe(false);
    expect(isArrayOf(new Array(2), isNumber)).toBe(false);
    // eslint-disable-next-line no-sparse-arrays
    expect(isArrayOf([1, , 2], (item): item is number | undefined => item === undefined || isNumber(item))).toBe(true);
  });
});

describe("isOneOf", () => {
  const options = ["light", "dark"] as const;

  it("accepts listed values", () => {
    expect(isOneOf(options, "dark")).toBe(true);
  });

  it("rejects unlisted, null and non-string values", () => {
    expect(isOneOf(options, "sepia")).toBe(false);
    expect(isOneOf(options, null)).toBe(false);
    expect(isOneOf(options, 1)).toBe(false);
  });
});

describe("isStringArray", () => {
  it("accepts arrays of strings, including empty ones", () => {
    expect(isStringArray(["a", "b"])).toBe(true);
    expect(isStringArray([])).toBe(true);
  });

  it.each([
    ["not a list", "a"],
    ["a mixed list", ["a", 1]],
    ["a list with null", [null]],
    ["an array-like", { 0: "a" }],
    // eslint-disable-next-line no-sparse-arrays
    ["a sparse list", ["a", , "b"]],
    ["an empty-slot list", new Array(1)],
  ])("rejects %s", (_, value) => {
    expect(isStringArray(value)).toBe(false);
  });
});

describe("isUnknownArray", () => {
  it("accepts any array and nothing else", () => {
    expect(isUnknownArray([1, "a", null])).toBe(true);
    expect(isUnknownArray({ length: 0 })).toBe(false);
  });
});

describe("stringOrUndefined", () => {
  it("keeps strings and drops everything else", () => {
    expect(stringOrUndefined("")).toBe("");
    expect(stringOrUndefined(1)).toBeUndefined();
    expect(stringOrUndefined(null)).toBeUndefined();
  });
});
