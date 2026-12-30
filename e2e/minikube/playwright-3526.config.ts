import { defineConfig } from "@playwright/test";
import { tmpdir } from "node:os";
import { join } from "node:path";
import base from "./playwright.config";

export default defineConfig(base, {
  testMatch: "pull-agent-cross-namespace.spec.ts",
  timeout: 1_800_000,
  outputDir: join(tmpdir(), "tk-pull-3526", String(process.pid)),
});
