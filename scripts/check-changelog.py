#!/usr/bin/env python3
"""Fails when one section of CHANGELOG.md is missing or contradicts itself (#1261).

Each change adds an entry to the Unreleased section, so a later entry can make an earlier one untrue. Two
facts have one value in a release, and the section names each of them once at most: the protocol of the
web worker and the version of KiteFFmpeg.

    python3 scripts/check-changelog.py           # the Unreleased section
    python3 scripts/check-changelog.py 0.5.0     # the section of that version, which must exist
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]

# What a section says once at most, and how an entry says it.
ONCE = {
    "the protocol of the web worker": r"protocol is now",
    "the version of KiteFFmpeg": r"builds on KiteFFmpeg",
}


def problems(changelog, name):
    section = re.search(r"^## \[" + re.escape(name) + r"\].*?(?=^## \[|\Z)", changelog, re.M | re.S)
    if not section:
        return [f"CHANGELOG.md has no '## [{name}]' section"]
    # An entry can break a line anywhere.
    text = re.sub(r"\s+", " ", section.group(0))
    found = {what: len(re.findall(pattern, text, re.I)) for what, pattern in ONCE.items()}
    return [f"the [{name}] section names {what} {count} times; keep the entry that is true for the release"
            for what, count in found.items() if count > 1]


def main():
    name = sys.argv[1] if len(sys.argv) > 1 else "Unreleased"
    found = problems((ROOT / "CHANGELOG.md").read_text(), name)
    for problem in found:
        print(f"check-changelog.py: {problem}", file=sys.stderr)
    if not found:
        print(f"the [{name}] section of CHANGELOG.md names each fact once")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
