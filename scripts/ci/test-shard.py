#!/usr/bin/env python3
"""Print a Surefire includes file for one shard of a module's test classes.

Usage: test-shard.py <module> <shard> <shards>   (shard is 1-based)

CI runs the shards as parallel jobs with -Dsurefire.includesFile=<this output>. Classes are
matched with Surefire's default includes and dealt round-robin in path order, so every class
lands in exactly one shard and the split only changes when classes are added or removed.
"""
import pathlib
import re
import sys

# Surefire's default <includes>: **/Test*.java, **/*Test.java, **/*Tests.java, **/*TestCase.java
DEFAULT_INCLUDES = re.compile(r"^(Test.*|.*Test|.*Tests|.*TestCase)\.java$")


def test_classes(module: str) -> list[str]:
    root = pathlib.Path(module, "src", "test", "java")
    if not root.is_dir():
        sys.exit(f"no test sources under {root}")
    return sorted(
        path.relative_to(root).as_posix()
        for path in root.rglob("*.java")
        if DEFAULT_INCLUDES.match(path.name)
    )


def main() -> None:
    if len(sys.argv) != 4:
        sys.exit(__doc__)
    module, shard, shards = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
    if not 1 <= shard <= shards:
        sys.exit(f"shard must be between 1 and {shards}")
    classes = test_classes(module)
    selected = classes[shard - 1::shards]
    if not selected:
        sys.exit(f"shard {shard}/{shards} of {module} has no test classes")
    print("\n".join(selected))
    print(f"{module} shard {shard}/{shards}: {len(selected)} of {len(classes)} test classes", file=sys.stderr)


if __name__ == "__main__":
    main()
