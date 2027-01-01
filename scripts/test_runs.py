#!/usr/bin/env python3
"""Runs one set of the test runs that scripts/test-runs.txt lists, and names what failed (#1231).

    python3 scripts/test_runs.py run <set>                   # every line of the set, one after another
    python3 scripts/test_runs.py run <set> --link-first      # links every test binary before any test runs
    python3 scripts/test_runs.py run <set> --binaries <dir>  # runs <dir>/<module>.kexe, linked elsewhere
    python3 scripts/test_runs.py modules <set>               # the modules of the set, one per line

A failing module does not stop the ones after it: each one runs, and the script fails at the end with
the list. Under GitHub Actions each module gets a group in the log and a line in the run's summary.
The output of each module is also kept in $RUNNER_TEMP/test-logs, or in build/test-logs.

A line with the filter `media` plays real files against a real clock, and a busy runner fails a few of
its tests in another place each time. The classes that failed there run once more, alone. The module
passes when they do, with a warning in the log and in the summary that names them.

With `warns` beside it, tests that fail both times give a warning too, because another job runs the same
tests and blocks on them. A class in `blocks:` still fails the module, and so does a crash or a failure in
more than MOST_CLASSES_AGAIN classes.

One module runs at a time, because the tests that measure time must not compete with another module's.
"""
import argparse
import collections
import os
import pathlib
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ElementTree

ROOT = pathlib.Path(__file__).resolve().parents[1]
TABLE = ROOT / "scripts/test-runs.txt"

Run = collections.namedtuple("Run", "set platform module filter")


def parse(text):
    """The lines of the table. A line with another number of columns stops the script."""
    runs = []
    for number, line in enumerate(text.splitlines(), 1):
        line = line.split("#")[0].strip()
        if not line:
            continue
        cells = line.split()
        if len(cells) != 4:
            sys.exit(f"{TABLE.name}:{number}: expected set, platform, module and filter, got {line!r}")
        runs.append(Run(*cells))
    return runs


def table():
    return parse(TABLE.read_text())


def modules(name):
    """The modules of one set, in the order of the table."""
    return tuple(run.module for run in table() if run.set == name)


def parts(run):
    """The filter of a line as (kind, values): `without:A+B` gives ("without", ["A", "B"])."""
    found = []
    for part in run.filter.split(","):
        kind, _, values = part.partition(":")
        if kind not in ("all", "no-soaks", "set", "without", "only", "gate", "media", "warns", "blocks") or (kind in ("set", "without", "only", "blocks")) != bool(values):
            sys.exit(f"{TABLE.name}: {run.set} {run.module}: unknown filter {part!r}")
        found.append((kind, values.split("+") if values else []))
    return found


KOTLIN = str(ROOT / "kotlin.bat") if sys.platform == "win32" else "./kotlin"


def link_task(run):
    return f":{run.module}:link{run.platform[0].upper()}{run.platform[1:]}TestDebug"


def command(run, binaries=None):
    """The command that runs one line of the table."""
    filters = parts(run)
    kinds = {kind for kind, _ in filters}
    if binaries:
        return [str(pathlib.Path(binaries).resolve() / f"{run.module}.kexe")]
    if "gate" in kinds:
        return ["./scripts/audioviz-tests.sh", "gate"]
    # `./kotlin test` runs no tvOS or watchOS simulator test and has no exclusion by test name.
    if "set" in kinds or run.platform.startswith(("tvos", "watchos")):
        words = ["./scripts/run-native-tests.sh", "-m", run.module, "-p", run.platform]
        for kind, values in filters:
            for value in values:
                words += {"set": ["--exclude-set", value], "without": ["--exclude", f"*.{value}.*"],
                          "only": ["--include", f"*.{value}.*"]}[kind]
        return words
    words = [KOTLIN, "test", "-m", run.module, "-p", run.platform]
    included, excluded = [], []
    for kind, values in filters:
        if kind == "no-soaks":
            excluded.append("*SoakTest")
        elif kind == "without":
            excluded += [f"*.{value}" for value in values]
        elif kind == "only":
            included += [f"*.{value}" for value in values]
    # On Kotlin/Native the toolchain finds no test at all for an exclude with no include.
    if excluded and not included:
        included = ["*"]
    return words + [f"--include-classes={v}" for v in included] + [f"--exclude-classes={v}" for v in excluded]


# With more failed classes than this the module is broken, and not the clock.
MOST_CLASSES_AGAIN = 15


def outcomes(run, since):
    """The JVM tests of [run] as (class, name) that failed and that passed, from the reports written after [since]."""
    failed, passed = set(), set()
    reports = [p for p in (ROOT / "build/reports" / run.module / run.platform).glob("TEST-*.xml") if p.stat().st_mtime >= since]
    for report in reports:
        try:
            suite = ElementTree.parse(report).getroot()
        except ElementTree.ParseError:
            return set(), set()
        for case in suite.iter("testcase"):
            test = (case.get("classname"), case.get("name"))
            if case.find("failure") is not None or case.find("error") is not None:
                failed.add(test)
            elif case.find("skipped") is None:
                passed.add(test)
    return failed, passed


def tests_failed(log):
    """Whether the JVM tests of [log] ran to their end and some failed. A test machine that crashes has another exit code."""
    return re.search(r"JVM tests failed for module .* with exit code 1\b", log.read_text(errors="replace")) is not None


