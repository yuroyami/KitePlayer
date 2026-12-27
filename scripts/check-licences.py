#!/usr/bin/env python3
"""Checks the licence texts of this repository (#1198).

  - LICENSE is the Apache 2.0 text and nothing else, so GitHub and other scanners name it;
  - every LGPL component that NOTICE names is named in docs/app-size-and-licensing.md, which is
    where an app author reads what to ship;
  - a file under META-INF/licenses/ that is an Apache copy is the same text.

    python3 scripts/check-licences.py    # prints what is wrong and exits 1, or exits 0
"""
import hashlib
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
# https://www.apache.org/licenses/LICENSE-2.0.txt
APACHE = "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"
APACHE_COPIES = (
    "kiteplayer-core/resources@jvm/META-INF/licenses/kiteplayer-core/sadie-ii-LICENSE",
    "kiteplayer-core/resources@android/META-INF/licenses/kiteplayer-core/sadie-ii-LICENSE",
    "kiteplayer/resources@android/META-INF/licenses/kiteplayer/uamp-LICENSE",
)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest() if path.is_file() else "missing"


def lgpl_components(notice):
    """The names that stand before `(LGPL-...` in NOTICE, without a version number."""
    text = re.sub(r"\s+", " ", notice)
    found = set()
    for before in re.findall(r"([^(),:;]+?)\(LGPL-", text):
        words = re.sub(r"\s\d[\d.]*\s*$", "", before.strip()).split()
        # The name is the run of words from the last capital letter: "adapter also links GNU libiconv".
        start = max((i for i, w in enumerate(words) if w[0].isupper()), default=0)
        while start > 0 and words[start - 1][0].isupper():
            start -= 1
        found.add(" ".join(words[start:]))
    return found


def main() -> int:
    wrong = []
    if digest(ROOT / "LICENSE") != APACHE:
        wrong.append("LICENSE is not the text of https://www.apache.org/licenses/LICENSE-2.0.txt")
    wrong += [f"{path} is not the Apache 2.0 text" for path in APACHE_COPIES if digest(ROOT / path) != APACHE]
    guide = (ROOT / "docs/app-size-and-licensing.md").read_text()
    section = re.search(r"^## Licensing\n(.*?)(?=^## |\Z)", guide, re.M | re.S)
    components = lgpl_components((ROOT / "NOTICE").read_text())
    if len(components) < 4:
        wrong.append(f"NOTICE names only these LGPL components, so its form changed: {sorted(components)}")
    said = re.sub(r"\s+", " ", section.group(1)) if section else ""
    for component in sorted(components):
        # The last word is the name that a reader searches for, as libiconv in "GNU libiconv".
        if component.split()[-1] not in said:
            wrong.append(f"docs/app-size-and-licensing.md, Licensing: does not name {component}, which NOTICE lists under the LGPL")
    if wrong:
        print("\n".join(wrong))
        return 1
    print(f"LICENSE is the Apache 2.0 text, and docs/app-size-and-licensing.md names each LGPL component of NOTICE: {', '.join(sorted(components))}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
