#!/usr/bin/env python3
"""Builds KitePlayerKit.xcframework, the binary of the Swift package (#393).

The Kotlin Toolchain has no framework product, so this script links the framework itself. For each
platform it relinks the test binary of kiteplayer-swift, which makes the toolchain resolve and log
every klib the player needs. It then runs the Kotlin/Native compiler on the same klibs with
-produce=framework, and joins the three frameworks with xcodebuild.

Run it from the repository root:

    python3 scripts/build-xcframework.py            # build/xcframework/KitePlayerKit.xcframework
    python3 scripts/build-xcframework.py --zip      # also the release zip, its checksum and Package.swift
    python3 scripts/build-xcframework.py -p macosArm64   # one platform, for a quick local check

Each link is a Kotlin/Native compile of the whole player. The script runs them one at a time.
"""

import argparse
import glob
import os
import plistlib
import re
import shutil
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MODULE = "kiteplayer-swift"
FRAMEWORK = "KitePlayerKit"
PLATFORMS = ["iosArm64", "iosSimulatorArm64", "macosArm64"]
OUT = os.path.join(ROOT, "build", "xcframework")
ENUMS = os.path.join(ROOT, "swift", "Sources", "KitePlayer", "Generated.swift")

# The modules whose API Swift sees. Everything else links in but stays hidden.
EXPORTED = ["kiteplayer-swift", "kiteplayer", "kiteplayer-core", "kiteplayer-view"]

# What only the test binary needs.
TEST_ONLY = ("kotlinx-coroutines-test", "_test.klib")

# The entries the README asks every app to declare (ITMS-91053), carried by the framework.
PRIVACY = {
    "NSPrivacyTracking": False,
    "NSPrivacyTrackingDomains": [],
    "NSPrivacyCollectedDataTypes": [],
    "NSPrivacyAccessedAPITypes": [
        {"NSPrivacyAccessedAPIType": "NSPrivacyAccessedAPICategorySystemBootTime",
         "NSPrivacyAccessedAPITypeReasons": ["35F9.1"]},
        {"NSPrivacyAccessedAPIType": "NSPrivacyAccessedAPICategoryFileTimestamp",
         "NSPrivacyAccessedAPITypeReasons": ["C617.1", "3B52.1"]},
    ],
}


def run(cmd, **kw):
    print("+", " ".join(cmd[:6]) + (" ..." if len(cmd) > 6 else ""), flush=True)
    subprocess.run(cmd, check=True, **kw)


def version():
    text = open(os.path.join(ROOT, "library.module-template.yaml")).read()
    match = re.search(r"^\s+version:\s*([0-9][^\s#]*)", text, re.M)
    return match.group(1) if match else "0.0.0"


def konanc():
    found = sorted(glob.glob(os.path.expanduser(
        "~/Library/Caches/JetBrains/Kotlin/extract.cache/*kotlin-native-prebuilt-*-macos-aarch64*.d/bin/konanc")))
    if not found:
        sys.exit("no Kotlin/Native compiler found; run ./kotlin build once first")
    # The one the toolchain uses for this repository's Kotlin version.
    wanted = [f for f in found if "prebuilt-2.5.0-" in f]
    return (wanted or found)[-1]


def link_command(platform):
    """Relinks the bridge's test binary for platform and returns the klibs from its logged command."""
    task = f"link{platform[0].upper()}{platform[1:]}TestDebug"
    shutil.rmtree(os.path.join(ROOT, "build", "tasks", f"_{MODULE}_{task}"), ignore_errors=True)
    before = set(os.listdir(os.path.join(ROOT, "build", "logs")))
    run(["./kotlin", "task", f":{MODULE}:{task}"], cwd=ROOT)
    logs = sorted(set(os.listdir(os.path.join(ROOT, "build", "logs"))) - before)
    if not logs:
        sys.exit(f"the toolchain wrote no log for {task}")
    text = open(os.path.join(ROOT, "build", "logs", logs[-1], "debug.log"), errors="replace").read()
    line = next((l for l in text.splitlines() if f":{MODULE}:{task}" in l and "konanc " in l), None)
    if line is None:
        sys.exit(f"no konanc command for {task} in build/logs/{logs[-1]}/debug.log")
    args = line.split("konanc ", 1)[1].split(" -")
    args = [args[0]] + ["-" + a for a in args[1:]]
    target = next(a.split("=", 1)[1] for a in args if a.startswith("-target="))
    libraries = [a.split("=", 1)[1].strip() for a in args if a.startswith("-library=")]
    libraries = [l for l in libraries if not any(t in l for t in TEST_ONLY)]
    return target, libraries


def link_framework(platform, ver):
    target, libraries = link_command(platform)
    main = next(l for l in libraries if l.endswith(f"/{MODULE}.klib"))
    exported = [l for l in libraries if os.path.basename(l)[:-len(".klib")] in EXPORTED]
    out_dir = os.path.join(OUT, "frameworks", platform)
    shutil.rmtree(out_dir, ignore_errors=True)
    os.makedirs(out_dir)
    cmd = [konanc(), "-produce=framework", f"-target={target}", "-opt",
           f"-Xinclude={main}", f"-output={os.path.join(out_dir, FRAMEWORK)}",
           f"-Xbinary=bundleId=io.github.yuroyami.kiteplayer.{FRAMEWORK}",
           f"-Xbinary=bundleShortVersionString={ver}", f"-Xbinary=bundleVersion={ver}",
           "-Xexpect-actual-classes"]
    cmd += [f"-library={l}" for l in libraries if l != main]
    cmd += [f"-Xexport-library={l}" for l in exported if l != main]
    run(cmd, cwd=ROOT)
    framework = os.path.join(out_dir, FRAMEWORK + ".framework")
    # A macOS framework keeps its resources under Versions/A/Resources; iOS keeps them flat.
    resources = os.path.join(framework, "Resources") if platform.startswith("macos") else framework
    with open(os.path.join(resources, "PrivacyInfo.xcprivacy"), "wb") as f:
        plistlib.dump(PRIVACY, f)
    return framework


