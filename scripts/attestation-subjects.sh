#!/usr/bin/env bash
# Lists the files a publish run hands out, as checksum lines, for the build attestation (#684).
#
#   scripts/attestation-subjects.sh maven       the published Maven files of this version
#   scripts/attestation-subjects.sh release     the web zips, the Swift framework and the bill of materials
#
# Each line is `<sha256>  <name>`, the form `sha256sum` writes and the attestation action reads.
# A Maven file is named by its path in the repository, for example
# io/github/yuroyami/kiteplayer-core/0.3.0/kiteplayer-core-0.3.0.jar, and a release page file by
# its folder under build and its file name. Lines are sorted by name, so two listings compare
# with diff.
#
# The Maven files are read from the local Maven repository that scripts/publish-local.sh writes:
# every KAR, jar, AAR, POM, module metadata and other file of each kiteplayer artifact at
# the version in library.module-template.yaml. Signatures, checksum files and the local metadata
# are left out, because a signature is made again for Maven Central with another key and the
# rest are not artifacts. So is the unpacked KAR that the Kotlin Toolchain leaves beside the packed one.
#
# KITEPLAYER_POM_REPOSITORY names another local Maven repository than ~/.m2/repository.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
kind="${1:-}"

digest() {
    if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1
}

version="$(sed -n 's/^    version:[[:space:]]*//p' "$ROOT/library.module-template.yaml" | tr -d '[:space:]')"
if [ -z "$version" ]; then
    echo "attestation-subjects.sh: no publishing version in library.module-template.yaml" >&2
    exit 2
fi

case "$kind" in
    maven)
        repository="${KITEPLAYER_POM_REPOSITORY:-$HOME/.m2/repository}"
        group="$repository/io/github/yuroyami"
        if [ ! -d "$group" ]; then
            echo "attestation-subjects.sh: nothing is published under $group" >&2
            exit 1
        fi
        found=0
        while IFS= read -r file; do
            found=$((found + 1))
            printf '%s  %s\n' "$(digest "$file")" "${file#"$repository"/}"
        done < <(find "$group" -path "$group/kiteplayer*/$version/*" ! -path "$group/kiteplayer*/$version/*/*" -type f \
            ! -name '*.asc' ! -name '*.md5' ! -name '*.sha1' ! -name '*.sha256' ! -name '*.sha512' \
            ! -name 'maven-metadata*' ! -name '_remote.repositories' \
            ! -name '*.kar' ! -name '*.kar.info' ! -name '*.kar.lock' | LC_ALL=C sort)
        if [ "$found" -eq 0 ]; then
            echo "attestation-subjects.sh: no kiteplayer file of version $version under $group" >&2
            exit 1
        fi
        ;;
    release)
        found=0
        while IFS= read -r file; do
            found=$((found + 1))
            printf '%s  %s\n' "$(digest "$file")" "${file#"$ROOT/build"/}"
        done < <({
            find "$ROOT/build/web-zips" "$ROOT/build/sbom" -type f 2>/dev/null || true
            # Only the zip of this version: the folder also holds the framework and its parts.
            find "$ROOT/build/xcframework" -maxdepth 1 -name "KitePlayerKit-$version.xcframework.zip" 2>/dev/null || true
        } | LC_ALL=C sort)
        if [ "$found" -eq 0 ]; then
            echo "attestation-subjects.sh: no web zip, no Swift framework and no bill of materials under build/" >&2
            exit 1
        fi
        ;;
    *)
        echo "usage: scripts/attestation-subjects.sh maven|release" >&2
        exit 2
        ;;
esac
