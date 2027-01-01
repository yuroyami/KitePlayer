#!/usr/bin/env python3
"""Fails when a module's tests for a platform are run by no CI job (#637, #728, #1231).

scripts/test-runs.txt names every test run of CI, and ci.yml runs the sets of that table. This
compares the table with the test folders and the module.yaml files, in both directions:

  - every test folder that holds a test runs on each platform it is compiled for and CI can run, or
    EXCUSED names why it cannot. A folder for an alias, such as test@apple or test@appleNotWatch, is
    read as the platforms of that alias;
  - a line names a module that exists, on a platform that the module declares;
  - a class that `without:` leaves out of a run is run by an `only:` line for the same platform;
  - a line whose failures only warn has a line beside it that runs the same tests and blocks;
  - every set of the table is run by a step of ci.yml, and ci.yml runs no test beside the table.

A platform folder that holds no test, only what the shared tests need to compile, has nothing to run.

    python3 scripts/check-test-coverage.py    # prints the gaps and exits 1, or exits 0
"""
import pathlib
import re
import sys

import test_runs

ROOT = pathlib.Path(__file__).resolve().parents[1]
# A kotlin.test or JUnit test function, by its annotation.
TEST_ANNOTATION = re.compile(r"@([\w.]+\.)?Test\b")

# The platforms on which CI can run a module's tests. The others compile only: a runner has no iPhone.
CI_PLATFORMS = (
    "jvm", "android", "js", "wasmJs", "mingwX64", "linuxX64", "linuxArm64", "macosArm64",
    "iosSimulatorArm64", "tvosSimulatorArm64", "watchosSimulatorArm64", "androidNativeX64",
)

# The names that the Kotlin Toolchain gives to groups of platforms, by the start of each platform's name.
GROUPS = {
    "apple": ("ios", "macos", "tvos", "watchos"),
    "ios": ("ios",), "macos": ("macos",), "tvos": ("tvos",), "watchos": ("watchos",),
    "linux": ("linux",), "mingw": ("mingw",), "androidNative": ("androidNative",),
    "native": ("ios", "macos", "tvos", "watchos", "linux", "mingw", "androidNative"),
    "web": ("js", "wasmJs"),
}

# Tests that a platform deliberately does not run, each with its reason.
NO_COMPOSE_WEB = \
    "no web job loads Compose and Skia yet; the drawings' tests run on the JVM, Android and the iOS simulator, " \
    "and the tests of the analysis run on the web in kiteplayer-analysis (#1325)"
FOUR_ON_ANDROID_NATIVE = \
    "the emulator runs the four engine modules; the others hold the same native code that the Linux jobs run"
EXCUSED = {
    ("kiteplayer-ffmpeg", "iosSimulatorArm64"):
        "the simulator cannot start the CoreAudio output unit or give a VideoToolbox frame (#155)",
    ("kiteplayer-ffmpeg", "js"):
        "KiteFFmpeg's js build is a placeholder whose media calls throw FFmpegError.Unsupported; "
        "the wasmJs jobs run the backend's tests on the web",
    ("kiteplayer-audioviz", "macosArm64"):
        "the iOS simulator job runs the same tests through the same Kotlin/Native and Skia code, "
        "and a second native run took 16 minutes on an M2 Mac",
    ("kiteplayer-audioviz", "js"): NO_COMPOSE_WEB,
    ("kiteplayer-audioviz", "wasmJs"): NO_COMPOSE_WEB,
    ("kiteplayer-compose-video", "macosArm64"):
        "the iOS simulator job runs its Apple tests, and the native macOS app of this repository draws no Compose",
    ("kiteplayer-sample-shared", "iosSimulatorArm64"):
        "the sample's media choice is plain Kotlin, which its JVM and Android host runs already cover",
    **{(module, "androidNativeX64"): FOUR_ON_ANDROID_NATIVE for module in (
        "kiteplayer", "kiteplayer-adaptive", "kiteplayer-analysis", "kiteplayer-ffmpeg", "kiteplayer-libass",
        "kiteplayer-network", "kiteplayer-output", "kiteplayer-test", "kiteplayer-view")},
}

