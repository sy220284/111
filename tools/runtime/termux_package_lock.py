#!/usr/bin/env python3
"""Select the exact reviewed records from an already signature-verified index."""
import json
from pathlib import Path
import sys

LOCK = Path(__file__).with_name("termux-packages.json")


def stanzas(index):
    for block in index.read_text(encoding="utf-8").split("\n\n"):
        if not block.startswith("Package: "):
            continue
        fields = {}
        for line in block.splitlines():
            if line.startswith((" ", "\t")):
                continue
            key, sep, value = line.partition(": ")
            if sep:
                if key in fields:
                    raise ValueError(f"Duplicate field in Termux index: {key}")
                fields[key] = value
        yield block, fields


def identity(fields):
    return {name: fields[key] for name, key in
            (("version", "Version"), ("file", "Filename"), ("sha256", "SHA256"))}


def select(component, arch, index):
    locked = json.loads(LOCK.read_text())
    names = locked["selection"][arch][component]
    expected = {name: locked["packages"][arch][name] for name in names}
    records = {name: [] for name in names}
    other = []
    for block, fields in stanzas(index):
        name = fields["Package"]
        if name in expected:
            records[name].append((block, identity(fields)))
        else:
            other.append(block)
    changed, selected = {}, {}
    for name, pin in expected.items():
        candidates = records[name]
        matches = {block for block, record in candidates if record == pin}
        conflicts = [record for _, record in candidates if record != pin and
                     (record["version"] == pin["version"] or record["file"] == pin["file"])]
        if len(matches) != 1 or conflicts:
            actual = [record for _, record in candidates]
            changed[name] = {"locked": pin, "signedIndex":
                             actual[0] if len(actual) == 1 else actual or None,
                             "matchingStanzas": len(matches), "conflicts": conflicts}
        else:
            selected[name] = next(iter(matches))
    if changed:
        raise ValueError(f"Termux {arch}/{component} locked packages changed: "
                         + json.dumps(changed, sort_keys=True))
    return names, other + [selected[name] for name in names]


def verify(component, arch, index, packages):
    expected_names, _ = select(component, arch, index)
    if sorted(packages) != expected_names:
        raise ValueError(f"Termux {arch}/{component} dependency set changed")


def select_index(component, arch, index, output):
    _, blocks = select(component, arch, index)
    # Preserve unselected packages for dependency discovery. The selected
    # package names occur exactly once and every consumer sees the same stanza.
    temporary = output.with_suffix(output.suffix + ".tmp")
    temporary.write_text("\n\n".join(blocks) + "\n\n", encoding="utf-8")
    temporary.replace(output)


if __name__ == "__main__":
    if sys.argv[1] == "select":
        _, component, arch, index, output = sys.argv[1:]
        select_index(component, arch, Path(index), Path(output))
    else:
        component, arch, index, *packages = sys.argv[1:]
        verify(component, arch, Path(index), packages)
