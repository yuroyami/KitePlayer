#!/usr/bin/env python3
"""Puts a release on Maven Central as one deployment, from the files that Maven Local holds (#1922).

    scripts/central-bundle.py check                          say whether Maven Local holds a whole release
    scripts/central-bundle.py pack OUT.zip --attested LIST   zip every file of LIST, signed
    scripts/central-bundle.py upload OUT.zip                 upload it, and wait until Central has checked it
    scripts/central-bundle.py publish ID                     release a checked deployment, and wait for it
    scripts/central-bundle.py drop ID                        delete a deployment that will not be released

One deployment holds every module, so Maven Central publishes all of them or none. LIST is what
scripts/attestation-subjects.sh maven wrote for the build that was attested. `pack` compares each file
with it, both ways, and stops at any difference, so the upload holds the attested bytes. It also stops when
a module lacks a file that a release has, or holds one of the older format, and at a -dev version.

`pack` signs with KOTLIN_TOOLCHAIN_SIGNING_KEY and KOTLIN_TOOLCHAIN_SIGNING_KEY_PASSPHRASE. The other
commands read a Central Portal user token from KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_USERNAME and
KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_PASSWORD. KITEPLAYER_POM_REPOSITORY names another local Maven
repository than ~/.m2/repository. In GitHub Actions, `upload` writes `deployment=<id>` to GITHUB_OUTPUT.
"""
import argparse
import base64
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import uuid
import zipfile

ROOT = Path(__file__).resolve().parents[1]
PORTAL = os.environ.get("KITEPLAYER_CENTRAL_PORTAL", "https://central.sonatype.com/api/v1/publisher")
CHECKSUMS = ("md5", "sha1", "sha256", "sha512")
# So many status requests in a row can fail before the wait gives up.
MAX_FAILED_REQUESTS = 20
# What a request can throw while Central goes on: a lost connection, an answer cut in the middle, a page that is not JSON.
PASSING = (OSError, http.client.HTTPException, ValueError)
DEPLOYMENTS = "https://central.sonatype.com/publishing/deployments"


def version(local=False):
    """The version of library.module-template.yaml. One between two releases is refused, but for a [local] check (#1265)."""
    found = next(line.split(":", 1)[1].strip() for line in (ROOT / "library.module-template.yaml").read_text().splitlines()
                 if line.startswith("    version:"))
    if found.endswith("-dev") and not local:
        sys.exit(f"{found} is the version of a local build, not of a release")
    return found


def platforms(module):
    """The platforms of a module, or nothing for one with a single jar of its own."""
    text = (ROOT / module / "module.yaml").read_text()
    inline = re.search(r"^[ \t]+platforms:[ \t]*\[([^\]]*)\]", text, re.M)
    if inline:
        return {name.strip() for name in inline.group(1).split(",") if name.strip()}
    listed = re.search(r"^\s+platforms:\s*\n((?:\s+-\s+\w+\s*\n)+)", text, re.M)
    return set(re.findall(r"-\s+(\w+)", listed.group(1))) if listed else set()


def misfits(modules, release, paths):
    """What [paths] lack of a release of [modules], and what they hold beside it."""
    wanted, allowed = set(), {}
    beside = {".pom", ".module", "-sources.jar", "-javadoc.jar", "-kotlin-tooling-metadata.json"}
    for module in modules:
        names = platforms(module)
        main = {}
        if not names:
            main[module] = ".jar"
        if names - {"jvm", "android"}:
            main[module] = ".kar.xz"
        if "jvm" in names:
            main[f"{module}-jvm"] = ".jar"
        if "android" in names:
            main[f"{module}-android"] = ".aar"
        for artifact, extension in main.items():
            allowed[artifact] = beside | {extension}
            wanted |= {(artifact, extension), (artifact, ".pom")}
        # The root of a module with no Kotlin Archive holds the metadata jar of the older format.
        allowed.setdefault(module, beside | {".jar"})
        wanted.add((module, ".pom"))
    have = set()
    for path in paths:
        artifact, _, file = path.split("/")[-3:]
        suffix = file.removeprefix(f"{artifact}-{release}")
        have.add((artifact, suffix))
        if suffix not in allowed.get(artifact, ()):
            yield f"{path}: no file of a release"
    for artifact, suffix in sorted(wanted - have):
        yield f"{artifact}-{release}{suffix}: missing"


