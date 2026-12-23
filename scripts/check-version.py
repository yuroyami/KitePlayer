#!/usr/bin/env python3
"""Fails when a commit that is no release carries the version of a release (#1265).

`./kotlin publish mavenLocal` gives a build the version of library.module-template.yaml. With the number of
the last release there, an app on the same machine gets today's code under the released name. So:

  - right after a release, the template moves to the next version with a suffix, such as 0.5.0-dev,
  - the release commit takes the suffix off, and
  - Package.swift keeps the released number until the release commit.

The tags come from this checkout, or from GitHub when a shallow clone holds none.

    python3 scripts/check-version.py
"""
import pathlib
import re
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
REPOSITORY = "https://github.com/yuroyami/KitePlayer"
VERSION_LINE = re.compile(r"^    version:\s*([^\s#]+)", re.M)


def git(*args):
    done = subprocess.run(["git", *args], cwd=ROOT, capture_output=True, text=True)
    return done.stdout.split() if done.returncode == 0 else []


def number(version):
    """What a version sorts by. A suffix comes before the plain number."""
    plain, _, suffix = version.partition("-")
    return [int(part) for part in plain.split(".")], not suffix


def released_versions():
    names = git("tag", "--list", "v*") or [ref.removeprefix("refs/tags/") for ref in git("ls-remote", "--tags", "--refs", REPOSITORY)]
    return sorted((n[1:] for n in names if re.fullmatch(r"v\d+\.\d+\.\d+(-[\w.]+)?", n)), key=number)


def problems(version, others, swift, released, tagged):
    """`others` maps a module to a version of its own. `tagged` says that this commit has the tag of `version`."""
    found = [f"{module}/module.yaml has version {own}, and library.module-template.yaml has {version}"
             for module, own in others.items() if own != version]
    last = released[-1]
    if tagged:
        return found
    if number(version) <= number(last):
        found.append(f"the version is {version}, and {last} is released; set the next one with a suffix, such as 0.5.0-dev, "
                     "in library.module-template.yaml")
    if version.endswith("-dev") and swift != last:
        found.append(f"Package.swift has version {swift}, and the last release is {last}")
    return found


def main():
    version = VERSION_LINE.search((ROOT / "library.module-template.yaml").read_text()).group(1)
    others = {path.parent.name: own.group(1) for path in sorted(ROOT.glob("*/module.yaml"))
              if (own := VERSION_LINE.search(path.read_text())) and re.match(r"\d+\.\d+\.\d+", own.group(1))}
    swift = re.search(r'^let version = "(.*)"$', (ROOT / "Package.swift").read_text(), re.M).group(1)
    released = released_versions()
    if not released:
        sys.exit("check-version.py: no release tag in this checkout, and GitHub gave none")
    tagged = f"v{version}" in git("tag", "--points-at", "HEAD")
    found = problems(version, others, swift, released, tagged)
    for problem in found:
        print(f"check-version.py: {problem}", file=sys.stderr)
    if not found:
        print(f"version {version}, after the release {released[-1]}")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
