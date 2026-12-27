// The generator's fixed locations, resolved from this file so every script and test agrees on them.
import * as path from "node:path";
import { fileURLToPath } from "node:url";

/** The UI package root (`ui/`). */
export const UI_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../..");

/** `src/domain`, home of the query layer and the generated files. */
export const DOMAIN_DIR = path.resolve(UI_ROOT, "src/domain");

/** The query layer the generated apiPaths.ts imports. */
export const API_DIR = path.resolve(DOMAIN_DIR, "api");

/** Where the generated files are committed. */
export const GENERATED_DIR = path.resolve(DOMAIN_DIR, "generated");

/** The committed generated resource types. */
export const RESOURCES_FILE = path.resolve(GENERATED_DIR, "apiResources.ts");

/** The committed generated paths, built from the same resource model as {@link RESOURCES_FILE}. */
export const PATHS_FILE = path.resolve(GENERATED_DIR, "apiPaths.ts");

/** The resource model the API's ResourceModelExportTest writes. */
export const MODEL_FILE = path.resolve(GENERATED_DIR, "resource-model.json");

/** The parts of `node:path` {@link importSpecifier} uses, so tests can pass `path.win32`. */
export type PathApi = Pick<typeof path, "relative" | "isAbsolute" | "sep">;

/**
 * The ES module specifier a file in `fromDir` uses to import `target`: POSIX separators, a `.ts` extension dropped,
 * and `./` unless it climbs. Throws when no relative path exists (`target` on another Windows drive).
 */
export const importSpecifier = (fromDir: string, target: string, pathApi: PathApi = path): string => {
  const relative = pathApi.relative(fromDir, target);
  if (pathApi.isAbsolute(relative)) {
    throw new Error(`No relative import from ${fromDir} to ${target}: they are on different roots`);
  }
  const specifier = relative.split(pathApi.sep).join("/").replace(/\.ts$/, "");
  // A segment like `.treehouse` or `..foo` starts with dots but does not climb, so it still needs `./` to stay relative.
  if (specifier === ".." || specifier.startsWith("../")) {
    return specifier;
  }
  return `./${specifier}`;
};
