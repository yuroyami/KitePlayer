#!/usr/bin/env python3
"""Puts the keep rules of each module into its Android archive in Maven Local, as `proguard.txt` (#1927).

The Kotlin Toolchain (0.15.0) writes an AAR with the manifest and `libs/<module>-jvm.jar` alone. The rules are in that
jar, under META-INF/proguard, and the Android Gradle Plugin does not look for them there: it reads `proguard.txt` of the
archive. So a shrunk app got none of them. This writes the file and corrects the size and the checksums that the Gradle
metadata states. An archive that has the file already is left as it is. The date of the new entry is fixed, so two builds
give the same bytes. Delete this once the toolchain writes the file itself.

scripts/publish-local.sh runs it after each publish.

  scripts/android-keep-rules.py kiteplayer-core kiteplayer-network
  scripts/android-keep-rules.py --check     every archive of this version whose jar has rules holds them

KITEPLAYER_POM_REPOSITORY names another local Maven repository than ~/.m2/repository.
"""

import hashlib
import io
import json
import os
import re
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
REPOSITORY = Path(os.environ.get("KITEPLAYER_POM_REPOSITORY") or Path.home() / ".m2/repository") / "io/github/yuroyami"
NAME = "proguard.txt"
DATE = (1980, 1, 1, 0, 0, 0)


def version():
    text = (ROOT / "library.module-template.yaml").read_text(encoding="utf-8")
    return re.search(r"^    version:\s*(\S+)", text, re.M).group(1)


def rules(archive):
    """The keep rules inside the jars of [archive], each file with a line that names it, or nothing."""
    parts = []
    for name in sorted(archive.namelist()):
        if name != "classes.jar" and not re.fullmatch(r"libs/[^/]+\.jar", name):
            continue
        with zipfile.ZipFile(io.BytesIO(archive.read(name))) as jar:
            for entry in sorted(jar.namelist()):
                if re.fullmatch(r"META-INF/proguard/[^/]+", entry):
                    parts.append(f"# {entry}\n{jar.read(entry).decode('utf-8').strip()}\n")
    return "\n".join(parts)


def add(path):
    """Whether [path] had to change. The entries that it has keep their bytes and their dates."""
    with zipfile.ZipFile(path) as archive:
        if NAME in archive.namelist():
            return False
        text = rules(archive)
        if not text:
            return False
        fresh = path.with_name(path.name + ".new")
        with zipfile.ZipFile(fresh, "w") as out:
            for info in archive.infolist():
                out.writestr(info, archive.read(info), info.compress_type)
            entry = zipfile.ZipInfo(NAME, DATE)
            entry.compress_type = zipfile.ZIP_DEFLATED
            entry.external_attr = 0o644 << 16
            out.writestr(entry, text)
    os.replace(fresh, path)
    return True


def files_of(metadata, path):
    return [file for variant in metadata["variants"] for file in variant.get("files", []) if file["url"] == path.name]


def restate(path):
    """Corrects what the Gradle metadata beside [path] says about it."""
    module = path.with_suffix(".module")
    if not module.exists():
        return
    text = module.read_text(encoding="utf-8")
    data = path.read_bytes()
    stated = {(key, file[key]) for file in files_of(json.loads(text), path) for key in file if key not in ("name", "url")}
    for key, old in stated:
        new = len(data) if key == "size" else hashlib.new(key, data).hexdigest()
        pattern = rf'("{key}"\s*:\s*){re.escape(json.dumps(old))}(?=\s*[,}}\n])'
        text, count = re.subn(pattern, lambda found: found.group(1) + json.dumps(new), text)
        if not count:
            sys.exit(f"{module}: no {key} of {old}")
    module.write_text(text, encoding="utf-8")


def wrong(path):
    with zipfile.ZipFile(path) as archive:
        text = rules(archive)
        held = archive.read(NAME).decode("utf-8") if NAME in archive.namelist() else ""
    if text != held:
        yield f"{path.name}: {NAME} is not the keep rules of its jar. Run scripts/android-keep-rules.py"
    module = path.with_suffix(".module")
    data = path.read_bytes()
    for file in files_of(json.loads(module.read_text(encoding="utf-8")), path) if module.exists() else []:
        for key, value in file.items():
            if key in ("name", "url"):
                continue
            real = len(data) if key == "size" else hashlib.new(key, data).hexdigest()
            if value != real:
                yield f"{module.name}: {key} is {value}, and the archive has {real}"


def archive_of(module, release):
    return REPOSITORY / f"{module}-android" / release / f"{module}-android-{release}.aar"


def main():
    release = version()
    if sys.argv[1:] == ["--check"]:
        archives = sorted(REPOSITORY.glob(f"kiteplayer*-android/{release}/*-{release}.aar"))
        if not archives:
            sys.exit(f"no Android archive of {release} in {REPOSITORY}")
        found = [line for path in archives for line in wrong(path)]
        if found:
            sys.exit("\n".join(found))
        with_rules = sum(1 for path in archives if NAME in zipfile.ZipFile(path).namelist())
        print(f"android-keep-rules.py: {len(archives)} Android archives, {with_rules} with keep rules")
        return
    for module in sys.argv[1:]:
        path = archive_of(module, release)
        if path.exists() and add(path):
            restate(path)
            print(f"{path.name}: its keep rules are in {NAME} now")


if __name__ == "__main__":
    main()
