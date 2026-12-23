#!/usr/bin/env bash
#
# Waits until Maven Central shows every published module at one version (#1125).
#
#   ./scripts/wait-for-central.sh 0.5.0        # up to 150 minutes, one look a minute
#   ./scripts/wait-for-central.sh 0.5.0 0      # one look
#
# Exits 1 and names the missing modules when the time is over. publish.yml runs it before it
# deploys the API reference.

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
[ $# -ge 1 ] || { echo "usage: $0 VERSION [MINUTES]" >&2; exit 2; }
version="$1"
minutes="${2:-150}"
central="https://repo1.maven.org/maven2/io/github/yuroyami"

read -r -d '' -a waiting < <("$ROOT/scripts/published-modules.sh" && printf '\0')
[ "${#waiting[@]}" -gt 0 ] || { echo "published-modules.sh names no module" >&2; exit 2; }
for ((minute = 0; ; minute++)); do
    missing=()
    for module in "${waiting[@]}"; do
        # A 404 means not yet, and so does a 429 or a lost connection.
        curl -fsSL --max-time 30 -o /dev/null "$central/$module/$version/$module-$version.pom" 2>/dev/null ||
            missing+=("$module")
    done
    if [ "${#missing[@]}" -eq 0 ]; then
        echo "Maven Central shows every module at $version"
        exit 0
    fi
    waiting=("${missing[@]}")
    [ "$minute" -lt "$minutes" ] || break
    echo "after $minute minutes Central does not show ${#waiting[@]} modules yet, ${waiting[0]} first"
    sleep 60
done
echo "Maven Central does not show these modules at $version: ${waiting[*]}" >&2
exit 1
