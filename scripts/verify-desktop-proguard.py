#!/usr/bin/env python3
"""Shrinks a small desktop app with ProGuard, as the release tasks of Compose Desktop do, and runs it.

    scripts/verify-desktop-proguard.py [--keep-work]

The app (verification/desktop-proguard/Probe.java) opens a film over https with an ASS track. It must
play, and libass must draw the track. The script builds it three times:

- unshrunk, which shows that the app and this machine are fine;
- shrunk with the rules of docs/desktop-proguard.md and those of Compose Desktop, which must work;
- shrunk with those of Compose Desktop alone, which must fail, or this script sees no fault at all.

It needs a JDK 17 to 23 on JAVA_HOME or PATH, openssl, and testmedia/asssubbed.mkv from
scripts/testmedia.sh. ProGuard and the rules of Compose Desktop come from Maven Central, checked
against the hashes below.
"""
import functools
import hashlib
import http.server
import os
import re
import shutil
import ssl
import subprocess
import sys
import threading
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
WORK = ROOT / "build" / "desktop-proguard"
PAGE = ROOT / "docs" / "desktop-proguard.md"
CLIP = "asssubbed.mkv"
MODULE = "kiteplayer-sample-desktop"
EXECUTABLE = ROOT / f"build/tasks/_{MODULE}_executableJarJvm/{MODULE}-jvm-executable.jar"
MAVEN = "https://repo1.maven.org/maven2/"

# What Compose Desktop 1.13 runs, and what that needs to start.
TOOLS = {
    "com/guardsquare/proguard-base/7.8.0/proguard-base-7.8.0.jar": "8bb46ae9214166f93f5ff36918c0d896b94981c0f2d798d71b6f4c9664c54147",
    "com/guardsquare/proguard-core/9.2.0/proguard-core-9.2.0.jar": "485fff6cd365ffcd60a433b2108405dab44999901fab6be3197a797eeed1e989",
    "com/google/code/gson/gson/2.11.0/gson-2.11.0.jar": "57928d6e5a6edeb2abd3770a8f95ba44dce45f3b23b7a9dc2b309c581552a78b",
    "org/apache/logging/log4j/log4j-api/2.24.2/log4j-api-2.24.2.jar": "0ca3ecbd4c315bdd5f2ef6af127712df718c78334cce5bf6fb7b4aa17fdab126",
    "org/apache/logging/log4j/log4j-core/2.24.2/log4j-core-2.24.2.jar": "7a7b90db866c86a1093b3fde758ca28398ebb2a533da0d79a30cc0a78506b9df",
    "org/json/json/20231013/json-20231013.jar": "0f18192df289114e17aa1a0d0a7f8372cc9f5c7e4f7e39adcf8906fe714fa7d3",
}
COMPOSE_PLUGIN = (
    "org/jetbrains/compose/compose-gradle-plugin/1.13.0/compose-gradle-plugin-1.13.0.jar",
    "f949a82220be5efca5c591e1eec514a399246eeb0526ff91641bad966573f776",
)


def fetch(path, sha256):
    """The file at path on Maven Central, from the work folder when it is there."""
    kept = WORK / "tools" / path.rsplit("/", 1)[1]
    if not kept.is_file() or hashlib.sha256(kept.read_bytes()).hexdigest() != sha256:
        kept.parent.mkdir(parents=True, exist_ok=True)
        with urllib.request.urlopen(MAVEN + path, timeout=120) as answer:
            data = answer.read()
        found = hashlib.sha256(data).hexdigest()
        if found != sha256:
            sys.exit(f"{path} has the hash {found}, and not {sha256}")
        kept.write_bytes(data)
    return kept


def java_tool(name):
    home = os.environ.get("JAVA_HOME")
    return str(Path(home) / "bin" / name) if home else shutil.which(name) or sys.exit(f"no {name} here")


def java_home():
    said = subprocess.run([java_tool("java"), "-XshowSettings:properties", "-version"], capture_output=True, text=True)
    return Path(re.search(r"java\.home = (.+)", said.stderr).group(1))


