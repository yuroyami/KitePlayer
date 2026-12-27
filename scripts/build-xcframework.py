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

The release zip holds every platform, so --zip refuses -p.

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
import zipfile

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

# The entries docs/setup.md asks every app to declare (ITMS-91053), carried by the framework.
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


# The licence texts of what the framework links, by their folder under Licenses/ in each framework.
# The folder kiteffmpeg holds the texts that the kiteffmpeg-jvm jar of Maven Central carries.
LICENSES = {
    "kiteplayer": ["LICENSE", "NOTICE"],
    "kiteffmpeg": ["kiteplayer-swift/licenses/kiteffmpeg/*"],
    "kiteplayer-libass": ["kiteplayer-libass/resources@jvm/META-INF/licenses/kiteplayer-libass/*-[CF]*"],
    "kiteplayer-output": ["kiteplayer-output/resources@android/META-INF/licenses/kiteplayer-output/*"],
    "kiteplayer-subtitles": ["kiteplayer-subtitles/resources@jvm/META-INF/licenses/kiteplayer-subtitles/*"],
}
# What a release zip must hold in every framework, or --zip fails (#1136).
REQUIRED_LICENSES = [
    "kiteplayer/LICENSE", "kiteplayer/NOTICE", "kiteffmpeg/COPYING.LGPLv2.1", "kiteffmpeg/COPYING.lame",
    "kiteffmpeg/COPYING.dav1d", "kiteffmpeg/COPYING.opus", "kiteffmpeg/COPYING.libvpx",
    "kiteplayer-libass/fribidi-COPYING", "kiteplayer-libass/libass-COPYING", "kiteplayer-libass/harfbuzz-COPYING",
    "kiteplayer-libass/freetype-FTL.TXT",
]


def run(cmd, **kw):
    print("+", " ".join(cmd[:6]) + (" ..." if len(cmd) > 6 else ""), flush=True)
    subprocess.run(cmd, check=True, **kw)


def version():
    text = open(os.path.join(ROOT, "library.module-template.yaml")).read()
    match = re.search(r"^\s+version:\s*([0-9][^\s#]*)", text, re.M)
    return match.group(1) if match else "0.0.0"


def bundle_version(ver):
    """The version for Info.plist, where Apple takes digits and dots only."""
    return ver.partition("-")[0]


def kotlin_version():
    """The Kotlin version of this repository, which kiteplayer.module-template.yaml sets."""
    text = open(os.path.join(ROOT, "kiteplayer.module-template.yaml")).read()
    match = re.search(r"^  kotlin:\n(?:    .*\n)*?    version:\s*([0-9][^\s#]*)", text, re.M)
    if not match:
        sys.exit("kiteplayer.module-template.yaml sets no Kotlin version")
    return match.group(1)


def konanc():
    found = sorted(glob.glob(os.path.expanduser(
        "~/Library/Caches/JetBrains/Kotlin/extract.cache/*kotlin-native-prebuilt-*-macos-aarch64*.d/bin/konanc")))
    # The one the toolchain uses for this repository's Kotlin version. The cache can hold others.
    wanted = [f for f in found if f"prebuilt-{kotlin_version()}-" in f]
    if not wanted:
        sys.exit(f"no Kotlin/Native {kotlin_version()} compiler found; run ./kotlin build once first")
    return wanted[-1]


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


def write_licenses(resources):
    """Copies the licence texts into a framework, so an app that embeds it carries them too."""
    for folder, patterns in LICENSES.items():
        target = os.path.join(resources, "Licenses", folder)
        os.makedirs(target, exist_ok=True)
        for pattern in patterns:
            files = [f for f in sorted(glob.glob(os.path.join(ROOT, pattern))) if "libiconv" not in f]
            if not files:
                sys.exit(f"no licence text matches {pattern}")
            for file in files:
                shutil.copyfile(file, os.path.join(target, os.path.basename(file)))


def missing_licenses(names):
    """What a zip with these entry names lacks: each framework needs every text of REQUIRED_LICENSES."""
    frameworks = {m.group(1) for n in names for m in [re.match(r"(.*?/" + FRAMEWORK + r"\.framework)/", n)] if m}
    if not frameworks:
        return ["any framework"]
    return [f"{framework}: {text}" for framework in sorted(frameworks) for text in REQUIRED_LICENSES
            if not any(n.startswith(framework + "/") and n.endswith("/Licenses/" + text) for n in names)]


