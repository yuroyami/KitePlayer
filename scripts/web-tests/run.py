#!/usr/bin/env python3
"""Run the web tests: Kotlin/JS and Kotlin/Wasm in Node, and Kotlin/Wasm and some Kotlin/JS in headless Chrome.

`./kotlin test` cannot run JS tests, and it gives the wasmJs tests of a module 30 seconds in all in Chrome.
This script links the tests of each module with the toolchain, then runs them: in Node through runner.mjs,
and in Chrome through browser.mjs, which also serves the clips and test servers that some tests read.
The output of each run is also written to build/web-tests/<module>-<platform>.log.

The `policy` platform runs the worker player, ASS subtitles, playback on the page and the visualiser once more
under the content policy of docs/web-page-rules.md, where a violation that Chrome reports is a failure (#1785).

Usage: python3 scripts/web-tests/run.py [--platform js|jsBrowser|wasmJs|wasmJsBrowser|policy]... [--module <name>]...
Set KITE_TEST_ONLY=<text> to run only the tests whose full name contains that text, or one of several with a | between.
"""
import argparse
import glob
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT / "scripts"))
import test_runs  # noqa: E402  the table of every test run of CI (#1231)

# The modules whose tests run on each platform. The worker player and the WebGL pass need a page, so
# the table lists those two for the browser only.
JS_MODULES = test_runs.modules("web-js")
JS_BROWSER_MODULES = test_runs.modules("web-jsBrowser")
WASM_NODE_MODULES = test_runs.modules("web-wasmJs")
WASM_BROWSER_MODULES = test_runs.modules("web-wasmJsBrowser")
ARTIFACTS = ROOT / "build/artifacts/CompiledWebArtifact"
LOGS = ROOT / "build/web-tests"
CACHE = Path.home() / ("Library/Caches/JetBrains/Kotlin" if sys.platform == "darwin" else ".cache/JetBrains/Kotlin")
TESTMEDIA = Path(os.environ.get("KITEPLAYER_TESTMEDIA", ROOT / "testmedia"))


def node():
    """Node from PATH, else the one the Kotlin Toolchain downloaded."""
    found = shutil.which("node")
    if found:
        return found
    downloaded = sorted(glob.glob(str(CACHE / "extract.cache/*node-v*/bin/node")))
    if downloaded:
        return downloaded[-1]
    raise RuntimeError(f"No node executable on PATH or in {CACHE}")


def run(*args):
    print("Running " + " ".join(str(a) for a in args[:3]) + (" ..." if len(args) > 3 else ""), flush=True)
    subprocess.run([str(a) for a in args], cwd=ROOT, check=True)