SWIFT_KEYWORDS = {"internal", "default", "public", "private", "class", "struct", "enum", "case", "switch",
                  "where", "import", "init", "self", "func", "let", "var", "protocol", "return", "static"}


def case_name(kotlin):
    name = kotlin[0].lower() + kotlin[1:]
    return f"`{name}`" if name in SWIFT_KEYWORDS else name


def swift_enum(name, doc, header, prefix, separator):
    """One Swift enum whose cases are the Kotlin subclasses named prefix + separator + case."""
    pattern = re.escape(prefix + separator) + r"([A-Z][A-Za-z0-9]*)"
    cases = sorted(set(re.findall(r'swift_name\("' + pattern + r'"\)', header)))
    kotlin = lambda case: f"KitePlayerKit.{prefix}{separator}{case}"
    lines = [f"/// {doc}", "///", f"/// Each case carries the Kotlin value, whose properties hold the details.",
             f"public enum {name} {{"]
    lines += [f"    case {case_name(c)}({kotlin(c)})" for c in cases]
    lines += [f"    /// A {prefix} subclass newer than this package.", "    case unknown(AnyObject)", "",
              f"    /// The Swift case of a Kotlin {prefix}.", "    public init(_ value: AnyObject) {",
              "        switch value {"]
    lines += [f"        case let value as {kotlin(c)}: self = .{case_name(c)}(value)" for c in cases]
    lines += ["        default: self = .unknown(value)", "        }", "    }", "}", ""]
    return "\n".join(lines), len(cases)


def write_enums(header_path):
    header = open(header_path).read()
    parts = ["// Generated by scripts/build-xcframework.py from the KitePlayerKit header. Do not edit.", "",
             "import KitePlayerKit", ""]
    for name, doc, prefix, separator in [
        ("PlayerError", "Why playback stopped, from Kotlin's `PlaybackError`.", "PlaybackError", "."),
        ("PlayerWarning", "Something that went wrong while playback went on, from Kotlin's `PlaybackWarning`.",
         "PlaybackWarning", "."),
        ("PlayerEvent", "Something that happened once, from Kotlin's `PlayerEvent`.", "PlayerEvent", ""),
    ]:
        text, count = swift_enum(name, doc, header, prefix, separator)
        if count == 0:
            sys.exit(f"no {prefix} subclasses in {header_path}")
        parts.append(text)
    os.makedirs(os.path.dirname(ENUMS), exist_ok=True)
    with open(ENUMS, "w") as f:
        f.write("\n".join(parts))
    print(f"wrote {os.path.relpath(ENUMS, ROOT)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("-p", "--platform", action="append", choices=PLATFORMS)
    parser.add_argument("--zip", action="store_true", help="also write the release zip and print its checksum")
    options = parser.parse_args()
    platforms = options.platform or PLATFORMS
    ver = version()
    frameworks = [link_framework(p, ver) for p in platforms]
    write_enums(os.path.join(frameworks[-1], "Headers", FRAMEWORK + ".h"))
    xcframework = os.path.join(OUT, FRAMEWORK + ".xcframework")
    shutil.rmtree(xcframework, ignore_errors=True)
    cmd = ["xcodebuild", "-create-xcframework", "-output", xcframework]
    for framework in frameworks:
        cmd += ["-framework", framework]
        dsym = framework + ".dSYM"
        if os.path.isdir(dsym):
            cmd += ["-debug-symbols", dsym]
    run(cmd)
    print(f"wrote {os.path.relpath(xcframework, ROOT)}")
    if options.zip:
        archive = os.path.join(OUT, f"{FRAMEWORK}-{ver}.xcframework.zip")
        if os.path.exists(archive):
            os.remove(archive)
        run(["ditto", "-c", "-k", "--sequesterRsrc", "--keepParent", xcframework, archive])
        checksum = subprocess.run(["swift", "package", "compute-checksum", archive],
                                  check=True, capture_output=True, text=True, cwd=ROOT).stdout.strip()
        print(f"wrote {os.path.relpath(archive, ROOT)} ({os.path.getsize(archive)} bytes)")
        print(f"checksum {checksum}")
        # Package.swift points at the release asset of this version, so it moves with the zip.
        manifest = os.path.join(ROOT, "Package.swift")
        text = open(manifest).read()
        text = re.sub(r'^let version = ".*"$', f'let version = "{ver}"', text, flags=re.M)
        text = re.sub(r'^let checksum = ".*"$', f'let checksum = "{checksum}"', text, flags=re.M)
        with open(manifest, "w") as f:
            f.write(text)
        print("updated Package.swift; attach the zip to the GitHub release of this version")


if __name__ == "__main__":
    main()
