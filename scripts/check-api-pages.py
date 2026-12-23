#!/usr/bin/env python3
"""Compares the public classes of the API dumps with the pages of the API reference (#1115).

    ./kotlin do dokka && ./kotlin do dokkaSite
    python3 scripts/check-api-pages.py

Every public class in a module's JVM, Android and klib dump needs a page in build/dokka/html, or a
line in scripts/api-pages-allowlist.txt that says why it has none. A published module that the site
leaves out fails as a whole. docs.yml runs this before it uploads the site.

An allowlist line is `<module> <class or prefix*>: <reason>`. A line that covers nothing fails too.
"""
import re
import subprocess
import sys
from fnmatch import fnmatchcase
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ALLOWLIST = ROOT / "scripts" / "api-pages-allowlist.txt"
# What the compiler adds and no source declares.
MADE_BY_THE_COMPILER = re.compile(r"\$(DefaultImpls|WhenMappings|\$serializer|\$.*)$")


def jvm_classes(dump):
    """Names as `package.Outer.Inner`, without the file classes that hold top-level functions."""
    for line in dump.read_text().splitlines():
        match = re.match(r"public .*?\bclass ([\w/$-]+)", line)
        if not match:
            continue
        name = match.group(1)
        if MADE_BY_THE_COMPILER.search(name) or name.endswith("Kt"):
            continue
        package, _, nested = name.rpartition("/")
        yield f"{package.replace('/', '.')}/{nested.replace('$', '.')}"


def klib_classes(dump):
    """Each class line ends in a comment with its full name, `package/Outer.Inner|null[0]`."""
    for line in dump.read_text().splitlines():
        match = re.search(r"\b(?:class|interface|object) .*\{ // ([\w.]+/[\w.]+)\|null\[0\]$", line)
        if match:
            yield match.group(1)


def public_classes(module):
    api = ROOT / module / "api"
    found = set()
    for dump in sorted(api.rglob("*.api")):
        found.update(klib_classes(dump) if dump.name.endswith(".klib.api") else jvm_classes(dump))
    return found


def has_page(site, module, name):
    """Dokka writes a capital letter as a dash and the small letter, so no two folders differ in case only.
    A class that several platforms declare on their own has a folder for each, as `[jvm]-name`."""
    package, _, nested = name.partition("/")
    places = [site / module / package]
    for part in nested.split("."):
        folder = re.sub(r"[A-Z]", lambda letter: "-" + letter.group().lower(), part)
        places = [child for place in places if place.is_dir() for child in place.iterdir()
                  if child.name == folder or (child.name.startswith("[") and child.name.endswith("]" + folder))]
    return any((place / "index.html").is_file() for place in places)


def allowed():
    lines = []
    for number, line in enumerate(ALLOWLIST.read_text().splitlines(), 1):
        if not line.strip() or line.startswith("#"):
            continue
        match = re.fullmatch(r"(\S+) (\S+): \S.*", line)
        if not match:
            sys.exit(f"{ALLOWLIST.name}:{number}: not `<module> <class>: <reason>`")
        lines.append((number, *match.groups()))
    return lines


def main():
    site = Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT / "build" / "dokka" / "html"
    if not (site / "index.html").is_file():
        sys.exit(f"No API reference in {site}. Run `./kotlin do dokka` and `./kotlin do dokkaSite` first.")
    modules = subprocess.check_output([ROOT / "scripts" / "published-modules.sh"], text=True).split()
    exceptions, used, faults, count = allowed(), set(), [], 0
    for module in modules:
        missing = []
        for name in sorted(public_classes(module)):
            count += 1
            if has_page(site, module, name):
                continue
            covers = [n for n, m, pattern in exceptions if m == module and fnmatchcase(name.replace("/", "."), pattern)]
            used.update(covers)
            if not covers:
                missing.append(name.replace("/", "."))
        if missing and not (site / module).is_dir():
            faults.append(f"{module}: the site leaves the module out; add it to dokka.siteModules in kiteplayer/module.yaml")
        else:
            faults += [f"{module}: no page for {name}" for name in missing]
    faults += [f"{ALLOWLIST.name}:{number}: {module} {pattern} covers nothing; delete the line"
               for number, module, pattern in exceptions if number not in used]
    for fault in faults:
        print(fault, file=sys.stderr)
    if faults:
        sys.exit(f"{len(faults)} faults in the API reference")
    print(f"{count} public classes of {len(modules)} modules have a page or a reason")


if __name__ == "__main__":
    main()
