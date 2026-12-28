#!/usr/bin/env python3
"""Checks that each call the tables of the migration guides name exists (#1547).

The tables of docs/from-exoplayer.md and docs/from-avplayer.md have our calls in the second column. A call there is
`Type`, `Type.member` or `function`, and it must be in one of the API dumps.

    python3 scripts/check-doc-calls.py
"""
import collections
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
GUIDES = ("docs/from-exoplayer.md", "docs/from-avplayer.md")
JVM_CLASS = re.compile(r"^public .*?\b(?:class|interface) (\S+)")
JVM_MEMBER = re.compile(r"^\tpublic .*?\b(?:fun|field) ([\w$<>-]+)")


def surface():
    """The public types with their members, and the functions outside of a type."""
    types, functions = collections.defaultdict(set), set()
    for dump in ROOT.glob("kiteplayer*/api/*/*.api"):
        owner = None
        for line in dump.read_text().splitlines():
            shown = JVM_CLASS.match(line)
            if shown:
                path = shown.group(1).rsplit("/", 1)[-1].split("$")
                owner = path[-1]
                types[owner]
                if len(path) > 1:
                    types[path[-2]].add(owner)
                file = owner.endswith("Kt") or "_" in owner
                continue
            member = JVM_MEMBER.match(line)
            if member and owner:
                # A name with a value class in its signature has a hash behind a dash.
                name = member.group(1).split("-")[0].split("$")[0]
                found = {name}
                if re.match(r"(get|is)[A-Z]", name):
                    cut = 3 if name.startswith("get") else 2
                    found.add(name[cut].lower() + name[cut + 1:])
                types[owner] |= found
                if file:
                    functions.update(found)
    # A type or a function of Apple alone is only in the klib dumps, whose names are `package/Type.member`.
    for dump in ROOT.glob("kiteplayer*/api/*.klib.api"):
        for path in re.findall(r"io\.github\.yuroyami\.kiteplayer[\w.]*/([A-Za-z][\w.]*)", dump.read_text()):
            parts = path.split(".")
            for outer, inner in zip(parts, parts[1:]):
                types[outer].add(inner)
            types[parts[0]]
            functions.add(parts[-1])
    return types, functions


def missing(name, types, functions):
    if "." in name:
        owner, member = name.split(".", 1)
        return owner not in types or member not in types[owner]
    return name not in types and name not in functions


def main():
    types, functions = surface()
    found, checked = [], 0
    for guide in GUIDES:
        for number, line in enumerate((ROOT / guide).read_text().splitlines(), 1):
            cells = line.strip().strip("|").split("|")
            if not line.startswith("| ") or len(cells) != 3 or set(cells[0].strip()) <= {"-"}:
                continue
            for name in re.findall(r"`([\w.]+)`", cells[1]):
                checked += 1
                if missing(name, types, functions):
                    found.append(f"{guide}:{number}: no API dump has {name}")
    for problem in found:
        print(problem, file=sys.stderr)
    if not checked:
        found.append("no call")
        print("the tables of the guides name no call, so the format changed", file=sys.stderr)
    if not found:
        print(f"{checked} calls in the tables of the guides exist")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