def read_list(text):
    """The `<sha256>  <path>` lines of [text] as path to digest."""
    return {path: digest for digest, path in (line.split("  ", 1) for line in text.splitlines() if line.strip())}


def sign(files, target):
    """Writes `<number>.asc` into [target] for each of [files], in a GnuPG home that is thrown away."""
    key = os.environ.get("KOTLIN_TOOLCHAIN_SIGNING_KEY")
    if not key:
        sys.exit("KOTLIN_TOOLCHAIN_SIGNING_KEY is not set; every file of a release is signed")
    passphrase = os.environ.get("KOTLIN_TOOLCHAIN_SIGNING_KEY_PASSPHRASE", "").encode()
    # A short path of its own: the socket of gpg-agent lives there, and macOS allows about 100 characters.
    with tempfile.TemporaryDirectory(dir="/tmp", ignore_cleanup_errors=True) as home:
        os.chmod(home, 0o700)
        env = dict(os.environ, GNUPGHOME=home)
        try:
            subprocess.run(["gpg", "--batch", "--quiet", "--pinentry-mode", "loopback", "--passphrase-fd", "0", "--import",
                            _write(Path(home) / "key.asc", key)], input=passphrase, env=env, check=True)
            for number, file in enumerate(files):
                subprocess.run(["gpg", "--batch", "--quiet", "--yes", "--pinentry-mode", "loopback", "--passphrase-fd", "0",
                                "--armor", "--detach-sign", "--output", str(target / f"{number}.asc"), str(file)],
                               input=passphrase, env=env, check=True)
        finally:
            subprocess.run(["gpgconf", "--kill", "gpg-agent"], env=env, check=False)


def _write(path, text):
    path.touch(mode=0o600)
    path.write_text(text)
    return str(path)


def listed_here():
    """The files that Maven Local holds, as path to digest."""
    return read_list(subprocess.run([str(ROOT / "scripts/attestation-subjects.sh"), "maven"], check=True,
                                    stdout=subprocess.PIPE, text=True).stdout)


def check(release, paths):
    modules = subprocess.run([str(ROOT / "scripts/published-modules.sh")], check=True, stdout=subprocess.PIPE, text=True).stdout.split()
    wrong = list(misfits(modules, release, paths))
    if wrong:
        print("\n".join(wrong), file=sys.stderr)
        sys.exit("Maven Local does not hold a whole release and nothing else; empty its kiteplayer folders and run "
                 "scripts/publish-local.sh")
    return modules


def pack(output, attested):
    release = version()
    repository = Path(os.environ.get("KITEPLAYER_POM_REPOSITORY") or Path.home() / ".m2/repository")
    wanted = read_list(attested.read_text())
    here = listed_here()
    different = sorted(path for path in wanted.keys() | here.keys() if wanted.get(path) != here.get(path))
    if different:
        for path in different:
            why = "not attested" if path not in wanted else "missing here" if path not in here else "other bytes"
            print(f"{path}: {why}", file=sys.stderr)
        sys.exit("Maven Local does not hold the attested files; nothing was packed")
    modules = check(release, wanted)

    output.parent.mkdir(parents=True, exist_ok=True)
    names = sorted(wanted)
    # A zip under its own name is always whole.
    partial = output.with_name(output.name + ".partial")
    with tempfile.TemporaryDirectory() as signatures:
        sign([repository / name for name in names], Path(signatures))
        with zipfile.ZipFile(partial, "w", zipfile.ZIP_DEFLATED) as bundle:
            for number, name in enumerate(names):
                data = (repository / name).read_bytes()
                if hashlib.sha256(data).hexdigest() != wanted[name]:
                    sys.exit(f"{name} changed while it was packed")
                bundle.writestr(name, data)
                bundle.write(Path(signatures) / f"{number}.asc", f"{name}.asc")
                for algorithm in CHECKSUMS:
                    bundle.writestr(f"{name}.{algorithm}", hashlib.new(algorithm, data).hexdigest())
    partial.replace(output)
    print(f"Wrote {output}: {len(modules)} modules, {len(names)} files, {output.stat().st_size} bytes")


def call(path, method="POST", data=b"", headers=None, timeout=120):
    user = os.environ.get("KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_USERNAME")
    password = os.environ.get("KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_PASSWORD")
    if not user or not password:
        sys.exit("KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_USERNAME and _PASSWORD must hold a Central Portal user token")
    token = base64.b64encode(f"{user}:{password}".encode()).decode()
    request = urllib.request.Request(f"{PORTAL}/{path}", data=data if method == "POST" else None, method=method,
                                     headers={"Authorization": f"Bearer {token}", **(headers or {})})
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return response.read().decode()


