#!/usr/bin/env bash
# Plays the clips of testmedia/ one after another for as long as you like, and fails when the second half of
# the run holds clearly more memory, files or threads than the first (#1817). The normal JVM tests play 240 items.
#
#   scripts/memory-level.sh 480        eight hours
#   scripts/memory-level.sh 480 my.log the same, with the lines in a file of your choice
#
# Each minute writes one line: the items opened so far, the heap, what native code holds, the memory of the
# process, the open files and the threads. Keep the computer awake; on a Mac, start it through caffeinate.
set -euo pipefail
cd "$(dirname "$0")/.."
export KITEPLAYER_LEVEL_MINUTES="${1:?usage: scripts/memory-level.sh MINUTES [LOG]}"
log="${2:-build/memory-level.log}"
mkdir -p "$(dirname "$log")"
./kotlin test -m kiteplayer-ffmpeg -p jvm --include-classes="*.MemoryStaysLevelTest" 2>&1 | tee "$log" | grep --line-buffered -E "^memory:|tests (successful|failed)|grew by"