def run(args, **more):
    done = subprocess.run([str(a) for a in args], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, **more)
    if done.returncode:
        sys.exit(f"{args[0]} failed:\n{done.stdout[-6000:]}")
    return done.stdout


def page_rules():
    """The rules a reader copies: every block of the page that is marked proguard."""
    blocks = re.findall(r"^```proguard\n(.*?)^```", PAGE.read_text(encoding="utf-8"), re.S | re.M)
    if not blocks:
        sys.exit(f"{PAGE.name} holds no rules")
    return "\n".join(blocks)


def certificate():
    """A certificate for localhost, and a trust store with it for the app."""
    key, cert, trust = WORK / "key.pem", WORK / "cert.pem", WORK / "trust.p12"
    trust.unlink(missing_ok=True)
    run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2", "-subj", "/CN=localhost",
         "-addext", "subjectAltName=DNS:localhost,IP:127.0.0.1", "-keyout", key, "-out", cert])
    run([java_tool("keytool"), "-importcert", "-noprompt", "-alias", "here", "-file", cert, "-keystore", trust,
         "-storetype", "PKCS12", "-storepass", "changeit"])
    return key, cert, trust


class Files(http.server.SimpleHTTPRequestHandler):
    """Files with byte ranges, which http.server alone does not serve."""

    def log_message(self, *_):
        pass

    def do_GET(self):
        path = Path(self.translate_path(self.path))
        if not path.is_file():
            return self.send_error(404)
        data = path.read_bytes()
        asked = re.fullmatch(r"bytes=(\d+)-(\d*)", self.headers.get("Range", ""))
        start = int(asked.group(1)) if asked else 0
        end = min(int(asked.group(2)), len(data) - 1) if asked and asked.group(2) else len(data) - 1
        self.send_response(206 if asked else 200)
        if asked:
            self.send_header("Content-Range", f"bytes {start}-{end}/{len(data)}")
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(end - start + 1))
        self.end_headers()
        try:
            self.wfile.write(data[start:end + 1])
        except OSError:
            pass  # The player closed the connection, as it may.


def serve(key, cert):
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), functools.partial(Files, directory=str(ROOT / "testmedia")))
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(cert, key)
    server.socket = context.wrap_socket(server.socket, server_side=True)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return f"https://localhost:{server.server_address[1]}/{CLIP}"


def shrink(jars, rules, out, tools):
    """Every jar of the app through ProGuard, one jar in and one jar out, as Compose Desktop does it."""
    shutil.rmtree(out, ignore_errors=True)
    out.mkdir(parents=True)
    lines = []
    for jar in jars:
        lines += [f"-injars '{jar}'", f"-outjars '{out / jar.name}'"]
    lines += [f"-libraryjars '{jmod}'(!**.jar;!module-info.class)" for jmod in sorted((java_home() / "jmods").glob("*.jmod"))]
    # What optimize.set(false) of the page writes. ProGuard's optimizer breaks the player and OkHttp.
    lines += ["-dontoptimize", "-keep public class Probe {", "    public static void main(java.lang.String[]);", "}"]
    config = out.with_suffix(".pro")
    config.write_text("\n".join(lines) + "\n" + rules, encoding="utf-8")
    log = run([java_tool("java"), "-Xmx3g", "-cp", os.pathsep.join(map(str, tools)), "proguard.ProGuard", "-include", config])
    out.with_suffix(".log").write_text(log, encoding="utf-8")
    return sorted(out.glob("*.jar"))


