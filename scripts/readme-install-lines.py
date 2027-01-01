#!/usr/bin/env python3
"""Reads the install lines of the README, and asks Maven Central whether each one exists.

    python3 scripts/readme-install-lines.py                # each line as `<source set> <coordinate>`
    python3 scripts/readme-install-lines.py commonMain     # the coordinates of one source set
    python3 scripts/readme-install-lines.py --check        # one request for each line, exits 1 when one is missing

An install line is an `implementation("io.github.yuroyami:...")` in the Install section, inside a
`<source set>.dependencies { }` block. The check asks for the POM, and for the Gradle module file,
which a multiplatform project needs to choose a platform (#1088, #1191).

The release commit names the version that its own publish run uploads, and that run starts with this check.
So a missing line of the version in library.module-template.yaml is no failure. After a release that
version ends in -dev, and every line has to exist again.
"""
import pathlib
import re
import sys
import time
import urllib.error
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[1]
CENTRAL = "https://repo1.maven.org/maven2"
GROUP = "io.github.yuroyami"


def install_lines(text):
    """(source set, coordinate) of every install line, in the order of the page."""
    section = re.search(r"^## Install\n(.*?)(?=^## )", text, re.M | re.S)
    if not section:
        sys.exit("README.md has no Install section")
    found, source_set = [], None
    for line in section.group(1).splitlines():
        block = re.match(r"\s*(\w+)\.dependencies \{", line)
        if block:
            source_set = block.group(1)
        elif line.startswith("}"):
            source_set = None
        coordinate = re.match(r'\s*implementation\("(' + re.escape(GROUP) + r':[^"]+)"\)', line)
        if coordinate:
            if source_set is None:
                sys.exit(f"README.md: {coordinate.group(1)} is in no source set")
            found.append((source_set, coordinate.group(1)))
    if not found:
        sys.exit("The Install section of README.md has no install line.")
    return found


def exists(url):
    """Whether Maven Central has [url]. It retries a refusal that is about the rate, not the file."""
    for wait in (0, 5, 20, 60):
        time.sleep(wait)
        try:
            with urllib.request.urlopen(urllib.request.Request(url, method="HEAD"), timeout=60):
                return True
        except urllib.error.HTTPError as refusal:
            if refusal.code == 404:
                return False
            problem = f"HTTP {refusal.code}"
        except OSError as failure:
            problem = str(failure)
    sys.exit(f"Maven Central gave no answer for {url}: {problem}")


def version_to_publish():
    template = (ROOT / "library.module-template.yaml").read_text()
    return re.search(r"^    version:\s*([^\s#]+)", template, re.M).group(1)


def check(lines):
    missing = 0
    coming = version_to_publish()
    for source_set, coordinate in lines:
        group, module, version = coordinate.split(":")
        base = f"{CENTRAL}/{group.replace('.', '/')}/{module}/{version}/{module}-{version}"
        gone = [kind for kind in ("pom", "module") if not exists(f"{base}.{kind}")]
        if gone and version == coming:
            print(f"coming   {source_set}  {coordinate}  this commit publishes it")
            continue
        print(f"{'missing' if gone else 'ok     '}  {source_set}  {coordinate}" + (f"  no .{' and no .'.join(gone)}" if gone else ""))
        missing += bool(gone)
    if missing:
        print(f"{missing} install line(s) of README.md name an artifact that Maven Central does not have.")
        return 1
    print(f"Maven Central has or gets all {len(lines)} install lines of README.md")
    return 0


def main() -> int:
    lines = install_lines((ROOT / "README.md").read_text())
    if "--check" in sys.argv[1:]:
        return check(lines)
    wanted = sys.argv[1:]
    for source_set, coordinate in lines:
        if not wanted:
            print(source_set, coordinate)
        elif source_set in wanted:
            print(coordinate)
    return 0


if __name__ == "__main__":
    sys.exit(main())