def again(run, since, first, log, env):
    """Runs the failed classes of a `media` line once more, alone. Returns (the classes, the tests that failed again),
    or None when the module fails whatever they do."""
    if run.platform != "jvm" or ("media", []) not in parts(run) or not tests_failed(first):
        return None
    failed, _ = outcomes(run, since)
    classes = sorted({name for name, _ in failed})
    if not classes or len(classes) > MOST_CLASSES_AGAIN:
        return None
    print("Once more, alone: " + ", ".join(classes), flush=True)
    words = [KOTLIN, "test", "-m", run.module, "-p", run.platform] + [f"--include-classes={name}" for name in classes]
    second = time.time() - 1
    code = execute(words, log, env=env)
    if code and not tests_failed(log):
        return None
    failed_again, passed = outcomes(run, second)
    still = sorted(failed_again | (failed - passed))
    # A failure that no report names is not one that a warning can name.
    return None if code and not failed_again else (classes, still)


def only_warns(run, still):
    """Whether the tests in [still], which failed twice, give a warning and not a failure."""
    filters = parts(run)
    blocking = {value for kind, values in filters if kind == "blocks" for value in values}
    return ("warns", []) in filters and not any(name.rsplit(".", 1)[-1] in blocking for name, _ in still)


def counts(text):
    """(tests, failed) of one run's output, or None when it names no count."""
    ran = re.search(r"^\[=+\] (\d+) tests? from .* ran", text, re.M)
    if ran:
        failed = re.search(r"^\[  FAILED  \] (\d+) tests?, listed below", text, re.M)
        return int(ran[1]), int(failed[1]) if failed else 0
    # The JVM ends with a table of numbers, one for each run of its test console.
    found = re.findall(r"^\[ *(\d+) tests? (found|failed) *\]", text, re.M)
    if found:
        return (sum(int(n) for n, what in found if what == "found"), sum(int(n) for n, what in found if what == "failed"))
    # A native platform names each test and no number.
    passed, failed = (len(re.findall(rf"^{word} \S", text, re.M)) for word in ("Passed", "Failed"))
    if passed or failed:
        return passed + failed, failed
    return None


def execute(words, log, cwd=ROOT, env=None):
    """Runs one command, shows its output and keeps it in [log]. Returns the exit code."""
    with log.open("wb") as kept:
        try:
            process = subprocess.Popen(words, cwd=cwd, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        except OSError as failure:
            print(f"cannot start {words[0]}: {failure}", flush=True)
            return 127
        for line in process.stdout:
            sys.stdout.buffer.write(line)
            sys.stdout.buffer.flush()
            kept.write(line)
        return process.wait()


def run_set(name, link_first=False, binaries=None):
    runs = [run for run in table() if run.set == name]
    if not runs:
        sys.exit(f"{TABLE.name} has no set {name}")
    logs = pathlib.Path(os.environ["RUNNER_TEMP"]) / "test-logs" if os.environ.get("RUNNER_TEMP") else ROOT / "build/test-logs"
    logs.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ, KOTLIN_CLI_NO_WELCOME_BANNER="1")
    actions = os.environ.get("GITHUB_ACTIONS") == "true"
    results = []
    if link_first:
        for run in runs:
            print(f"Linking the {run.platform} tests of {run.module}", flush=True)
            # A failed link shows again, with the module's name, when its tests are run.
            execute([KOTLIN, "task", link_task(run)], logs / f"{run.module}-{run.platform}-link.log", env=env)
    for run in runs:
        print(f"::group::{run.module} {run.platform}" if actions else f"== {run.module} {run.platform}", flush=True)
        log = logs / f"{run.module}-{run.platform}.log"
        started, since = time.monotonic(), time.time() - 1
        code = execute(command(run, binaries), log, cwd=ROOT / run.module if binaries else ROOT, env=env)
        classes, still = (again(run, since, log, logs / f"{run.module}-{run.platform}-again.log", env) if code else None) or ([], [])
        seconds = round(time.monotonic() - started)
        if actions:
            print("::endgroup::", flush=True)
        count = counts(log.read_text(errors="replace"))
        note = ""
        if classes and not still:
            note = "passed alone: " + ", ".join(name.rsplit(".", 1)[-1] for name in classes)
        elif still and only_warns(run, still):
            note = "warning, failed twice: " + ", ".join(f"{name.rsplit('.', 1)[-1]}.{test}" for name, test in still)
        if note:
            code = 0
            print(f"{'::warning::' if actions else ''}{run.module} {run.platform}: {note}", flush=True)
        results.append((run, code, count, seconds, note))
        if code:
            print(f"{'::error::' if actions else ''}{run.module} {run.platform}: exit {code}", flush=True)
    failed = [run for run, code, _, _, _ in results if code]
    rows = [f"### Tests: {name}", "", "| Module | Platform | Filter | Result | Tests | Failed | Seconds |", "|---|---|---|---|---:|---:|---:|"]
    for run, code, count, seconds, note in results:
        tests, bad = count if count else ("no count", "")
        result = "failed" if code else note or "passed"
        rows.append(f"| {run.module} | {run.platform} | {run.filter} | {result} | {tests} | {bad} | {seconds} |")
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary:
            summary.write("\n".join(rows) + "\n\n")
    print("\n".join(rows), flush=True)
    if failed:
        print(f"{len(failed)} of {len(results)} failed: " + ", ".join(f"{run.module} {run.platform}" for run in failed))
        return 1
    warned = sum(note.startswith("warning") for _, _, _, _, note in results)
    print(f"{warned} of {len(results)} only warn, and the others passed" if warned else f"all {len(results)} passed")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Runs or lists one set of scripts/test-runs.txt.")
    parser.add_argument("what", choices=("run", "modules"))
    parser.add_argument("set")
    parser.add_argument("--link-first", action="store_true")
    parser.add_argument("--binaries")
    args = parser.parse_args()
    if args.what == "modules":
        found = modules(args.set)
        if not found:
            sys.exit(f"{TABLE.name} has no set {args.set}")
        print("\n".join(found))
        return 0
    return run_set(args.set, args.link_first, args.binaries)


if __name__ == "__main__":
    sys.exit(main())
