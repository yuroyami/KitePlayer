#!/usr/bin/env python3
"""Puts a release on Maven Central as one deployment, from the files that Maven Local holds (#1922).

    scripts/central-bundle.py pack OUT.zip --attested LIST   zip every file of LIST, signed
    scripts/central-bundle.py upload OUT.zip                 upload it, and wait until Central has checked it
    scripts/central-bundle.py publish ID                     release a checked deployment, and wait for it
    scripts/central-bundle.py drop ID                        delete a deployment that will not be released

One deployment holds every module, so Maven Central publishes all of them or none. LIST is what
scripts/attestation-subjects.sh maven wrote for the build that was attested. `pack` compares each file
with it, both ways, and stops at the first difference, so the upload holds the attested bytes.

`pack` signs with KOTLIN_TOOLCHAIN_SIGNING_KEY and KOTLIN_TOOLCHAIN_SIGNING_KEY_PASSPHRASE. The other
commands read a Central Portal user token from KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_USERNAME and
KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_PASSWORD. KITEPLAYER_POM_REPOSITORY names another local Maven
repository than ~/.m2/repository. In GitHub Actions, `upload` writes `deployment=<id>` to GITHUB_OUTPUT.
"""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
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


def pack(output, attested):
    repository = Path(os.environ.get("KITEPLAYER_POM_REPOSITORY") or Path.home() / ".m2/repository")
    wanted = read_list(attested.read_text())
    here = read_list(subprocess.run([str(ROOT / "scripts/attestation-subjects.sh"), "maven"], check=True,
                                    stdout=subprocess.PIPE, text=True).stdout)
    different = sorted(path for path in wanted.keys() | here.keys() if wanted.get(path) != here.get(path))
    if different:
        for path in different:
            why = "not attested" if path not in wanted else "missing here" if path not in here else "other bytes"
            print(f"{path}: {why}", file=sys.stderr)
        sys.exit("Maven Local does not hold the attested files; nothing was packed")
    modules = subprocess.run([str(ROOT / "scripts/published-modules.sh")], check=True, stdout=subprocess.PIPE, text=True).stdout.split()
    roots = {path.split("/")[-3] for path in wanted if path.endswith(".pom")}
    absent = sorted(set(modules) - roots)
    if absent:
        sys.exit(f"the attested files hold no POM of {', '.join(absent)}; nothing was packed")

    output.parent.mkdir(parents=True, exist_ok=True)
    names = sorted(wanted)
    with tempfile.TemporaryDirectory() as signatures:
        sign([repository / name for name in names], Path(signatures))
        with zipfile.ZipFile(output, "w", zipfile.ZIP_DEFLATED) as bundle:
            for number, name in enumerate(names):
                data = (repository / name).read_bytes()
                if hashlib.sha256(data).hexdigest() != wanted[name]:
                    sys.exit(f"{name} changed while it was packed")
                bundle.writestr(name, data)
                bundle.write(Path(signatures) / f"{number}.asc", f"{name}.asc")
                for algorithm in CHECKSUMS:
                    bundle.writestr(f"{name}.{algorithm}", hashlib.new(algorithm, data).hexdigest())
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


def wait(deployment, wanted, interval):
    """Waits for one of the states in [wanted]. A failed request is repeated: the deployment goes on without it."""
    failed, last, end = 0, None, time.monotonic() + 3600
    while time.monotonic() < end:
        try:
            state = json.loads(call(f"status?id={deployment}"))
            failed = 0
        except (urllib.error.URLError, TimeoutError, ConnectionError) as error:
            failed += 1
            refused = isinstance(error, urllib.error.HTTPError) and error.code < 500 and error.code != 429
            if refused or failed == MAX_FAILED_REQUESTS:
                sys.exit(f"Central has deployment {deployment}, but its state is unknown: {error}\n"
                         "Look at https://central.sonatype.com/publishing/deployments before another upload")
            time.sleep(interval * min(failed, 5))
            continue
        current = state.get("deploymentState")
        if current != last:
            print(f"Deployment {deployment}: {current}", flush=True)
        last = current
        if current in wanted:
            return
        if current == "FAILED":
            sys.exit(f"Central rejected deployment {deployment}: {json.dumps(state.get('errors'), indent=2)}")
        time.sleep(interval)
    sys.exit(f"deployment {deployment} did not reach {' or '.join(wanted)} within an hour")


def upload(bundle, interval):
    version = next(line.split(":", 1)[1].strip() for line in (ROOT / "library.module-template.yaml").read_text().splitlines()
                   if line.startswith("    version:"))
    boundary = uuid.uuid4().hex
    body = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"bundle\"; filename=\"bundle.zip\"\r\n"
            "Content-Type: application/octet-stream\r\n\r\n").encode() + bundle.read_bytes() + f"\r\n--{boundary}--\r\n".encode()
    deployment = call(f"upload?publishingType=USER_MANAGED&name=kiteplayer-{version}", data=body,
                      headers={"Content-Type": f"multipart/form-data; boundary={boundary}"}, timeout=1800).strip()
    print(f"Uploaded; deployment {deployment}", flush=True)
    if "GITHUB_OUTPUT" in os.environ:
        with open(os.environ["GITHUB_OUTPUT"], "a") as output:
            output.write(f"deployment={deployment}\n")
    wait(deployment, ("VALIDATED",), interval)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--interval", type=float, default=20, help="seconds between two status requests")
    commands = parser.add_subparsers(dest="command", required=True)
    packing = commands.add_parser("pack")
    packing.add_argument("output", type=Path)
    packing.add_argument("--attested", type=Path, required=True)
    commands.add_parser("upload").add_argument("bundle", type=Path)
    commands.add_parser("publish").add_argument("deployment")
    commands.add_parser("drop").add_argument("deployment")
    args = parser.parse_args()
    if args.command == "pack":
        pack(args.output, args.attested)
    elif args.command == "upload":
        upload(args.bundle, args.interval)
    elif args.command == "publish":
        call(f"deployment/{args.deployment}")
        wait(args.deployment, ("PUBLISHING", "PUBLISHED"), args.interval)
    else:
        call(f"deployment/{args.deployment}", method="DELETE")
        print(f"Dropped deployment {args.deployment}")


if __name__ == "__main__":
    main()
