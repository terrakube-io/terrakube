#!/usr/bin/env python3
"""Pick the backend test jobs a change needs and write them to $GITHUB_OUTPUT.

Usage: backend-test-plan.py all             every job (pushes to main, where Sonar needs full coverage)
       backend-test-plan.py <base> <head>   the jobs for the files changed between two commits

Outputs `matrix` (the test job's matrix) and `run` ("true" when there is at least one job). Without
$GITHUB_OUTPUT they are printed instead.

Files nothing in the backend build reads skip every job; api/ runs only the api shards, executor/
and registry/ only the job for the other modules. Anything else (common/, the poms, scripts/ci/,
this workflow, files not listed here) runs everything, so an unknown path errs towards testing.
"""
import json
import os
import re
import subprocess
import sys

API_SHARDS = 4

# Paths the backend build never reads. The single-domain route table check reads docs/,
# docker-compose/ and ui/, but it runs in the plan job on every change.
IGNORED = re.compile(
    r"^(ui/|docs/|e2e/|docker-compose/|telemetry-compose/|\.github/(?!workflows/pull_request\.yml$))"
    r"|\.md$|^LICENSE$"
)
# Files outside api/ that the api tests read: ResourceModelExportTest compares the API's resource
# model with the committed copy the UI generates its types from.
API_INPUTS = {"ui/src/domain/generated/resource-model.json"}
MODULES = re.compile(r"^(executor|registry)/")


def jobs(api: bool, modules: bool) -> list[dict]:
    selected = []
    if api:
        selected += [
            {"name": f"api {i}/{API_SHARDS}", "shard": i, "shards": API_SHARDS, "cache": "api"}
            for i in range(1, API_SHARDS + 1)
        ]
    if modules:
        selected.append({"name": "common, registry, executor", "shard": 0, "shards": 0, "cache": "modules"})
    return selected


def plan(files: list[str]) -> list[dict]:
    api = modules = False
    for f in files:
        if f in API_INPUTS:
            api = True
        elif IGNORED.search(f):
            continue
        elif f.startswith("api/"):
            api = True
        elif MODULES.search(f):
            modules = True
        else:
            return jobs(True, True)
    return jobs(api, modules)


def changed_files(base: str, head: str) -> list[str]:
    out = subprocess.run(
        ["git", "diff", "--name-only", base, head], check=True, capture_output=True, text=True
    ).stdout
    return [line for line in out.splitlines() if line]


def main() -> None:
    args = sys.argv[1:]
    if args == ["all"]:
        selected = jobs(True, True)
    elif len(args) == 2:
        files = changed_files(*args)
        print(f"{len(files)} changed files", file=sys.stderr)
        selected = plan(files)
    else:
        sys.exit(__doc__)

    print("jobs: " + (", ".join(j["name"] for j in selected) or "none"), file=sys.stderr)
    lines = [f"matrix={json.dumps({'include': selected})}", f"run={'true' if selected else 'false'}"]
    output = os.environ.get("GITHUB_OUTPUT")
    if output:
        with open(output, "a") as f:
            f.write("\n".join(lines) + "\n")
    else:
        print("\n".join(lines))


if __name__ == "__main__":
    main()
