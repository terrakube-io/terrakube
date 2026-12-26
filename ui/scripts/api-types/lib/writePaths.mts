// Writes apiPaths.ts from the same exported resource model as apiResources.ts.
import { writeFileSync } from "node:fs";
import { dirname } from "node:path";
import * as prettier from "prettier";
import { generatePaths, type PathsImports, type SchemaRelationship, type SchemaType } from "./emitPaths.mts";
import type { ResourceModel } from "./resourceModel.mts";
import { API_DIR, importSpecifier, PATHS_FILE } from "./paths.mts";

/** Projects the exported model onto just the roots and relationships needed by the paths emitter. */
export const pathsSchema = (model: ResourceModel): Readonly<Record<string, SchemaType>> =>
  Object.fromEntries<SchemaType>(
    model.types.map(({ name, root, relationships }) => [
      name,
      {
        root,
        relationships: Object.fromEntries<SchemaRelationship>(
          relationships.map(({ name, target, many, required }) => [name, { type: target ?? "string", many, required }])
        ),
      },
    ])
  );

/** apiPaths.ts for `schema`, formatted as the committed file is; `imports` defaults to the committed file's. */
export const renderPaths = async (
  schema: Readonly<Record<string, SchemaType>>,
  imports?: PathsImports
): Promise<string> => {
  // Formatting resolves against the committed path, so writing elsewhere cannot silently drop the repo's Prettier config.
  const options = (await prettier.resolveConfig(PATHS_FILE)) ?? {};
  return prettier.format(generatePaths(schema, imports), { ...options, filepath: PATHS_FILE });
};

/** Renders `out` from the exported model, importing the query layer relative to `out`. */
export const writePaths = async (model: ResourceModel, out: string): Promise<void> => {
  const imports = { api: importSpecifier(dirname(out), API_DIR) };
  writeFileSync(out, await renderPaths(pathsSchema(model), imports));
  console.error(`wrote ${out}`);
};
