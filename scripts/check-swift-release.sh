#!/usr/bin/env bash
#
# Resolves a released version of the Swift package from an empty package, as an app does (#1087).
# SwiftPM reads Package.swift inside the tag, downloads the zip that it names from the release page and
# compares its checksum. Needs swift.
#
#   ./scripts/check-swift-release.sh 0.5.0      # or v0.5.0

set -euo pipefail

version="${1:-}"
version="${version#v}"
if ! [[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$ ]]; then
    echo "usage: $0 VERSION" >&2
    exit 2
fi

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/Sources/Resolve"
echo 'import KitePlayer' > "$work/Sources/Resolve/Resolve.swift"
cat > "$work/Package.swift" <<SWIFT
// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "Resolve",
    platforms: [.iOS(.v15), .macOS(.v12)],
    dependencies: [.package(url: "https://github.com/yuroyami/KitePlayer", exact: "$version")],
    targets: [.target(name: "Resolve", dependencies: [.product(name: "KitePlayer", package: "KitePlayer")])]
)
SWIFT
cd "$work"
# Its own cache, so a copy from an earlier run cannot stand in for the download.
swift package --cache-path "$work/cache" resolve
grep -A 12 -i '"kiteplayer"' Package.resolved
echo "The Swift package resolves at $version"
