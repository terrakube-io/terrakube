// Tests for the import-specifier helper, on POSIX and (via path.win32) Windows paths.
import { strict as assert } from "node:assert";
import { posix, win32 } from "node:path";
import { test } from "node:test";
import { importSpecifier } from "../lib/paths.mts";

test("a sibling directory climbs with POSIX separators", () => {
  assert.equal(importSpecifier("/repo/ui/src/domain/generated", "/repo/ui/src/domain/api", posix), "../api");
  assert.equal(
    importSpecifier("C:\\repo\\ui\\src\\domain\\generated", "C:\\repo\\ui\\src\\domain\\api", win32),
    "../api"
  );
});

test("a file in the same directory gets ./ and loses .ts", () => {
  assert.equal(importSpecifier("/repo/gen", "/repo/gen/apiResources.ts", posix), "./apiResources");
  assert.equal(importSpecifier("C:\\repo\\gen", "C:\\repo\\gen\\apiResources.ts", win32), "./apiResources");
});

test("the parent directory itself is ..", () => {
  assert.equal(importSpecifier("/repo/gen", "/repo", posix), "..");
  assert.equal(importSpecifier("C:\\repo\\gen", "C:\\repo", win32), "..");
});

test("a first segment starting with dots that does not climb still gets ./", () => {
  assert.equal(importSpecifier("/home/me", "/home/me/.treehouse/ui/api", posix), "./.treehouse/ui/api");
  assert.equal(importSpecifier("C:\\Users\\me", "C:\\Users\\me\\.treehouse\\ui\\api", win32), "./.treehouse/ui/api");
  assert.equal(importSpecifier("/home/me", "/home/me/..cache/api", posix), "./..cache/api");
});

test("a target on another Windows drive has no relative specifier", () => {
  assert.throws(
    () => importSpecifier("C:\\repo\\gen", "D:\\repo\\api", win32),
    /No relative import from C:\\repo\\gen/
  );
});
