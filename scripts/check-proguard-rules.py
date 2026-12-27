#!/usr/bin/env python3
"""Compares docs/desktop-proguard.md with the keep rules that the desktop jars carry (#1740).

ProGuard and Compose Desktop read no rules out of a jar, so an app copies them from the page. A rule
that a module gained and the page did not is a release build that fails for the reader alone. The
check also wants a rule for every class that a META-INF/services file of a desktop jar names.
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PAGE = ROOT / "docs" / "desktop-proguard.md"


def rules(text):
    """The rules of text without comments, each with its spaces made one."""
    lines = [line for line in text.splitlines() if not line.lstrip().startswith("#")]
    return {" ".join(rule.split()) for rule in re.split(r"(?m)^(?=-)", "\n".join(lines)) if rule.strip()}


def main():
    page = rules("\n".join(re.findall(r"^```proguard\n(.*?)^```", PAGE.read_text(encoding="utf-8"), re.S | re.M)))
    files = sorted(ROOT.glob("kiteplayer*/resources@jvm/META-INF/proguard/*.pro"))
    if not files:
        sys.exit("no desktop module carries rules, so this check reads the wrong place")
    wrong = []
    carried = set()
    for file in files:
        for rule in sorted(rules(file.read_text(encoding="utf-8"))):
            carried.add(rule)
            if rule not in page:
                wrong.append(f"{file.relative_to(ROOT)} has a rule that {PAGE.name} does not: {rule}")
    for rule in sorted(page - carried):
        if "io.github.yuroyami.kiteffmpeg." not in rule:
            wrong.append(f"{PAGE.name} has a rule that no jar carries: {rule}")
    for service in sorted(ROOT.glob("kiteplayer*/resources@jvm/META-INF/services/*")):
        own = "\n".join(f.read_text(encoding="utf-8") for f in service.parents[1].glob("proguard/*.pro"))
        for name in [service.name, *service.read_text(encoding="utf-8").split()]:
            if f"{name}\n" not in own and f"{name} " not in own:
                wrong.append(f"{service.relative_to(ROOT)} names {name}, and no rule of that jar keeps it")
    print("\n".join(wrong) or f"{PAGE.name} holds the {len(carried)} rules of {len(files)} jars")
    return 1 if wrong else 0


if __name__ == "__main__":
    sys.exit(main())