def reason(error):
    """The error, with what Central said about it."""
    said = error.read().decode(errors="replace").strip() if isinstance(error, urllib.error.HTTPError) else ""
    return f"{error}: {said}" if said else str(error) or type(error).__name__


def publish(deployment, interval):
    """Asks for the release until the deployment is on its way. An answer that got lost is no failure by itself."""
    for attempt in range(3):
        try:
            call(f"deployment/{deployment}")
        except PASSING as error:
            print(f"The release request failed: {reason(error)}. Asking Central for the state", flush=True)
            time.sleep(interval)
            if wait(deployment, ("PUBLISHING", "PUBLISHED", "VALIDATED"), interval) == "VALIDATED":
                continue
            return
        wait(deployment, ("PUBLISHING", "PUBLISHED"), interval)
        return
    sys.exit(f"Central took no release request for deployment {deployment}. It is checked and not public: "
             f"release it at {DEPLOYMENTS}, or run scripts/central-bundle.py publish {deployment}")


def wait(deployment, wanted, interval):
    """Waits for one of the states in [wanted]. A failed request is repeated: the deployment goes on without it."""
    failed, last, end = 0, None, time.monotonic() + 3600
    while time.monotonic() < end:
        try:
            state = json.loads(call(f"status?id={deployment}"))
            failed = 0
        except PASSING as error:
            failed += 1
            refused = isinstance(error, urllib.error.HTTPError) and error.code < 500 and error.code != 429
            if refused or failed == MAX_FAILED_REQUESTS:
                sys.exit(f"Central has deployment {deployment}, but its state is unknown: {reason(error)}\n"
                         f"Look at {DEPLOYMENTS} before another upload")
            time.sleep(interval * min(failed, 5))
            continue
        current = state.get("deploymentState")
        if current != last:
            print(f"Deployment {deployment}: {current}", flush=True)
        last = current
        if current in wanted:
            return current
        if current == "FAILED":
            sys.exit(f"Central rejected deployment {deployment}: {json.dumps(state.get('errors'), indent=2)}\n"
                     f"Delete it with scripts/central-bundle.py drop {deployment}, and upload again")
        time.sleep(interval)
    sys.exit(f"deployment {deployment} did not reach {' or '.join(wanted)} within an hour. "
             f"Look at {DEPLOYMENTS} before another upload")


def upload(bundle, interval):
    release = version()
    boundary = uuid.uuid4().hex
    body = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"bundle\"; filename=\"bundle.zip\"\r\n"
            "Content-Type: application/octet-stream\r\n\r\n").encode() + bundle.read_bytes() + f"\r\n--{boundary}--\r\n".encode()
    try:
        deployment = call(f"upload?publishingType=USER_MANAGED&name=kiteplayer-{release}", data=body,
                          headers={"Content-Type": f"multipart/form-data; boundary={boundary}"}, timeout=1800).strip()
    except PASSING as error:
        sys.exit(f"The upload failed: {reason(error)}\nCentral may have taken the file all the same. Look at {DEPLOYMENTS} "
                 "before another upload, and delete a deployment that should not stay")
    print(f"Uploaded; deployment {deployment}", flush=True)
    if "GITHUB_OUTPUT" in os.environ:
        with open(os.environ["GITHUB_OUTPUT"], "a") as output:
            output.write(f"deployment={deployment}\n")
    wait(deployment, ("VALIDATED",), interval)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--interval", type=float, default=20, help="seconds between two status requests")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("check")
    packing = commands.add_parser("pack")
    packing.add_argument("output", type=Path)
    packing.add_argument("--attested", type=Path, required=True)
    commands.add_parser("upload").add_argument("bundle", type=Path)
    commands.add_parser("publish").add_argument("deployment")
    commands.add_parser("drop").add_argument("deployment")
    args = parser.parse_args()
    if args.command == "check":
        print(f"Maven Local holds a whole release of {len(check(version(local=True), listed_here()))} modules")
    elif args.command == "pack":
        pack(args.output, args.attested)
    elif args.command == "upload":
        upload(args.bundle, args.interval)
    elif args.command == "publish":
        publish(args.deployment, args.interval)
    else:
        call(f"deployment/{args.deployment}", method="DELETE")
        print(f"Dropped deployment {args.deployment}")


if __name__ == "__main__":
    main()
