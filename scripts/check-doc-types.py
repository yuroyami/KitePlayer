#!/usr/bin/env python3
"""Compares the class listings of docs/ and the README with data-class-allowlist.txt (#1291).

A type that is no data class has no `componentN` functions, so a guide that shows it as one shows calls that
do not compile. A listing says `public data class` exactly for the names on the list.

    python3 scripts/check-doc-types.py
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
CLASS = re.compile(r"^\s*public (data )?class (\w+)")


def problems(text, name, data_classes, top_level):
    found = []
    listing = False
    for line_number, line in enumerate(text.splitlines(), 1):
        if line.startswith("```"):
            listing = not listing and line.strip() == "```kotlin"
            continue
        shown = CLASS.match(line) if listing else None
        if not shown:
            continue
        is_data = bool(shown.group(1))
        if is_data and shown.group(2) not in data_classes:
            found.append(f"{name}:{line_number}: {shown.group(2)} is no data class; write `public class`")
        # Several nested classes can share a name, such as Failed, so only a name of the top level counts here.
        elif not is_data and shown.group(2) in top_level:
            found.append(f"{name}:{line_number}: {shown.group(2)} is a data class; write `public data class`")
    return found


def main():
    lines = (line.strip() for line in (ROOT / "data-class-allowlist.txt").read_text().splitlines())
    listed = [line.split(".") for line in lines if line and not line.startswith("#")]
    data_classes = {path[-1] for path in listed}
    top_level = {path[-1] for path in listed if path[-2][0].islower()}
    found = []
    for path in [ROOT / "README.md", *sorted((ROOT / "docs").glob("*.md"))]:
        found += problems(path.read_text(), path.relative_to(ROOT), data_classes, top_level)
    for problem in found:
        print(problem, file=sys.stderr)
    if not found:
        print("the class listings of the guides agree with data-class-allowlist.txt")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
