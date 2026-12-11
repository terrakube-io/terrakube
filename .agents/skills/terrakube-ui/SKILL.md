---
name: terrakube-ui
description: Guidelines, commands, and conventions for building, testing, linting, and formatting the Terrakube UI application (`ui`).
---

# Terrakube UI Guide (`ui`)

The Terrakube UI is a single-page application built with React, TypeScript, Vite, Ant Design, and Jest, located in `ui`.

---

## 1. Directory & Stack Overview

- **Location**: `ui`
- **Package Manager**: `yarn` (`yarn@4.15.0`, Node 24)
- **Stack**: React 19, TypeScript, Ant Design 6, `react-router-dom` 7
- **Build Tool**: Vite (`vite build`)
- **Testing**: Jest + `@testing-library/react`
- **Linting & Formatting**: ESLint (flat config `eslint.config.js`) + Prettier

Key module paths:
- `src/modules/`: Domain-driven module packages (`api`, `apiDocs`, `organizations`, `permissions`, `projects`, `token`, `user`, `utils`, `workspaces`)
- `src/domain/`: Core and legacy feature views (`Home`, `Jobs`, `Login`, `Modules`, `Notifications`, `Organizations`, `Providers`, `Settings`, `Workspaces`) — `Home/App.tsx` configures `createBrowserRouter` with lazy-loaded `@/modules/*` pages and workspace settings sub-routes
- `src/components/`: Shared UI components (`display`, `feedback`, `forms`, `layout`, `modals`, `navigation`, `settings`)
- `src/hooks/`: Custom hooks (including SSE/streaming hooks like `useEventStream` and `useStructuredOutputStream`)
- `src/config/`, `src/context/`, `src/types/`: App configuration, auth/OIDC context, and shared TypeScript types
- `src/domain/generated/`: Generated files, never hand-edited — `resource-model.json` (written by the API's `ResourceModelExportTest`), `apiResources.ts` (rendered from it; see section 5) and `apiPaths.ts` (rendered from `apiResources.ts`)
- `scripts/api-types/`: The `apiResources.ts` and `apiPaths.ts` generators and their tests, run directly by Node (`.mts`, type stripping), not by Vite or Jest

---

## 2. Linting and Code Formatting

CI lints, format-checks, and type-checks all of `src` on every UI pull request. ESLint includes `prettier/prettier` rules, so formatting violations cause ESLint check failures.

- **Check Linting**: `yarn lint:check`
- **Auto-Fix Linting & Formatting**: `yarn lint`
- **Check Prettier**: `yarn format:check`
- **Auto-Fix Prettier**: `yarn format`
- **Type-Check** (app, tests, and the Node scripts): `yarn typecheck`
- **Everything CI runs** (lint, format, typecheck, tests, generated API types): `yarn check`

### Common Lint Gotchas
- **Unused imports & variables**: Any unused import (e.g. `fireEvent` from `@testing-library/react`) triggers `@typescript-eslint/no-unused-vars` and blocks CI.
- **Prettier line wrapping & trailing commas**: Prettier formatting is enforced directly inside ESLint; running `yarn lint` automatically formats code to match configured rules.

---

## 3. Running Tests

The test suite runs with Jest. By default in local environments, `yarn test` runs in interactive watch mode.

- **Automated / CI Test Run (Non-Interactive)**:
  ```bash
  yarn test --watchAll=false
  ```
  *(Alternatively: `CI=true yarn test`)*
- **Run Specific Test File**:
  ```bash
  yarn test src/modules/workspaces/components/__tests__/WorkspaceCard.test.tsx --watchAll=false
  ```
- **Update Snapshots**:
  ```bash
  yarn test -u --watchAll=false
  ```

---

## 4. Building the UI

- **Production Build**:
  ```bash
  yarn build
  ```
  Generates production assets in `ui/build`.
- **Bundle Analysis**:
  ```bash
  yarn build:analyze
  ```
- **Local Dev Server**:
  ```bash
  yarn start
  ```
- **Preview Production Build**:
  ```bash
  yarn serve
  ```

---

## 5. Generated API Types

`src/domain/generated/apiResources.ts` describes every JSON:API resource the API serves (attributes with their types and nullability, relationships, enums). It is rendered from `src/domain/generated/resource-model.json`, which the API exports; see the `terrakube-elide-api` skill for regenerating the JSON after an entity or migration change.

- **Regenerate** after the JSON changes: `yarn api-types:generate` (writes `apiResources.ts` and `apiPaths.ts`), then commit all three files.
- **Check** (CI and `yarn check` run it): `yarn api-types:test` runs `scripts/api-types/__tests__/*.test.mts` under `node --test`. It fails if the committed `apiResources.ts` and `apiPaths.ts` are not an exact render of the committed JSON, so never hand-edit the generated files.
- **Scripts under `scripts/api-types/`** are type-checked by `yarn typecheck` (`tsconfig.node.json`). Node only strips types, so the config enforces `erasableSyntaxOnly`: no enums, namespaces or parameter properties in `.mts` files.

---

## 6. Pre-Commit / Pre-PR Checklist

Before pushing frontend changes to Git:
1. `yarn lint` (auto-fix lint and formatting)
2. `yarn check` (lint, format, typecheck, tests and generated API types must pass)
3. `yarn build` (verify bundle builds cleanly without TypeScript or bundler errors)