# The JVM tests run on three operating systems, and a line lost from one of them would hide behind
# the other two. macOS runs every module, so these are the ones that Linux and Windows run as well.
ALSO_ON = {
    "linux": ("kiteplayer-core", "kiteplayer-subtitles", "kiteplayer-io", "kiteplayer-output", "kiteplayer-view",
              "kiteplayer-adaptive", "kiteplayer-network", "kiteplayer-ffmpeg", "kiteplayer", "kiteplayer-libass",
              "kiteplayer-smb", "kiteplayer-nfs"),
    "windows": ("kiteplayer-ffmpeg",),
}
# Test classes that only warn and that no other job blocks on, each with its reason.
WARNS_ALONE = {
    ("kiteplayer-compose-video", "SphereViewPlaybackTest"):
        "it counts the pictures that the CI Mac draws in real time, and only the macOS job runs this module's JVM tests",
}
# These two web modules need a page, so Node does not run them.
BROWSER_ONLY = ("kiteplayer-web-worker", "kiteplayer-compose-video")


def platforms_in(text):
    """The platforms a module.yaml text declares under `product.platforms`, as an inline list or a block."""
    inline = re.search(r"^[ \t]+platforms:[ \t]*\[([^\]]*)\]", text, re.M)
    if inline:
        return {p.strip() for p in inline.group(1).split(",") if p.strip()}
    match = re.search(r"^\s+platforms:\s*\n((?:\s+-\s+\w+\s*\n)+)", text, re.M)
    if match:
        return set(re.findall(r"-\s+(\w+)", match.group(1)))
    # An app names its one platform in the product type.
    product = re.search(r"^product:\s*([\w-]+)/", text, re.M)
    return {"wasm-js": {"wasmJs"}, "jvm": {"jvm"}, "android": {"android"}}.get(product.group(1), set()) if product else set()


def aliases_in(text):
    """The `aliases` of a module.yaml text, each with its platforms."""
    return {name: {p.strip() for p in values.split(",") if p.strip()}
            for name, values in re.findall(r"^  - (\w+):\s*\[([^\]]*)\]", text, re.M)}


def platforms_of_folder(folder, text):
    """The declared platforms that a test folder compiles for, or None for a name nobody defines."""
    declared = platforms_in(text)
    _, _, name = folder.partition("@")
    if not name:
        return declared
    if name in aliases_in(text):
        return aliases_in(text)[name] & declared
    if name in GROUPS:
        return {p for p in declared if p.startswith(GROUPS[name])}
    return {name} if name in declared else None


def holds_tests(folder):
    """Whether a test folder has a test to run, and not only the actuals that shared tests need."""
    return any(TEST_ANNOTATION.search(file.read_text(errors="replace")) for file in folder.rglob("*.kt"))


def covered(runs):
    """Every (module, platform) that a line runs whole, or without classes that another line runs."""
    return {(run.module, run.platform) for run in runs if "only" not in {kind for kind, _ in test_runs.parts(run)}}


def folder_gaps(modules, pairs):
    """[modules] maps a name to (module.yaml text, its test folders that hold a test)."""
    gaps = []
    for module, (text, folders) in sorted(modules.items()):
        for folder in folders:
            platforms = platforms_of_folder(folder, text)
            if platforms is None:
                gaps.append(f"{module}/{folder}: no platform and no alias of {module} has that name")
                continue
            for platform in CI_PLATFORMS:
                if platform in platforms and (module, platform) not in pairs and (module, platform) not in EXCUSED:
                    gaps.append(f"{module}/{folder}: no line of test-runs.txt runs {module} on {platform}")
    return gaps


