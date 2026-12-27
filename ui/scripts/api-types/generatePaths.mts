#!/usr/bin/env node
// Regenerates only apiPaths.ts from the committed resource model.
import { readFileSync } from "node:fs";
import { readModel } from "./lib/modelJson.mts";
import { MODEL_FILE, PATHS_FILE } from "./lib/paths.mts";
import { writePaths } from "./lib/writePaths.mts";

const model = readModel(JSON.parse(readFileSync(MODEL_FILE, "utf8")));
await writePaths(model, PATHS_FILE);
