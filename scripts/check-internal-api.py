#!/usr/bin/env python3
"""Fails when a declaration marked @KitePlayerInternalApi lacks @HiddenFromObjC (#919).

Only the Kotlin compiler reads the marker, so without @HiddenFromObjC the declaration is plain
public API in every Objective-C header that an app builds from the klibs. The check reads the
annotations stacked on the marker's lines, so put @HiddenFromObjC on its own line in that stack.

A source folder that never builds for Apple, such as `src@wasmJs` or `src@mingw`, is skipped. No
Objective-C header comes from it, and on the web Kotlin refuses the annotation.
"""
import re
import subprocess
import sys

MARK = re.compile(r'^\s*@(?:property:)?(?:io\.github\.yuroyami\.kiteplayer\.)?KitePlayerInternalApi\s*$')
NO_APPLE = re.compile(r'/src@(jvm|android|jvmAndAndroid|js|wasm\w*|web|mingw\w*|linux\w*|androidNative\w*)/')
HIDDEN = re.compile(r'^\s*@(?:property:)?(?:kotlin\.native\.)?HiddenFromObjC\s*$')


def unhidden(text):
    """The 1-based lines of the markers in [text] whose annotation stack has no @HiddenFromObjC."""
    lines = text.split('\n')
    found = []
    for index, line in enumerate(lines):
        if not MARK.match(line):
            continue
        start = index
        while start > 0 and lines[start - 1].strip().startswith('@'):
            start -= 1
        end = index
        while end + 1 < len(lines) and lines[end + 1].strip().startswith('@'):
            end += 1
        if not any(HIDDEN.match(lines[n]) for n in range(start, end + 1)):
            found.append(index + 1)
    return found


# The check must be able to fail: one stack without the annotation, one with it.
assert unhidden('@KitePlayerInternalApi\npublic fun a() {}') == [1]
assert unhidden('@HiddenFromObjC\n@JvmSynthetic\n@KitePlayerInternalApi\npublic fun a() {}') == []

found = []
for path in subprocess.run(['git', 'ls-files', '*.kt'], capture_output=True, text=True, check=True).stdout.split():
    if NO_APPLE.search(path):
        continue
    with open(path, encoding='utf-8') as source:
        found += [f'{path}:{line}' for line in unhidden(source.read())]
if found:
    print('A declaration marked @KitePlayerInternalApi lacks @HiddenFromObjC:')
    print('\n'.join(found))
    sys.exit(1)
print('Every @KitePlayerInternalApi declaration carries @HiddenFromObjC.')