def table_gaps(runs, modules):
    """What the table says that the modules contradict, or that it says twice."""
    gaps = []
    for run in runs:
        if run.module not in modules:
            gaps.append(f"test-runs.txt: {run.set}: there is no module {run.module}")
        elif run.platform not in platforms_in(modules[run.module][0]):
            gaps.append(f"test-runs.txt: {run.set}: {run.module} does not declare {run.platform}")
    for run in {run for run in runs if runs.count(run) > 1}:
        gaps.append(f"test-runs.txt: {run.set}: {run.module} {run.platform} is listed twice")
    for run in runs:
        for kind, classes in test_runs.parts(run):
            if kind not in ("without", "only"):
                continue
            other = "only" if kind == "without" else "without"
            found = {c for r in runs if (r.module, r.platform) == (run.module, run.platform)
                     for k, values in test_runs.parts(r) if k == other for c in values}
            for name in classes:
                if name not in found:
                    gaps.append(f"test-runs.txt: {run.set}: {run.module} {run.platform} has {kind}:{name}, "
                                f"and no line has {other}:{name}")
                if run.module in modules and not list((ROOT / run.module).glob(f"test*/**/{name}.kt")):
                    gaps.append(f"test-runs.txt: {run.set}: {run.module} has no test class {name}")
    return gaps


def warning_gaps(runs, modules):
    """Lines whose failures only warn, with no other line that runs the same tests and blocks."""
    gaps = []
    for run in runs:
        filters = dict(test_runs.parts(run))
        for name in filters.get("blocks", []):
            if run.module in modules and not list((ROOT / run.module).glob(f"test*/**/{name}.kt")):
                gaps.append(f"test-runs.txt: {run.set}: {run.module} has no test class {name}")
        if "warns" not in filters:
            continue
        if all((run.module, name) in WARNS_ALONE for name in filters.get("only", [""])):
            continue
        same = [r for r in runs if (r.module, r.platform) == (run.module, run.platform) and "warns" not in dict(test_runs.parts(r))
                and all(dict(test_runs.parts(r)).get(kind) == filters.get(kind) for kind in ("only", "without"))]
        if not same:
            gaps.append(f"test-runs.txt: {run.set}: {run.module} {run.platform} only warns, and no other line blocks on the same tests")
    return gaps


def second_host_gaps(runs):
    gaps = []
    macos = {run.module for run in runs if run.platform == "jvm" and run.set.startswith("macos")}
    gaps += [f"test-runs.txt: no macos set runs the JVM tests of {m}"
             for m in sorted({run.module for run in runs if run.platform == "jvm"} - macos)]
    for host, modules in ALSO_ON.items():
        have = {run.module for run in runs if run.platform == "jvm" and run.set.startswith(host)}
        gaps += [f"test-runs.txt: no {host} set runs the JVM tests of {m}" for m in modules if m not in have]
    node = {run.module for run in runs if run.set == "web-wasmJs"}
    browser = {run.module for run in runs if run.set == "web-wasmJsBrowser"}
    gaps += [f"test-runs.txt: web-wasmJs does not run {m}" for m in sorted(browser - node - set(BROWSER_ONLY))]
    gaps += [f"test-runs.txt: web-wasmJsBrowser does not run {m}" for m in sorted(node - browser)]
    return gaps


def workflow_gaps(runs, text):
    """Sets that no step names, names with no set, and tests that ci.yml runs beside the table."""
    code = "\n".join(line.split(" #")[0] for line in text.splitlines() if not line.lstrip().startswith("#"))
    sets = {run.set for run in runs}
    named = set(re.findall(r"test_runs\.py (?:run|modules) ([\w-]+)", code))
    if re.search(r"web-tests/run\.py", code):
        # The policy run is a second pass over tests that the browser set already runs (#1785).
        named |= {f"web-{p}" for p in re.findall(r"--platform (\w+)", code) if p != "policy"}
    gaps = [f"test-runs.txt: no step of ci.yml runs the set {name}" for name in sorted(sets - named)]
    gaps += [f"ci.yml names the set {name}, which test-runs.txt does not have" for name in sorted(named - sets)]
    for line in code.splitlines():
        if re.search(r"kotlin(?:\.bat)? test\b|run-native-tests\.sh|audioviz-tests\.sh gate", line) \
                and "-m build-support" not in line:
            gaps.append(f"ci.yml runs tests beside the table: {line.strip()}")
    return gaps


