#!/usr/bin/env python3
"""Generate a full-size Android SharedPreferences XML (user_words.xml) for device testing."""

import json
import sys
import time
from xml.sax.saxutils import escape

EN_PREFIXES = [
    "proj", "meet", "sched", "build", "bench",
    "keyb", "lang", "word", "note", "task",
]

AR_STEMS = [
    "مرحبا", "شكرا", "مساء", "صباح", "اليوم",
    "غدا", "مشروع", "رسالة", "مكتب", "كتاب",
]

AR_LETTERS = "ابتثجحخدذرزسشصضطظعغفقكلمنهوي"


def en_tag(n: int) -> str:
    chars = []
    x = n
    for _ in range(4):
        chars.append(chr(ord("a") + (x % 26)))
        x //= 26
    return "".join(chars)


def ar_tag(n: int) -> str:
    chars = []
    x = n
    base = len(AR_LETTERS)
    for _ in range(3):
        chars.append(AR_LETTERS[x % base])
        x //= base
    return "".join(chars)


def build_data() -> dict[str, str]:
    now_ms = int(time.time() * 1000)
    clock = 1

    def tick() -> int:
        nonlocal clock
        clock += 1
        return clock

    # English words (3,000 total)
    en_words: dict[str, list] = {}
    en_words["zephyrx"] = ["zephyrx", 38, tick(), now_ms]
    en_words["the"] = ["the", 25, tick(), now_ms]
    en_words["teh"] = ["teh", 15, tick(), now_ms]
    en_words["beforezeph"] = ["beforezeph", 20, tick(), now_ms]
    en_words["afterzeph"] = ["afterzeph", 18, tick(), now_ms]
    en_words["prevteh"] = ["prevteh", 16, tick(), now_ms]
    en_words["afterteh"] = ["afterteh", 14, tick(), now_ms]

    idx = 0
    while len(en_words) < 3000:
        w = f"{EN_PREFIXES[idx % len(EN_PREFIXES)]}{en_tag(idx)}"
        if w not in en_words:
            count = (idx % 40) + 1
            en_words[w] = [w, count, tick(), now_ms]
        idx += 1

    # English pairs (5,000 total)
    en_pairs: dict[str, list] = {
        "beforezeph zephyrx": ["zephyrx", 12, tick(), now_ms],
        "zephyrx afterzeph": ["afterzeph", 9, tick(), now_ms],
        "prevteh teh": ["teh", 6, tick(), now_ms],
        "prevteh the": ["the", 8, tick(), now_ms],
        "teh afterteh": ["afterteh", 5, tick(), now_ms],
    }
    p_idx = 0
    while len(en_pairs) < 5000:
        prev = f"prev{en_tag(p_idx % 500)}"
        nxt = f"next{en_tag(p_idx // 500)}{en_tag(p_idx % 10)}"
        k = f"{prev} {nxt}"
        if k not in en_pairs:
            en_pairs[k] = [nxt, (p_idx % 10) + 2, tick(), now_ms]
        p_idx += 1

    # Arabic words (3,000 total)
    ar_words: dict[str, list] = {}
    for i in range(3000):
        w = f"{AR_STEMS[i % len(AR_STEMS)]}{ar_tag(i)}"
        ar_words[w] = [w, (i % 40) + 1, tick(), now_ms]

    # Arabic pairs (5,000 total)
    ar_pairs: dict[str, list] = {}
    for i in range(5000):
        prev = f"{AR_STEMS[i % len(AR_STEMS)]}{ar_tag(i % 500)}"
        nxt = f"{AR_STEMS[(i + 3) % len(AR_STEMS)]}{ar_tag(i)}"
        ar_pairs[f"{prev} {nxt}"] = [nxt, (i % 10) + 2, tick(), now_ms]

    en_rejections = {
        "teh\tthe": ["teh", "the", tick()],
        "zephyrx\tzephyr": ["zephyrx", "zephyr", tick()],
    }

    return {
        "en": json.dumps(en_words, ensure_ascii=False, separators=(",", ":")),
        "ar": json.dumps(ar_words, ensure_ascii=False, separators=(",", ":")),
        "en_next": json.dumps(en_pairs, ensure_ascii=False, separators=(",", ":")),
        "ar_next": json.dumps(ar_pairs, ensure_ascii=False, separators=(",", ":")),
        "en_rejections": json.dumps(en_rejections, ensure_ascii=False, separators=(",", ":")),
    }


def main() -> None:
    data = build_data()
    out = sys.stdout
    out.write("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n")
    out.write("<map>\n")
    for key, value in data.items():
        escaped = escape(value, {'"': "&quot;", "'": "&apos;"})
        out.write(f'    <string name="{escape(key)}">{escaped}</string>\n')
    out.write("</map>\n")


if __name__ == "__main__":
    main()
