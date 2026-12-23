#!/usr/bin/env python3
"""Fails for a hidden constructor or `copy` that no release had (#1256).

A public class that gains a property keeps its old constructor and its old `copy` as hidden members,
so an app that was compiled against a release still links. A shape that lived only between two
releases has no such app, and once a release carries it, it stays for ever.

`released-shapes.txt` holds the public constructors and `copy` functions of the last release, one
line for each. This script reads the sources, so it needs no build.

  python3 scripts/check-hidden-shapes.py          compare the hidden members with the file
  python3 scripts/check-hidden-shapes.py --write  write the file from this tree, in the release commit
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
FILE = ROOT / 'released-shapes.txt'
HEADER = """# The public constructors and copy functions of the last release.
# scripts/check-hidden-shapes.py --write makes this file in the release commit. Do not edit it (#1256).
"""
CLASS = re.compile(r'\bclass\s+(\w+)')
COPY = re.compile(r'\bfun\s+copy\s*\(')
# What may stand between a class name and its constructor's bracket: modifiers and annotations.
HEAD = re.compile(r'(?:\s+(?:@\w+(?:\([^)]*\))?|public|internal|private|protected|constructor)(?![\w.]))*\s*')
MAKE = re.compile(r'\bconstructor\s*\(')


def blanked(text):
    """[text] with its comments, strings and characters blanked, so that every position stays."""
    out, at = list(text), 0

    def skip(end):
        for place in range(at, end):
            if out[place] != '\n':
                out[place] = ' '
        return end

    while at < len(text):
        if text.startswith('/*', at):
            at = skip(text.index('*/', at) + 2)
        elif text.startswith('//', at):
            at = skip((text + '\n').index('\n', at))
        elif text[at] == '"':
            at = skip(string_end(text, at))
        elif text[at] == "'":
            found = re.compile(r"'(?:\\u\w{4}|\\.|[^'\\\n])'").match(text, at)
            at = skip(found.end()) if found else at + 1
        else:
            at += 1
    return ''.join(out)


def string_end(text, at):
    """The position after the string that opens at [at], with the code in its templates."""
    quote = '"""' if text.startswith('"""', at) else '"'
    at += len(quote)
    while not text.startswith(quote, at):
        if text[at] == '\\' and quote == '"':
            at += 2
        elif text.startswith('${', at):
            depth, at = 1, at + 2
            while depth:
                if text[at] == '"':
                    at = string_end(text, at)
                    continue
                depth += {'{': 1, '}': -1}.get(text[at], 0)
                at += 1
        else:
            at += 1
    at += len(quote)
    while quote == '"""' and text.startswith('"', at):
        at += 1
    return at


def end_of(text, start):
    """The position after the bracket that closes the one at [start]."""
    depth = 0
    for at in range(start, len(text)):
        if text[at] in '([{':
            depth += 1
        elif text[at] in ')]}':
            depth -= 1
            if depth == 0:
                return at + 1
    raise ValueError('a bracket without its end')


def parts(text):
    """[text] cut at its outer commas."""
    out, depth, last = [], 0, 0
    for at, char in enumerate(text):
        if char in '([{<':
            depth += 1
        elif char in ')]}' or char == '>' and text[at - 1] != '-':
            depth -= 1
        elif char == ',' and depth == 0:
            out.append(text[last:at])
            last = at + 1
    return [part for part in out + [text[last:]] if part.strip()]


def types(parameters):
    """The types of a parameter list, without names, defaults, modifiers and packages."""
    out = []
    for part in parts(parameters):
        kind = re.sub(r'^.*?\b\w+\s*:', '', re.sub(r'@[\w.:]+(?:\([^)]*\))?', '', part), count=1, flags=re.S)
        kind = re.split(r'(?<![<>=!])=(?![=>])', kind)[0]
        out.append(re.sub(r'\s+', '', re.sub(r'\b[a-z]\w*\.', '', kind)))
    return ','.join(out)


def modifiers(text, start):
    """The annotations and the modifiers that stand directly before [start]."""
    return re.compile(r'(?:@[\w.]+(?:\([^()]*\))?\s*|\b[a-z]+\s+)*\Z').search(text[max(0, start - 600):start])[0]


def members(path):
    """Each public constructor and copy of the classes in [path]: class, kind, types, hidden, first and last position."""
    raw = path.read_text(encoding='utf-8')
    if 'public' not in raw or 'class' not in raw:
        return
    text = blanked(raw)
    for found in CLASS.finditer(text):
        at = found.end()
        if text[at:at + 1] == '<':
            at = text.index('>', at) + 1
        head = HEAD.match(text, at)
        if head is None or text[head.end():head.end() + 1] != '(':
            continue
        close = end_of(text, head.end())
        before = modifiers(text, found.start())
        if re.search(r'\b(private|internal|annotation|value)\b', before) or not re.search(r'\bpublic\b', before):
            continue
        name, shape = found[1], types(text[head.end() + 1:close - 1])
        # The compiler gives a data class its copy.
        if re.search(r'\bdata\b', before):
            yield name, 'copy', shape, False, None, None
        start = body_after(text, close)
        end = start if start is None else end_of(text, start)
        inner = [] if start is None else [
            m for rx in (COPY, MAKE) for m in rx.finditer(text, start, end) if depth_of(text, start, m.start()) == 1]
        if not re.search(r'\b(private|internal|protected)\b', head[0]):
            yield name, 'constructor', shape, False, None, None
        for member in inner:
            before = modifiers(text, member.start())
            if re.search(r'\b(private|internal)\b', before):
                continue
            stop = end_of(text, member.end() - 1)
            kind = 'copy' if COPY.match(text, member.start()) else 'constructor'
            yield name, kind, types(text[member.end():stop - 1]), 'HIDDEN' in before, member.start(), stop


def body_after(text, at):
    """Where the body of a class opens whose constructor ends at [at], or None for a class with none."""
    while at < len(text):
        if text[at] == '{':
            return at
        if text[at] in '})=;' or re.compile(r'\b(?:class|interface|object|fun|val|var|typealias)\b').match(text, at):
            return None
        at = end_of(text, at) if text[at] == '(' else at + 1
    return None


def depth_of(text, start, at):
    return text.count('{', start, at) - text.count('}', start, at)


def sources():
    for path in sorted(ROOT.glob('kiteplayer*/src*/**/*.kt')):
        yield path


def main():
    lines, hidden = set(), []
    for path in sources():
        for name, kind, shape, is_hidden, _, _ in members(path):
            line = f'{name} {kind} {shape}'.rstrip()
            if shape:
                lines.add(line)
            if is_hidden:
                hidden.append((path, name, kind, line))
    if '--write' in sys.argv[1:]:
        FILE.write_text(HEADER + '\n'.join(sorted(lines)) + '\n', encoding='utf-8')
        print(f'released-shapes.txt holds {len(lines)} members')
        return 0
    released = {line for line in FILE.read_text(encoding='utf-8').splitlines() if line and not line.startswith('#')}
    wrong = [entry for entry in hidden if entry[3] not in released]
    for path, name, kind, line in wrong:
        print(f'{path.relative_to(ROOT)}: {name} has a hidden {kind} that the last release does not have: {line.split(" ", 2)[-1]}')
    if wrong:
        print('Change the hidden member that is already there instead of adding one. See CONTRIBUTING.md, "Value types that grow".')
        return 1
    print(f'the last release has the shape of each of the {len(hidden)} hidden members')
    return 0


if __name__ == '__main__':
    sys.exit(main())