def write_zip(folder, archive):
    """Zips folder with sorted names and one fixed date, so the same files give the same bytes.

    ditto writes the date of each file, and every link writes new files. The checksum in Package.swift
    would then be wrong for each zip that another machine makes (#1087).
    """
    parent = os.path.dirname(folder)
    with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as packed:
        for root, dirs, files in os.walk(folder):
            dirs.sort()
            # A macOS framework names its current version through links to folders and files.
            links = [d for d in dirs if os.path.islink(os.path.join(root, d))]
            for name in sorted(files + links):
                path = os.path.join(root, name)
                entry = zipfile.ZipInfo(os.path.relpath(path, parent), (1980, 1, 1, 0, 0, 0))
                entry.create_system = 3  # Unix, so the modes and the links count.
                if os.path.islink(path):
                    entry.external_attr = 0o120755 << 16
                    packed.writestr(entry, os.readlink(path))
                else:
                    entry.external_attr = (0o100755 if os.access(path, os.X_OK) else 0o100644) << 16
                    entry.compress_type = zipfile.ZIP_DEFLATED
                    with open(path, "rb") as data:
                        packed.writestr(entry, data.read())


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
           f"-Xbinary=bundleShortVersionString={bundle_version(ver)}", f"-Xbinary=bundleVersion={bundle_version(ver)}",
           # The klibs carry their KDoc (settings@native of library.module-template.yaml). Without the
           # flag here too, the header has none, and Xcode shows no help (#1209).
           "-Xexport-kdoc", "-Xexpect-actual-classes"]
    cmd += [f"-library={l}" for l in libraries if l != main]
    cmd += [f"-Xexport-library={l}" for l in exported if l != main]
    run(cmd, cwd=ROOT)
    framework = os.path.join(out_dir, FRAMEWORK + ".framework")
    # A macOS framework keeps its resources under Versions/A/Resources; iOS keeps them flat.
    resources = os.path.join(framework, "Resources") if platform.startswith("macos") else framework
    with open(os.path.join(resources, "PrivacyInfo.xcprivacy"), "wb") as f:
        plistlib.dump(PRIVACY, f)
    write_licenses(resources)
    return framework


def check_kdoc(header_path):
    """Stops when the header lacks the KDoc of KitePlayer, of which it looks for the first long line."""
    source = os.path.join(ROOT, "kiteplayer-core", "src", "io", "github", "yuroyami", "kiteplayer", "KitePlayer.kt")
    text = open(source).read()
    block = re.findall(r"/\*\*(.*?)\*/", text[:re.search(r"^public class KitePlayer\b", text, re.M).start()], re.S)[-1]
    first = next(line.strip(" *") for line in block.splitlines() if len(line) > 60)
    if first not in open(header_path).read():
        sys.exit(f"{os.path.relpath(header_path, ROOT)} has no KDoc: it lacks {first!r}")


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
             f"public enum {name}: @unchecked Sendable {{"]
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
        ("KitePlayerEvent", "Something that happened once, from Kotlin's `PlayerEvent`.", "PlayerEvent", ""),
    ]:
        text, count = swift_enum(name, doc, header, prefix, separator)
        if count == 0:
            sys.exit(f"no {prefix} subclasses in {header_path}")
        parts.append(text)
    os.makedirs(os.path.dirname(ENUMS), exist_ok=True)
    with open(ENUMS, "w") as f:
        f.write("\n".join(parts))
    print(f"wrote {os.path.relpath(ENUMS, ROOT)}")


# The waiting calls of the Kotlin player that the Swift layer has no form of. Swift can still await them
# on `player.kotlin`, where a failure is an NSError and a cancelled task cancels nothing (#1252).
UNWRAPPED = {
    "attachRendererAndAwait",  # The views attach.
    "awaitClose",  # close() waits.
    "readPlaylistEntries",
    "scanAudio",
}


def check_wrappers():
    """Fails when KitePlayer has a suspend call that neither KiteSwift nor UNWRAPPED names."""
    player = open(os.path.join(ROOT, "kiteplayer-core/src/io/github/yuroyami/kiteplayer/KitePlayer.kt")).read()
    bridge = open(os.path.join(ROOT, "kiteplayer-swift/src/io/github/yuroyami/kiteplayer/swift/KiteSwift.kt")).read()
    calls = set(re.findall(r"^    public suspend fun (\w+)", player, re.M))
    missing = sorted(c for c in calls - UNWRAPPED if not re.search(rf"\bplayer\.{c}\(", bridge))
    stale = sorted(UNWRAPPED - calls)
    if missing or stale:
        sys.exit("\n".join(
            [f"KitePlayer.{c} has no Swift form: add it to KiteSwift.kt and to swift/Sources/KitePlayer/Calls.swift"
             for c in missing] + [f"KitePlayer.{c} is gone: take it out of UNWRAPPED" for c in stale]))


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("-p", "--platform", action="append", choices=PLATFORMS)
    parser.add_argument("--zip", action="store_true", help="also write the release zip and print its checksum")
    options = parser.parse_args()
    if options.zip and options.platform:
        parser.error("--zip makes the release zip, which holds every platform, so it takes no -p")
    platforms = options.platform or PLATFORMS
    check_wrappers()
    ver = version()
    frameworks = [link_framework(p, ver) for p in platforms]
    header = os.path.join(frameworks[-1], "Headers", FRAMEWORK + ".h")
    check_kdoc(header)
    write_enums(header)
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
        write_zip(xcframework, archive)
        with zipfile.ZipFile(archive) as packed:
            missing = missing_licenses(packed.namelist())
        if missing:
            os.remove(archive)
            sys.exit("the zip lacks licence texts:\n  " + "\n  ".join(missing))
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
