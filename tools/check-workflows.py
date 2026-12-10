#!/usr/bin/env python3
"""Parse every workflow file, so a broken one cannot reach CI.

A workflow with a YAML error does not fail with a message: GitHub reports "this run
likely failed because of a workflow file issue" and runs nothing at all, which reads
exactly like a broken branch. Cheap to check, expensive to debug.
"""
import sys
from pathlib import Path

try:
    import yaml
except ImportError:
    print("check-workflows: pyyaml not installed, skipping")
    sys.exit(0)

root = Path(__file__).resolve().parent.parent
bad = 0
for path in sorted((root / ".github" / "workflows").glob("*.yml")) + \
        sorted((root / ".github" / "workflows").glob("*.yaml")):
    try:
        data = yaml.safe_load(path.read_text(encoding="utf-8"))
    except Exception as error:
        print(f"FAIL {path.relative_to(root)}: {error}")
        bad += 1
        continue
    if not isinstance(data, dict) or "jobs" not in data:
        print(f"FAIL {path.relative_to(root)}: no jobs")
        bad += 1
        continue
    # Every job must have steps, and every step a name - an unnamed step is invisible
    # in the log, which is how a silently skipped check goes unnoticed.
    for job, spec in data["jobs"].items():
        steps = spec.get("steps") or []
        if not steps:
            print(f"FAIL {path.relative_to(root)}: job {job} has no steps")
            bad += 1
        for index, step in enumerate(steps):
            if "name" not in step:
                print(f"FAIL {path.relative_to(root)}: {job} step {index} is unnamed")
                bad += 1

if bad:
    print(f"WORKFLOWS FAILED — {bad} problem(s)")
    sys.exit(1)
print(f"WORKFLOWS OK — {len(list((root / '.github' / 'workflows').glob('*.y*ml')))} files parse")
