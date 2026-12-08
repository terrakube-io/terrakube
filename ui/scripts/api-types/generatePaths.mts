#!/usr/bin/env node
// Regenerates src/domain/generated/apiPaths.ts from API_SCHEMA in the committed apiResources.ts, without the
// resource model; generate.mts already does this after writing apiResources.ts.
import { PATHS_FILE, RESOURCES_FILE } from "./lib/paths.mts";
import { writePaths } from "./lib/writePaths.mts";

await writePaths(RESOURCES_FILE, PATHS_FILE);
