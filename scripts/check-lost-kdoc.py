#!/usr/bin/env python3
"""Fails on documentation that a reader never gets, or gets in the wrong place.

- A KDoc block followed by another one with only white space between (#921, #965). Kotlin keeps only
  the last block before a declaration, so the first documents nothing. Move it onto the declaration
  it was written for, merge it with the block after it, or make it a plain comment.
- A paragraph after a tag (#1226). The editor and the API site print it as a part of that tag, so a
  rule about live streams reads as a reason for an exception. Text goes above the first tag, and the
  second line of a tag is indented.
- A date in the documentation of a public declaration (#1290). A page says what the type does now.
  What changed and when belongs in CHANGELOG.md.
"""
import re
import subprocess
import sys

PAIR = re.compile(r'/\*\*(?:(?!\*/).)*\*/\s*/\*\*', re.S)
BLOCK = re.compile(r'/\*\*((?:(?!\*/).)*)\*/', re.S)
TAG = re.compile(r'\s*\*? ?@(param|return|throws|property|constructor|receiver|since|see|sample|author)\b')
DATE = re.compile(r'\b20\d\d-\d\d-\d\d\b(?!T)')
# The annotations and the modifiers between a block and the declaration that it documents.
PUBLIC = re.compile(r'(?:\s*@[\w.:]+(?:\((?:[^()]|\((?:[^()]|\([^()]*\))*\))*\))?)*\s*public\b')


def text_after_tag(block):
    """The number of the first line that starts a paragraph after a tag, counted from the block, or None."""
    in_tag = False
    for number, line in enumerate(block.split('\n')):
        if TAG.match(line):
            in_tag = True
        elif in_tag and re.match(r'\s*\* ?[^\s*]', line):
            return number
    return None


def main():
    lost, misplaced, dated = [], [], []
    listing = subprocess.run(['git', 'ls-files', '*.kt', '*.kts'], capture_output=True, text=True, check=True).stdout
    for path in listing.split():
        text = open(path, encoding='utf-8').read()

        def place(offset):
            return f"{path}:{text.count(chr(10), 0, offset) + 1}"

        lost += [place(match.start()) for match in PAIR.finditer(text)]
        shipped = re.match(r'kiteplayer[^/]*/src', path) and not path.startswith('kiteplayer-sample')
        for match in BLOCK.finditer(text) if shipped else ():
            after = text_after_tag(match.group(1))
            if after is not None:
                misplaced.append(f"{path}:{text.count(chr(10), 0, match.start()) + 1 + after}")
            date = DATE.search(match.group(1))
            if date and PUBLIC.match(text, match.end()):
                dated.append(place(match.start(1) + date.start()))
    for problem, places in (
        ("A KDoc block is followed by another one, so Kotlin drops it:", lost),
        ("A paragraph stands after a tag, so it reads as a part of that tag:", misplaced),
        ("The KDoc of a public declaration has a date in it:", dated),
    ):
        if places:
            print(problem, *places, sep="\n")
    if lost or misplaced or dated:
        return 1
    print("No lost KDoc block, no paragraph after a tag, no date in public KDoc.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
