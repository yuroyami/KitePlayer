#!/usr/bin/env python3
"""Compares the examples of the guides with the sample code that CI compiles (#1812).

An example of a guide that comes out of a sample has a comment in front of its code block:

    <!-- example: path/of/File.kt#name -->

and the file has the same lines between `// example: name` and `// end`. So a change of the API breaks the build of
the sample, and a change of one of the two alone fails this check.

    python3 scripts/check-doc-examples.py           compares
    python3 scripts/check-doc-examples.py --write   writes the samples' lines into the guides
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
SHOWN = re.compile(r"(<!-- example: (\S+?)#([^>]+?) -->\n```(?:kotlin|swift)\n)(.*?)(```\n)", re.S)
MARK = re.compile(r"<!-- example: ")
PART = re.compile(r"^// example: (.+?)\n(.*?)^// end$", re.S | re.M)


def parts(text):
    return {name.strip(): body for name, body in PART.findall(text)}


def main():
    write = "--write" in sys.argv[1:]
    found, shown, files = [], set(), {}
    for guide in sorted((ROOT / "docs").glob("*.md")):
        text = guide.read_text()
        name = guide.relative_to(ROOT)
        if len(MARK.findall(text)) != len(SHOWN.findall(text)):
            found.append(f"{name}: a mark has no block of code right behind it")

        def compare(match):
            path, part = match.group(2), match.group(3).strip()
            file = ROOT / path
            if path not in files:
                files[path] = parts(file.read_text()) if file.is_file() else {}
            body = files[path].get(part)
            shown.add((path, part))
            if body is None:
                found.append(f"{name}: {path} has no part called '{part}'")
                return match.group(0)
            if body != match.group(4) and not write:
                found.append(f"{name}: the example '{part}' is not what {path} has; run this script with --write")
            return match.group(1) + body + match.group(5)

        written = SHOWN.sub(compare, text)
        if write and written != text:
            guide.write_text(written)
    samples = [*ROOT.glob("kiteplayer-sample*/src*/**/*.kt"), *ROOT.glob("swift/Tests/**/*.swift")]
    for path in samples:
        relative = str(path.relative_to(ROOT))
        for part in parts(path.read_text()):
            if (relative, part) not in shown:
                found.append(f"{relative}: no guide shows the part '{part}'")
    for problem in found:
        print(problem, file=sys.stderr)
    if not found:
        print(f"{len(shown)} examples of the guides are the code of the samples")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
