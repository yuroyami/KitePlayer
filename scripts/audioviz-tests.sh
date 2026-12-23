#!/usr/bin/env bash
# Runs the JVM tests of kiteplayer-audioviz in one of these sets. The tests of the sound analysis are
# in kiteplayer-analysis, which runs whole like any other module.
#
#   ./scripts/audioviz-tests.sh gate               # every test except the rendering suites
#   ./scripts/audioviz-tests.sh survey             # the rendering suites, about 25 minutes
#   ./scripts/audioviz-tests.sh baseline           # rewrites audioviz-survey-baseline.txt from a fresh survey
#   ./scripts/audioviz-tests.sh baseline --from DIR  # the same from a survey's reports, such as CI's artifact
#   ./scripts/audioviz-tests.sh benchmark          # the pipeline cost at window resolution
#   ./scripts/audioviz-tests.sh desktop-benchmark  # opens a window and measures its frame cadence
#   ./scripts/audioviz-tests.sh probes             # prints the probes' readings, which never fail
#   ./scripts/audioviz-tests.sh corpus             # scores the detectors on the held-out music corpus
#
# The corpus is a download (scripts/audioviz-corpus.py fetch), so the gate leaves CorpusScoreTest
# out and only the corpus mode runs it, in the weekly workflow (#681).
#
# The rendering suites draw every drawing for seconds of two test songs and measure the pixels.
#
# The density, change, screen motion and recipe suites hold each drawing to its own reading in
# audioviz-survey-baseline.txt, and write the readings they printed to
# build/reports/audioviz-survey/<suite>.txt. The baseline mode runs those four suites without
# failing, checks that each report is new, and writes the floors from them, keeping the file's
# anchorless and known lines and the corpus floors. Floors are never typed by hand (#1014). Put the old and new numbers
# of every floor that moved in the commit message.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

RENDERING_SUITES=(
    DensityTest ScreenMotionTest ChangeTest DriverInjectionTest FlashCaptureTest DriverMatrixReport
    MappingQualificationTest MoodRenderTest DrawCostTest RecipeTest ContactSheetTest PostSheetTest
    RenderPerformanceTest DesktopRenderPerformanceTest
)

RATCHETS=(density change motion recipe)
BASELINE=audioviz-survey-baseline.txt

if [ "${1:-}" = baseline ]; then
    if [ -n "${AUDIOVIZ_SURVEY:-}" ]; then
        echo "$0: AUDIOVIZ_SURVEY measures only some drawings; unset it to write the baseline" >&2
        exit 1
    fi
    reports=build/reports/audioviz-survey
    if [ "${2:-}" = --from ]; then
        reports="${3:?usage: $0 baseline --from DIR}"
    else
        rm -rf "$reports"
        AUDIOVIZ_SURVEY_LOOSE=1 KOTLIN_CLI_NO_WELCOME_BANNER=1 ./kotlin test -m kiteplayer-audioviz -p jvm \
            --include-classes='*.DensityTest' --include-classes='*.ScreenMotionTest' \
            --include-classes='*.ChangeTest' --include-classes='*.RecipeTest'
    fi
    # The old reports are removed first, so a compile error leaves none, and the rewrite stops
    # rather than writing the last run's numbers.
    for suite in "${RATCHETS[@]}"; do
        [ -s "$reports/$suite.txt" ] || { echo "$0: no readings in $reports/$suite.txt" >&2; exit 1; }
    done
    new=$(mktemp)
    trap 'rm -f "$new"' EXIT
    {
        sed -n '1,/^# --- floors ---$/p' "$BASELINE" | grep -Ev "^floor ($(IFS='|'; echo "${RATCHETS[*]}")) "
        for suite in "${RATCHETS[@]}"; do cat "$reports/$suite.txt"; done
    } > "$new"
    grep -q '^# --- floors ---$' "$new" || { echo "$0: $BASELINE has no '# --- floors ---' line" >&2; exit 1; }
    echo "floors that moved, old then new:"
    diff <(grep '^floor ' "$BASELINE" | sort) <(grep '^floor ' "$new" | sort) || true
    mv "$new" "$BASELINE"
    trap - EXIT
    echo "wrote $BASELINE"
    exit 0
fi

filters=()
modules=(-m kiteplayer-audioviz)
case "${1:-}" in
    gate)
        # The *Probe and *Tool classes only print or draw for a person, so they run by hand (#1259).
        filters+=("--include-classes=*Test")
        for suite in "${RENDERING_SUITES[@]}"; do filters+=("--exclude-classes=*.$suite"); done
        filters+=("--exclude-classes=*.CorpusScoreTest") ;;
    survey)
        for suite in "${RENDERING_SUITES[@]}"; do
            [ "$suite" = DesktopRenderPerformanceTest ] || filters+=("--include-classes=*.$suite")
        done ;;
    # One probe times the song scan, which is in the module of the analysis (#1325).
    probes) filters+=("--include-classes=*Probe"); modules+=(-m kiteplayer-analysis); export AUDIOVIZ_PROBES=1 ;;
    corpus) filters+=("--include-classes=*.CorpusScoreTest") ;;
    benchmark) filters+=("--include-classes=*.RenderPerformanceTest") ;;
    desktop-benchmark) filters+=("--include-classes=*.DesktopRenderPerformanceTest") ;;
    *) echo "usage: $0 gate|survey|baseline [--from DIR]|corpus|probes|benchmark|desktop-benchmark" >&2; exit 2 ;;
esac

KOTLIN_CLI_NO_WELCOME_BANNER=1 ./kotlin test "${modules[@]}" -p jvm "${filters[@]}"
