#!/usr/bin/env python3
"""Split a module's test classes into shards of similar run time.

Usage:
  test-shard.py <module> <shard> <shards>          print the Surefire includes file of one shard
  test-shard.py record <module> <reports-dir>...   refresh test-timings.json from Surefire reports

CI runs the shards as parallel jobs with -Dsurefire.includesFile=<output>. Classes are matched with
Surefire's default includes and packed into shards by their recorded run time (longest first, each
into the shard with the least time so far), so every class lands in exactly one shard. A class with
no recorded time counts as the median class.

To refresh the timings, download the reports of a recent run on main and give one directory per
shard, since the classes that started each fork are found per shard:

  gh run download <run-id> -p 'test-results-*' -D /tmp/reports
  scripts/ci/test-shard.py record api /tmp/reports/test-results-[1-9]*/api
"""
import json
import pathlib
import re
import statistics
import sys
import xml.etree.ElementTree as ET

# Surefire's default <includes>: **/Test*.java, **/*Test.java, **/*Tests.java, **/*TestCase.java
DEFAULT_INCLUDES = re.compile(r"^(Test.*|.*Test|.*Tests|.*TestCase)\.java$")
TIMINGS = pathlib.Path(__file__).with_name("test-timings.json")


def test_classes(module: str) -> list[str]:
    root = pathlib.Path(module, "src", "test", "java")
    if not root.is_dir():
        sys.exit(f"no test sources under {root}")
    return sorted(
        path.relative_to(root).as_posix()
        for path in root.rglob("*.java")
        if DEFAULT_INCLUDES.match(path.name)
    )


def class_name(path: str) -> str:
    return path.removesuffix(".java").replace("/", ".")


def load_timings() -> dict[str, dict[str, float]]:
    return json.loads(TIMINGS.read_text()) if TIMINGS.exists() else {}


def shard(module: str, index: int, shards: int) -> None:
    if not 1 <= index <= shards:
        sys.exit(f"shard must be between {1} and {shards}")
    classes = test_classes(module)
    recorded = load_timings().get(module, {})
    known = [recorded[class_name(c)] for c in classes if class_name(c) in recorded]
    default = statistics.median(known) if known else 1.0
    cost = {c: recorded.get(class_name(c), default) for c in classes}

    loads = [0.0] * shards
    selected: list[list[str]] = [[] for _ in range(shards)]
    for c in sorted(classes, key=lambda c: (-cost[c], c)):
        target = loads.index(min(loads))
        loads[target] += cost[c]
        selected[target].append(c)

    mine = sorted(selected[index - 1])
    if not mine:
        sys.exit(f"shard {index}/{shards} of {module} has no test classes")
    print("\n".join(mine))
    print(
        f"{module} shard {index}/{shards}: {len(mine)} of {len(classes)} test classes, "
        f"~{loads[index - 1]:.0f}s of {sum(loads):.0f}s recorded",
        file=sys.stderr,
    )


def shard_costs(reports: pathlib.Path) -> dict[str, float]:
    """Run time of each class in one shard's reports, without the start of its fork.

    Surefire counts the Spring context a class starts in the class's time but not in its test
    cases. The first class of each fork starts the JVM's shared context, which every fork pays
    wherever that class goes, so those classes (as many as there were forks) count only their
    test cases. A class that starts a context of its own keeps that cost.
    """
    suites = []
    forks = 1
    for report in reports.rglob("TEST-*.xml"):
        suite = ET.parse(report).getroot()
        cases = sum(float(c.get("time") or 0) for c in suite.iter("testcase"))
        total = float(suite.get("time") or 0)
        suites.append((total - cases, suite.get("name"), cases, total))
        for prop in suite.iter("property"):
            if prop.get("name") == "terrakube.test.forkCount":
                forks = max(forks, int(prop.get("value")))
    suites.sort(reverse=True)
    return {
        name: round(cases if rank < forks else total, 1)
        for rank, (_, name, cases, total) in enumerate(suites)
    }


def record(module: str, dirs: list[str]) -> None:
    measured: dict[str, float] = {}
    for d in dirs:
        measured.update(shard_costs(pathlib.Path(d)))
    if not measured:
        sys.exit(f"no Surefire reports under {' '.join(dirs)}")
    timings = load_timings()
    timings[module] = dict(sorted(measured.items()))
    TIMINGS.write_text(json.dumps(timings, indent=2, sort_keys=True) + "\n")
    print(f"recorded {len(measured)} {module} test classes, {sum(measured.values()):.0f}s", file=sys.stderr)


def main() -> None:
    args = sys.argv[1:]
    if len(args) >= 3 and args[0] == "record":
        record(args[1], args[2:])
    elif len(args) == 3:
        shard(args[0], int(args[1]), int(args[2]))
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main()
