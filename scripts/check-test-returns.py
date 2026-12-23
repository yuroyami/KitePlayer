#!/usr/bin/env python3
"""Fails when a compiled @Test method returns a value (#1159).

JUnit 5 skips such a method and prints nothing. A test written as `= runBlocking { ... }` returns the
value of its last line, so a test that ends in `assertNotNull(...)` was never run and CI stayed green.
The source does not show it, so this reads the classes that a `./kotlin test` run compiled. Write
such a test as `= runBlocking<Unit> { ... }`.

    python3 scripts/check-test-returns.py [DIR]    # DIR is build/artifacts by default

Prints each method and exits 1, or exits 0. No class with a test at all is an error too, because the
check would then prove nothing.
"""
import pathlib
import struct
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
TESTS = {b"Lorg/junit/Test;", b"Lorg/junit/jupiter/api/Test;", b"Lkotlin/test/Test;"}


def test_methods(data):
    """The @Test methods of one class file, as (name, descriptor)."""
    if data[:4] != b"\xca\xfe\xba\xbe":
        return
    at = 10
    count = struct.unpack(">H", data[8:10])[0]
    strings = {}
    index = 1
    while index < count:
        tag = data[at]
        if tag == 1:
            length = struct.unpack(">H", data[at + 1:at + 3])[0]
            strings[index] = data[at + 3:at + 3 + length]
            at += 3 + length
        else:
            at += {3: 5, 4: 5, 5: 9, 6: 9, 7: 3, 8: 3, 9: 5, 10: 5, 11: 5, 12: 5, 15: 4, 16: 3, 17: 5, 18: 5, 19: 3, 20: 3}[tag]
        index += 2 if tag in (5, 6) else 1

    def number(position, size=2):
        return int.from_bytes(data[position:position + size], "big")

    at += 6
    at += 2 + 2 * number(at)
    tests = {position for position, text in strings.items() if text in TESTS}
    for kind in ("field", "method"):
        members = number(at)
        at += 2
        for _ in range(members):
            name, descriptor, attributes = number(at + 2), number(at + 4), number(at + 6)
            at += 8
            is_test = False
            for _ in range(attributes):
                length = number(at + 2, 4)
                if strings.get(number(at)) in (b"RuntimeVisibleAnnotations", b"RuntimeInvisibleAnnotations"):
                    body = data[at + 6:at + 6 + length]
                    is_test = is_test or annotation_types(body) & tests != set()
                at += 6 + length
            if kind == "method" and is_test:
                yield strings[name].decode("utf-8", "replace"), strings[descriptor].decode("utf-8", "replace")


def annotation_types(body):
    """The type indexes of the annotations in the body of an annotations attribute."""

    def u2(at):
        return int.from_bytes(body[at:at + 2], "big")

    def value(at):
        tag = chr(body[at])
        if tag == "e":
            return at + 5
        if tag == "@":
            return annotation(at + 1)[1]
        if tag == "[":
            end = at + 3
            for _ in range(u2(at + 1)):
                end = value(end)
            return end
        return at + 3

    def annotation(at):
        end = at + 4
        for _ in range(u2(at + 2)):
            end = value(end + 2)
        return u2(at), end

    types, at = set(), 2
    for _ in range(u2(0)):
        kind, at = annotation(at)
        types.add(kind)
    return types


def main():
    root = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT / "build/artifacts"
    seen, wrong = 0, []
    for path in sorted(root.rglob("*.class")):
        for name, descriptor in test_methods(path.read_bytes()):
            seen += 1
            if not descriptor.endswith(")V"):
                wrong.append(f"{path.relative_to(root)}: {name} returns {descriptor.rsplit(')', 1)[1]}")
    if not seen:
        sys.exit(f"no compiled test was found under {root}, so nothing was checked")
    for line in wrong:
        print(line)
    if wrong:
        sys.exit(f"{len(wrong)} of {seen} tests return a value, and JUnit 5 never runs those; write `runBlocking<Unit>`")
    print(f"all {seen} compiled tests return nothing")


if __name__ == "__main__":
    main()