def play(jars, address, trust):
    """What the app says, as a dictionary."""
    args = [java_tool("java"), "-Djava.awt.headless=true", f"-Djavax.net.ssl.trustStore={trust}",
            "-Djavax.net.ssl.trustStoreType=PKCS12", "-Djavax.net.ssl.trustStorePassword=changeit",
            "-Dhttp.nonProxyHosts=localhost", "-cp", os.pathsep.join(map(str, jars)), "Probe", address]
    # A machine's own Java options may name another trust store.
    clean = {k: v for k, v in os.environ.items() if k not in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS")}
    try:
        done = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=180, env=clean)
        text = done.stdout
    except subprocess.TimeoutExpired as late:
        text = (late.stdout or b"").decode(errors="replace") + "\nthe app did not end"
    said = dict(line.split(" ", 1) for line in text.splitlines() if re.match(r"(position|typesetter|restored|refused) ", line))
    return said, text


def faults(said):
    wrong = []
    if int(said.get("position", 0)) < 1000:
        wrong.append("the https film did not play")
    if said.get("typesetter") != "io.github.yuroyami.kiteplayer.libass":
        wrong.append("libass did not draw the ASS track")
    # ProGuard drops the table of nested classes, so the name of the outer class stands before it.
    if said.get("refused", "").rpartition("$")[2] != "SourceUnavailable":
        wrong.append(f"the name of an error reads {said.get('refused')}")
    if said.get("restored") != "true":
        wrong.append(f"the saved playback reads back as: {said.get('restored')}")
    return wrong


def main():
    if not (ROOT / "testmedia" / CLIP).is_file():
        sys.exit(f"testmedia/{CLIP} is not here: run scripts/testmedia.sh")
    WORK.mkdir(parents=True, exist_ok=True)
    print("building the jars")
    run([ROOT / ("kotlin.bat" if os.name == "nt" else "kotlin"), "task", f":{MODULE}:executableJarJvm"], cwd=ROOT)
    libs = WORK / "libs"
    shutil.rmtree(libs, ignore_errors=True)
    libs.mkdir()
    with zipfile.ZipFile(EXECUTABLE) as whole:
        for name in whole.namelist():
            # The sample itself stays out: the app under test is Probe.
            if name.endswith(".jar") and "kiteplayer-sample" not in name:
                (libs / name.rsplit("/", 1)[1]).write_bytes(whole.read(name))
    jars = sorted(libs.glob("*.jar"))
    classes = WORK / "classes"
    shutil.rmtree(classes, ignore_errors=True)
    run([java_tool("javac"), "-proc:none", "-d", classes, "-cp", os.pathsep.join(map(str, jars)),
         ROOT / "verification/desktop-proguard/Probe.java"])
    app = libs / "app.jar"
    with zipfile.ZipFile(app, "w") as made:
        for file in classes.rglob("*.class"):
            made.write(file, file.relative_to(classes).as_posix())
    jars = [app, *jars]

    tools = [fetch(path, sha) for path, sha in TOOLS.items()] + sorted(libs.glob("kotlin-stdlib-[0-9]*.jar"))
    with zipfile.ZipFile(fetch(*COMPOSE_PLUGIN)) as plugin:
        compose = plugin.read("default-compose-desktop-rules.pro").decode()
    key, cert, trust = certificate()
    address = serve(key, cert)

    failed = False
    said, text = play(jars, address, trust)
    if faults(said):
        sys.exit(f"the app fails unshrunk: {faults(said)}\n{text[-4000:]}")
    print("unshrunk: plays")

    said, text = play(shrink(jars, compose + "\n" + page_rules(), WORK / "with-rules", tools), address, trust)
    if faults(said):
        failed = True
        print(f"with the rules of {PAGE.name}: {'; '.join(faults(said))}\n{text[-4000:]}")
    else:
        print(f"with the rules of {PAGE.name}: plays")

    # The warnings of OkHttp alone stop ProGuard, so the control lets them pass. It keeps nothing.
    said, text = play(shrink(jars, compose + "\n-ignorewarnings\n", WORK / "without-rules", tools), address, trust)
    if faults(said):
        print(f"without them: {'; '.join(faults(said))}, as expected")
    else:
        failed = True
        print("without them the app plays too, so this script would see no fault")
    if "--keep-work" not in sys.argv:
        for name in ("libs", "with-rules", "without-rules", "classes"):
            shutil.rmtree(WORK / name, ignore_errors=True)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
