#!/usr/bin/env python3
"""Check declared Android locales, string coverage, and Java format arguments.

Uses only the Python standard library. Android lint remains responsible for
resource compilation, plurals, and other Android-specific resource rules.
"""

import argparse
from collections import Counter
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET


FORMAT = re.compile(r"%(?:(\d+)\$)?([-#+ 0,(<]*)(?:\d+)?(?:\.\d+)?([tT][a-zA-Z]|[bBhHsScCdoxXeEfgGaA%n])")
ANDROID_NAME = "{http://schemas.android.com/apk/res/android}name"


def arguments(element):
    if element.get("formatted") == "false":
        return Counter()
    signature = Counter()
    implicit_index = 0
    previous_index = None
    for match in FORMAT.finditer("".join(element.itertext())):
        explicit, flags, conversion = match.groups()
        if conversion in ("%", "n"):
            continue
        if "<" in flags:
            index = previous_index
        elif explicit:
            index = int(explicit)
        else:
            implicit_index += 1
            index = implicit_index
        signature[index, conversion] += 1
        previous_index = index
    return signature


def read_strings(directory, errors):
    strings = {}
    for path in sorted(directory.glob("*.xml")):
        for element in ET.parse(path).getroot().findall("string"):
            name = element.attrib["name"]
            if name in strings:
                errors.append(f"{path}: duplicate string {name}")
            strings[name] = element
    return strings


def check(resource_dir):
    errors = []
    base = read_strings(resource_dir / "values", errors)
    required = {name: entry for name, entry in base.items() if entry.get("translatable") != "false"}
    if not required:
        errors.append("No default translatable strings found")
    declared = [entry.attrib[ANDROID_NAME] for entry in
                ET.parse(resource_dir / "xml/locales_config.xml").getroot()]
    if len(declared) != len(set(declared)):
        errors.append("Duplicate locale in locales_config.xml")
    if "en" not in declared:
        errors.append("Default English locale is not declared")

    locales = {}
    for directory in sorted(resource_dir.glob("values-*")):
        qualifier = re.fullmatch(r"values-([a-z]{2,3})(?:-r([A-Z]{2}|\d{3}))?", directory.name)
        if qualifier:
            language, region = qualifier.groups()
            locales[language + (f"-{region}" if region else "")] = directory
    for locale in sorted(set(locales) - set(declared)):
        errors.append(f"{locale}: translated locale is not declared")
    for locale in declared:
        if locale == "en":
            print(f"en: {len(required)} default strings")
            continue
        if locale not in locales:
            errors.append(f"{locale}: declared locale has no resource directory")
            continue
        translated = read_strings(locales[locale], errors)
        missing = set(required) - set(translated)
        extra = set(translated) - set(base)
        forbidden = set(translated) & (set(base) - set(required))
        for label, names in (("missing", missing), ("unknown", extra), ("nontranslatable", forbidden)):
            if names:
                errors.append(f"{locale}: {label} strings: {', '.join(sorted(names))}")
        for name in sorted(set(required) & set(translated)):
            if arguments(required[name]) != arguments(translated[name]):
                errors.append(f"{locale}: format arguments differ for {name}")
        print(f"{locale}: {len(set(required) & set(translated))}/{len(required)} strings")
    for error in errors:
        print(f"ERROR: {error}", file=sys.stderr)
    if errors:
        return 1
    print(f"PASS: {len(declared)} locales; string coverage and format arguments match.")
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--res-dir", type=Path,
                        default=Path(__file__).resolve().parents[1] / "app/src/main/res")
    args = parser.parse_args()
    try:
        return check(args.res_dir)
    except (OSError, ET.ParseError, KeyError) as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
