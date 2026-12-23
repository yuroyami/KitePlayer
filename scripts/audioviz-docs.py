#!/usr/bin/env python3
"""Fails when the visualiser's guides and its code disagree on two facts (#1264).

  - docs/audioviz-mapping-api.md lists every value of VizNeed, in the order of the code.
  - docs/audioviz-rendering-api.md gives the number of drawings, with and without runtime shaders.

    python3 scripts/audioviz-docs.py
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
CODE = ROOT / "kiteplayer-audioviz/src/io/github/yuroyami/kiteplayer/audioviz/viz"


def needs_in_code():
    body = re.search(r"enum class VizNeed \{(.*?)\n\}", (CODE / "VizMapping.kt").read_text(), re.S).group(1)
    return re.findall(r"^    (\w+),?$", re.sub(r"/\*.*?\*/", "", body, flags=re.S), re.M)


def needs_in_guide():
    guide = (ROOT / "docs/audioviz-mapping-api.md").read_text()
    part = guide.split("`VizNeed` lists what the host must provide:")[1].split("`VizSilence` is what")[0]
    return re.findall(r"^- `(\w+)`:", part, re.M)


def drawings_in_code():
    """All drawings, and those that also run without runtime shaders."""
    listed = re.search(r"fun create\(\).*?listOf\((.*?)\n    \)", (CODE / "VizCatalog.kt").read_text(), re.S).group(1)
    names = re.findall(r"^        (\w+)\(\),$", listed, re.M)
    portable = 0
    for name in names:
        source = next(p.read_text() for p in CODE.rglob("*.kt") if re.search(rf"class {name}\b", p.read_text()))
        shader = re.search(rf"class {name}\b.*?\{{$", source, re.S | re.M).group(0).count("ShaderPreset(") > 0
        if not shader or re.search(r"override val hasFallback\b.*true", source):
            portable += 1
    return len(names), portable


def drawings_in_guide():
    guide = " ".join((ROOT / "docs/audioviz-rendering-api.md").read_text().split())
    found = re.search(r"The catalogue has (\d+) drawings on .*? On older Android it has (\d+),", guide)
    return (int(found.group(1)), int(found.group(2))) if found else None


def main():
    wrong = []
    if needs_in_guide() != needs_in_code():
        wrong.append(f"docs/audioviz-mapping-api.md lists the needs {needs_in_guide()}, and VizNeed has {needs_in_code()}")
    if drawings_in_guide() != drawings_in_code():
        wrong.append(f"docs/audioviz-rendering-api.md gives {drawings_in_guide()} drawings, and VizCatalog has {drawings_in_code()}")
    for line in wrong:
        print(line, file=sys.stderr)
    return 1 if wrong else 0


if __name__ == "__main__":
    sys.exit(main())
