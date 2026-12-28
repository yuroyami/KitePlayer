#!/usr/bin/env python3
"""Fails when a waiting call of KitePlayer has no Swift form (#1252), or when the Swift enums of the errors and
warnings are out of order. build-xcframework.py runs it first, and
it needs no Mac, so the Linux job of CI runs it too."""

import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

# The waiting calls of the Kotlin player that the Swift layer has no form of. Swift can still await them
# on `player.kotlin`, where a failure is an NSError and a cancelled task cancels nothing (#1252).
UNWRAPPED = {
    "alignSubtitle",  # Internal: the panel of the controls calls it.
    "attachRendererAndAwait",  # The views attach.
    "awaitClose",  # close() waits.
    "loadSessionData",
    "readPlaylistContents",
    "readPlaylistEntries",
    "scanAudio",
}


def main():
    player = open(os.path.join(ROOT, "kiteplayer-core/src/io/github/yuroyami/kiteplayer/KitePlayer.kt")).read()
    bridge = open(os.path.join(ROOT, "kiteplayer-swift/src/io/github/yuroyami/kiteplayer/swift/KiteSwift.kt")).read()
    calls = set(re.findall(r"^    public suspend fun (\w+)", player, re.M))
    swift = "".join(open(os.path.join(folder, name)).read()
                    for folder, _, names in os.walk(os.path.join(ROOT, "swift/Sources/KitePlayer")) for name in names)
    forms = {c: re.findall(rf"public fun (\w+)\([^\n]*\n[^\n]*\bplayer\.{c}\b", bridge) for c in calls - UNWRAPPED}
    missing = sorted(c for c, names in forms.items()
                     if not re.search(rf"\bplayer\.{c}\b", bridge) or names and not any(f"KiteSwift.shared.{n}(" in swift for n in names))
    stale = sorted(UNWRAPPED - calls)
    if missing or stale:
        sys.exit("\n".join(
            [f"KitePlayer.{c} has no Swift form: add it to KiteSwift.kt and to swift/Sources/KitePlayer/Calls.swift"
             for c in missing] + [f"KitePlayer.{c} is gone: take it out of UNWRAPPED" for c in stale]))
    enums = open(os.path.join(ROOT, "swift/Sources/KitePlayer/Generated.swift")).read()
    # build-xcframework.py writes the names in this order, and the Mac job of CI refuses any other.
    for kind in ("PlaybackWarning", "PlaybackError"):
        names = re.findall(rf"case let value as KitePlayerKit\.{kind}\.(\w+):", enums)
        for name, right in zip(names, sorted(names)):
            if name != right:
                sys.exit(f"{kind}.{name} is out of order in swift/Sources/KitePlayer/Generated.swift: {right} comes first")
    print(f"{len(calls - UNWRAPPED)} waiting calls have a Swift form")


if __name__ == "__main__":
    main()
