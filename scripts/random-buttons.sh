#!/usr/bin/env bash
# Presses random buttons of a player on the real files of testmedia/, for as many seeds as you like (#1839).
# The normal JVM tests run eight seeds of the same test; this is the long form.
#
#   scripts/random-buttons.sh 1-500        seeds 1 to 500, thirty steps each
#   scripts/random-buttons.sh 16 40        one seed again, forty steps, as a failure prints it
#
# A round takes about four seconds. The run stops at the first seed that fails and prints that seed and
# the shortest list of steps found that still fails. Run it on an idle machine: a call may take five seconds.
set -euo pipefail
cd "$(dirname "$0")/.."
export KITEPLAYER_BUTTON_SEEDS="${1:?usage: scripts/random-buttons.sh SEED|FIRST-LAST [STEPS]}"
export KITEPLAYER_BUTTON_STEPS="${2:-30}"
./kotlin test -m kiteplayer-ffmpeg -p jvm --include-classes="*.RandomButtonsTest"
