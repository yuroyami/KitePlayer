#!/usr/bin/env python3
"""Checks that KitePlayerWorker has each public member of KitePlayer, or names it as one that does not cross.

The player in a Web Worker has a class of its own on the page. A member that is added to KitePlayer alone is missing there
without a word, so its KDoc lists what does not cross. This check holds that list to both classes.
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PLAYER = ROOT / "kiteplayer-core/src/io/github/yuroyami/kiteplayer/KitePlayer.kt"
WORKER = ROOT / "kiteplayer/src@wasmJs/io/github/yuroyami/kiteplayer/KitePlayerWorker.kt"
INTERNAL = re.compile(r"^    @KitePlayerInternalApi\n(?:    @.*\n)*    public (?:suspend )?(?:fun|val|var) (\w+)", re.M)
MEMBER = re.compile(r"^    (?:@\S+ )*public (?:suspend |override )*(?:fun(?: <[^>]*>)?|val|var) (\w+)", re.M)


def members(text: str) -> set[str]:
    return set(MEMBER.findall(text))


def main() -> int:
    source = PLAYER.read_text(encoding="utf-8")
    player = members(source)
    # What only the modules of KitePlayer call may be named, and need not be.
    internal = set(INTERNAL.findall(source))
    text = WORKER.read_text(encoding="utf-8")
    worker = members(text)
    listed = text.split("### What does not cross", 1)[1].split("*/", 1)[0]
    # A name in the list may be of another class too, so only a whole back-quoted word counts as a member.
    named = {re.sub(r"\(.*\)$", "", name) for name in re.findall(r"`([\w.()]+)`", listed)}
    if len(player) < 100 or len(worker) < 50:
        print("check-worker-members: too few members were read, so the pattern no longer fits the classes")
        return 1
    failures = [f"KitePlayer.{name} is neither in KitePlayerWorker nor in its list of what does not cross"
                for name in sorted(player - internal - worker - named)]
    failures += [f"the list of what does not cross names {name}, which KitePlayer does not have"
                 for name in sorted(named - player) if "." not in name and name[0].islower()]
    failures += [f"the list of what does not cross names {name}, which KitePlayerWorker has"
                 for name in sorted(named & worker)]
    for failure in failures:
        print(failure)
    if not failures:
        print(f"check-worker-members: {len(player & worker)} members cross and {len(player - internal - worker)} are named")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