def kotlin(*args):
    run(ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin"), *args)


# The modules whose browser half exists to run what Node cannot: there a test the harness ignores is
# a test that never ran, so the run fails on one (#727). A test that finds its mount or its canvas
# missing in that page fails by itself.
MUST_RUN_IN_BROWSER = ("kiteplayer-web-worker", "kiteplayer-ffmpeg", "kiteplayer-output", "kiteplayer-compose-video")


def run_tests(module, platform, *args):
    """Runs one test command, prints and keeps its output, and fails when it reports a failure or no test."""
    LOGS.mkdir(parents=True, exist_ok=True)
    log = LOGS / f"{module}-{platform}.log"
    print(f"Running the {platform} tests of {module}", flush=True)
    with subprocess.Popen([str(a) for a in args], cwd=ROOT, text=True, stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT) as process, log.open("w") as kept:
        result = None
        for line in process.stdout:
            print(line, end="", flush=True)
            kept.write(line)
            found = re.match(r"RESULT (\d+) passed, (\d+) failed, (\d+) ignored", line)
            if found:
                result = found
    print(f"{module} {platform}: " + (result.group(0)[len("RESULT "):] if result else "no result"), flush=True)
    if process.returncode != 0 or not result or int(result.group(2)) > 0 or int(result.group(1)) == 0:
        raise RuntimeError(f"the {platform} tests of {module} failed")
    # A run that KITE_TEST_ONLY narrows ignores the rest on purpose.
    narrowed = bool(os.environ.get("KITE_TEST_ONLY"))
    if platform == "wasmJsBrowser" and module in MUST_RUN_IN_BROWSER and int(result.group(3)) > 0 and not narrowed:
        raise RuntimeError(f"the {platform} tests of {module} ignored {result.group(3)}, and this browser half must run them all")
    return int(result.group(1))


def js_entry(module):
    kotlin("task", f":{module}:linkJsTest")
    return ARTIFACTS / f"{module}jsTestrelease/kotlin-output/{module}_test.mjs"


def js_tests(module, executable):
    run_tests(module, "js", executable, "--expose-gc", HERE / "runner.mjs", js_entry(module))


def wasm_entry(module):
    """The test module in the folder that the toolchain fills for its own browser run, beside the test resources."""
    kotlin("task", f":{module}:buildWasmJsAppWasmJsTestDebug")
    return ROOT / f"build/tasks/_{module}_buildWasmJsAppWasmJsTestDebug/{module}_test.mjs"


def wasm_node_tests(module, executable):
    run_tests(module, "wasmJs", executable, "--expose-gc", HERE / "runner.mjs", wasm_entry(module))


def worker_build(module):
    """The folder of the debug build of the worker program, which the worker tests start."""
    kotlin("task", f":{module}:buildWasmJsAppWasmJsDebug")
    return ROOT / f"build/tasks/_{module}_buildWasmJsAppWasmJsDebug"


def browser_setup(module):
    """The extra files, client config and Chrome flags that the tests of [module] need, as karma gave them."""
    mounts = {}
    # The toolchain serves each file of the module's test resources at the root, and so does this.
    resources = ROOT / module / "testResources@wasmJs"
    if resources.is_dir():
        mounts.update({f"/{file.name}": file for file in resources.iterdir() if file.is_file()})
    config = None
    flags = []
    probe = False
    if module == "kiteplayer-ffmpeg":
        mounts["/testmedia/"] = TESTMEDIA
        config = {"kiteMatrix": {"module": "/kite.mjs", "media": "/testmedia"}}
    elif module == "kiteplayer-web-worker":
        mounts["/worker/"] = worker_build(module)
        mounts["/testmedia/"] = TESTMEDIA
        config = {"kiteWorker": {"worker": f"/worker/{module}.mjs", "codec": "/kite.mjs", "media": "/testmedia",
                                 "libass": "/kiteass.mjs"}}
        flags.append("--autoplay-policy=no-user-gesture-required")
        probe = True
    elif module == "kiteplayer-network":
        config = {"kiteProbe": True}
        probe = True
    elif module == "kiteplayer-compose-video":
        # The WebGL that Chrome gives a machine without a GPU.
        flags += ["--use-angle=swiftshader", "--enable-unsafe-swiftshader"]
    return mounts, config, flags, probe


def js_browser_tests(module, executable):
    browser_tests(module, "jsBrowser", js_entry(module), executable)


def wasm_browser_tests(module, executable):
    browser_tests(module, "wasmJsBrowser", wasm_entry(module), executable)


# The page of the docs that shows the content policy, and the tests of the worker module that run under it.
POLICY_PAGE = ROOT / "docs/web-page-rules.md"
POLICY_TESTS = (
    "aPagePlayerReadsTheNetworkThroughTheAsyncCodecModule",
    "anHlsStreamPlaysSeeksAndChangesVariantInTheWorker",
    "theRestOfThePlayerAnswersFromTheWorker",
    "anAssTrackIsTypesetByLibassInTheWorker",
    "pictureInPictureCarriesTheCanvasTheWorkerDrawsOn",
)


def policy_tests(module, executable):
    if module == "kiteplayer-sample-web":
        kotlin("task", f":{module}:buildWasmJsAppWasmJsDebug")
        run_tests(module, "policy", executable, HERE / "sample-pages.mjs", "--policy", POLICY_PAGE,
                  "--site", ROOT / f"build/tasks/_{module}_buildWasmJsAppWasmJsDebug")
        return
    browser_tests(module, "policy", wasm_entry(module), executable, POLICY_TESTS, "--policy", POLICY_PAGE)


def browser_tests(module, platform, entry, executable, tests=(), *more):
    mounts, config, flags, probe = browser_setup(module)
    args = [executable, HERE / "browser.mjs", "--entry", entry]
    for prefix, target in mounts.items():
        args += ["--mount", f"{prefix}={target}"]
    # KITE_TEST_ONLY runs only the tests whose name holds it, in the browser as in Node.
    only = os.environ.get("KITE_TEST_ONLY") or "|".join(tests)
    if only:
        config = dict(config or {}, only=only)
    if config:
        args += ["--config", json.dumps(config)]
    for flag in flags:
        args += ["--chrome-flag", flag]
    if probe:
        args.append("--probe")
    passed = run_tests(module, platform, *args, *more)
    # A test that got another name would leave the list in silence.
    if tests and passed != len(tests) and not os.environ.get("KITE_TEST_ONLY"):
        raise RuntimeError(f"{passed} tests of {module} ran as {platform}, and the list names {len(tests)}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--platform", choices=("js", "jsBrowser", "wasmJs", "wasmJsBrowser", "policy"), action="append",
                        help="run one platform; repeat it for more (default: all of them)")
    parser.add_argument("--module", action="append", help="run one module; repeat it for more (default: all)")
    args = parser.parse_args()
    platforms = args.platform or ["js", "jsBrowser", "wasmJs", "wasmJsBrowser", "policy"]
    chosen = set(args.module or [])
    executable = node()
    failures = []
    runs = (("js", JS_MODULES, js_tests), ("jsBrowser", JS_BROWSER_MODULES, js_browser_tests), ("wasmJs", WASM_NODE_MODULES, wasm_node_tests),
            ("wasmJsBrowser", WASM_BROWSER_MODULES, wasm_browser_tests),
            ("policy", ["kiteplayer-web-worker", "kiteplayer-sample-web"], policy_tests))
    for platform, modules, test in runs:
        if platform not in platforms:
            continue
        for module in modules:
            if chosen and module not in chosen:
                continue
            try:
                test(module, executable)
            except (subprocess.CalledProcessError, RuntimeError) as error:
                failures.append(f"{module} {platform}: {error}")
    if failures:
        raise RuntimeError("Failed:\n  " + "\n  ".join(failures))


if __name__ == "__main__":
    try:
        main()
    except (subprocess.CalledProcessError, RuntimeError, OSError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