def self_test():
    """The rules checked on small inputs whose answer is known. Returns the failures."""
    yaml = "product:\n  type: kmp/lib\n  platforms: [ jvm, js, iosSimulatorArm64, tvosSimulatorArm64, iosArm64 ]\n\n" \
           "aliases:\n  - notWeb: [ jvm, iosSimulatorArm64,\n      tvosSimulatorArm64 ]\n"
    table = "s jvm m all\ns js m all\ns iosSimulatorArm64 m all\ns tvosSimulatorArm64 m all\n"
    cases = []

    def case(name, got, expected):
        if got != expected:
            cases.append(f"self-test: {name}: got {got}, expected {expected}")

    case("an inline platform list", platforms_in("product:\n  platforms: [ jvm, js ]\n"), {"jvm", "js"})
    case("a block platform list", platforms_in("product:\n  platforms:\n    - jvm\n    - js\n"), {"jvm", "js"})
    case("an alias over two lines", platforms_of_folder("test@notWeb", yaml), {"jvm", "iosSimulatorArm64", "tvosSimulatorArm64"})
    case("a toolchain group", platforms_of_folder("test@apple", yaml), {"iosSimulatorArm64", "tvosSimulatorArm64", "iosArm64"})
    case("a name nobody defines", platforms_of_folder("test@ghost", yaml), None)
    modules = {"m": (yaml, ["test", "test@apple"])}
    case("a full table", folder_gaps(modules, covered(test_runs.parse(table))), [])
    for number, line in enumerate(table.splitlines()):
        rest = "\n".join(l for i, l in enumerate(table.splitlines()) if i != number)
        if not folder_gaps(modules, covered(test_runs.parse(rest))):
            cases.append(f"self-test: the table without {line!r} was accepted")
    only = test_runs.parse("s jvm m only:ATest\n")
    case("a run of one class is no run of the module", covered(only), set())
    if not any("no line has without:ATest" in gap for gap in table_gaps(only, modules)):
        cases.append("self-test: an only line with no partner was accepted")
    warns = "a jvm m all,media,warns\n"
    case("a warning that another line backs", warning_gaps(test_runs.parse(warns + "b jvm m all,media\n"), modules), [])
    if not warning_gaps(test_runs.parse(warns), modules):
        cases.append("self-test: a warning that no other line backs was accepted")
    flow = "      - run: python3 scripts/test_runs.py run s\n"
    case("a workflow that runs the set", workflow_gaps(test_runs.parse(table), flow), [])
    if len(workflow_gaps(test_runs.parse(table), "      - run: ./kotlin test -p jvm -m m\n")) != 2:
        cases.append("self-test: a test command beside the table was accepted")
    return cases


def main() -> int:
    failures = self_test()
    if failures:
        print("\n".join(failures))
        return 1
    modules = {}
    for path in sorted(ROOT.glob("kiteplayer*/module.yaml")):
        folders = [f.name for f in sorted(path.parent.glob("test*")) if f.is_dir()
                   and re.fullmatch(r"test(@\w+)?", f.name) and holds_tests(f)]
        modules[path.parent.name] = (path.read_text(), folders)
    runs = test_runs.table()
    gaps = folder_gaps(modules, covered(runs)) + table_gaps(runs, modules) + warning_gaps(runs, modules) + second_host_gaps(runs) \
        + workflow_gaps(runs, (ROOT / ".github/workflows/ci.yml").read_text())
    for gap in gaps:
        print(gap)
    if gaps:
        print(f"{len(gaps)} gap(s) between scripts/test-runs.txt, the test folders and ci.yml (#637, #728, #1231).")
        return 1
    print(f"every test folder runs on each platform that CI has, in {len(runs)} runs")
    return 0


if __name__ == "__main__":
    sys.exit(main())
