import { defineConfig } from "@playwright/test";
import { tmpdir } from "node:os";
import { join } from "node:path";
import base from "./playwright.config";

export default defineConfig(base, {
  testMatch: "project-4041.spec.ts",
  timeout: 1_800_000,
  outputDir: join(tmpdir(), "tk-4041", String(process.pid)),
});
