#!/usr/bin/env python3
"""Verify integrity and expected mutations of an Android user_words.xml SharedPreferences file."""

import argparse
import json
import sys
import xml.etree.ElementTree as ET


def main() -> int:
    parser = argparse.ArgumentParser(description="Validate user_words.xml store integrity.")
    parser.add_argument("xml_path", help="Path to user_words.xml pulled from device")
    parser.add_argument("--lang", default="en", help="Language code to check (default: en)")
    parser.add_argument("--absent", action="append", default=[], help="Word that must be absent everywhere")
    parser.add_argument("--present", action="append", default=[], help="Word that must be present in words")
    args = parser.parse_args()

    try:
        tree = ET.parse(args.xml_path)
    except Exception as exc:
        print(f"FAIL: XML parse error: {exc}")
        return 1

    root = tree.getroot()
    if root.tag != "map":
        print(f"FAIL: unexpected root tag <{root.tag}>")
        return 1

    tables: dict[str, dict] = {}
    for elem in root.findall("string"):
        name = elem.attrib.get("name", "")
        raw = elem.text or ""
        try:
            parsed = json.loads(raw)
        except Exception as exc:
            print(f"FAIL: key '{name}' is not valid JSON: {exc}")
            return 1
        if not isinstance(parsed, dict):
            print(f"FAIL: key '{name}' JSON is not an object")
            return 1
        tables[name] = parsed

    # Validate pair key shape across all *_next tables.
    for name, obj in tables.items():
        if name.endswith("_next"):
            for pair_key, val in obj.items():
                parts = pair_key.split(" ")
                if len(parts) != 2 or not parts[0] or not parts[1]:
                    print(f"FAIL: malformed pair key {pair_key!r} in {name}")
                    return 1
                if not isinstance(val, list) or len(val) < 3:
                    print(f"FAIL: malformed pair value for {pair_key!r} in {name}")
                    return 1

    lang = args.lang
    words = tables.get(lang, {})
    pairs = tables.get(f"{lang}_next", {})
    rejections = tables.get(f"{lang}_rejections", {})

    errors: list[str] = []

    for w in args.absent:
        k = w.lower()
        if k in words:
            errors.append(f"absent word '{w}' still present in '{lang}'")
        for pair_key in pairs:
            prev, nxt = pair_key.split(" ", 1)
            if prev == k or nxt == k:
                errors.append(f"absent word '{w}' still present in pair '{pair_key}'")
        for rej_key, val in rejections.items():
            typed = val[0].lower() if isinstance(val, list) and val else rej_key.split("\t", 1)[0].lower()
            if typed == k:
                errors.append(f"absent word '{w}' still present in rejection '{rej_key}'")

    for w in args.present:
        k = w.lower()
        if k not in words:
            errors.append(f"expected word '{w}' missing from '{lang}'")

    if errors:
        for err in errors:
            print(f"FAIL: {err}")
        return 1

    print(
        f"PASS: parsed {len(tables)} tables "
        f"({lang}={len(words)} words, {lang}_next={len(pairs)} pairs, {lang}_rejections={len(rejections)} rejections)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
