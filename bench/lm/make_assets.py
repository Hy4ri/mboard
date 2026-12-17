#!/usr/bin/env python3
"""Turn the n-gram builds in out_{en,ar,jo}/ into the keyboard's assets.

  next_<code>.tsv, context_<code>.tsv  `<context>\t<total>\t<word>:<count>...` (counts kept for probabilities)
  jordanian_next.tsv                   Jordanian one- and two-word contexts in the same format, plus the
                                       hand-curated rows of the old file
  jordanian.tsv                        `word\ttier` dialect vocabulary: old curated list + corpus words
  words_en.tsv                         frequencies refreshed from the corpus; contractions kept whole

Usage: python3 -I bench/lm/make_assets.py [--assets DIR] [--next-rows N] [--context-rows N] [--width N]
"""
import argparse
import os
import re

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", ".."))
SEEDS = os.path.join(HERE, "seeds")


def read_rows(path, limit, width):
    out = []
    with open(path, encoding="utf-8") as f:
        for line in f:
            parts = line.rstrip("\n").split("\t")
            if len(parts) < 3:
                continue
            out.append((parts[0], int(parts[1]), parts[2 : 2 + width]))
            if len(out) >= limit:
                break
    return out


def write_rows(path, rows):
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        for ctx, total, words in rows:
            f.write(ctx + "\t" + str(total) + "\t" + "\t".join(words) + "\n")


def key(word):
    w = word.lower()
    return "".join(c for c in w if not ("\u064b" <= c <= "\u065f" or c in "\u0670\u0640'\u2019"))


def old_curated(path):
    """Old jordanian_next.tsv rows (`ctx\tw1\tw2...`, no counts) as synthetic counts: rank 1 = 30, then fewer."""
    rows = {}
    if not os.path.exists(path):
        return rows
    with open(path, encoding="utf-8") as f:
        for line in f:
            parts = line.rstrip("\n").split("\t")
            if len(parts) < 2 or parts[1].isdigit():
                continue
            rows[key(parts[0])] = {w: max(30 - 4 * i, 6) for i, w in enumerate(parts[1:]) if w}
    return rows


def jordanian_next(assets, width, source_dir=None, next_rows=30000, context_rows=60000):
    rows = {}
    for name, limit in (("next_jo.tsv", next_rows), ("context_jo.tsv", context_rows)):
        for ctx, total, words in read_rows(os.path.join(source_dir or os.path.join(HERE, "out_jo"), name), limit, width):
            counts = {}
            for item in words:
                w, _, c = item.rpartition(":")
                counts[w] = int(c)
            rows[ctx] = [total, counts]
    for ctx, counts in old_curated(os.path.join(SEEDS, "jordanian_next.tsv")).items():
        row = rows.setdefault(ctx, [0, {}])
        for w, c in counts.items():
            row[1][w] = row[1].get(w, 0) + c
            row[0] += c
    out = []
    for ctx, (total, counts) in rows.items():
        best = sorted(counts.items(), key=lambda x: -x[1])[:width]
        out.append((ctx, total, [f"{w}:{c}" for w, c in best]))
    out.sort(key=lambda r: -r[1])
    return out


def jordanian_vocabulary(assets):
    tiers = {}
    path = os.path.join(SEEDS, "jordanian.tsv")
    with open(path, encoding="utf-8") as f:
        for line in f:
            parts = line.rstrip("\n").split("\t")
            if len(parts) == 2 and parts[1] in ("1", "2", "3"):
                tiers[parts[0]] = int(parts[1])
    curated = len(tiers)
    with open(os.path.join(HERE, "out_jo", "unigram_jo.tsv"), encoding="utf-8") as f:
        for line in f:
            w, c = line.rstrip("\n").split("\t")
            c = int(c)
            # Shami counts are weighted x3; 12 means at least four real uses.
            tier = 1 if c >= 300 else 2 if c >= 60 else 3 if c >= 12 else 0
            if tier and len(w) >= 1 and re.fullmatch(r"[\u0621-\u064a]+", w):
                tiers[w] = min(tiers.get(w, 9), tier)
    return curated, sorted(tiers.items(), key=lambda x: (x[1], x[0]))


def english_words(assets):
    """Old 25k list with corpus frequencies; split contraction halves drop, whole contractions join."""
    old = []
    with open(os.path.join(SEEDS, "words_en.tsv"), encoding="utf-8") as f:
        for line in f:
            w, c = line.rstrip("\n").split("\t")
            old.append((w, int(c)))
    uni = {}
    order = []
    with open(os.path.join(HERE, "out_en", "unigram_en.tsv"), encoding="utf-8") as f:
        for line in f:
            w, c = line.rstrip("\n").split("\t")
            uni[w.lower()] = int(c)
            order.append(w)
    # Keep the dictionary's frequency scale so absolute thresholds in WordDictionary still mean the same.
    shared = [w for w, _ in old if w in uni]
    scale = sum(c for w, c in old if w in uni) / max(1, sum(uni[w] for w in shared))
    out = {}
    for w, c in old:
        out[w] = round(uni[w] * scale) if w in uni else max(1, c // 4)
    added = 0
    for w in order:
        lw = w.lower()
        if "'" in lw and lw not in out and uni[lw] * scale >= 2000 and re.fullmatch(r"[a-z]+'[a-z]+", lw):
            # I'm, I'll keep their capital; other contractions are lowercase like the rest of the list.
            out[w if w.lower().startswith("i'") else lw] = round(uni[lw] * scale)
            added += 1
    # A subtitle top-list is not a spelling dictionary: technical words and inflections can
    # be absent altogether. SCOWL validates their spelling; only the training corpus supplies
    # frequency. Unobserved valid words get the minimum score, protecting them on space
    # without promoting them above observed completions.
    with open(os.path.join(SEEDS, "scowl_en.txt"), encoding="utf-8") as f:
        for line in f:
            w = line.strip()
            if re.fullmatch(r"[a-z]{2,32}", w):
                out.setdefault(w, max(1, round(uni.get(w, 0) * scale)))
    rows = sorted(out.items(), key=lambda x: (-x[1], x[0]))
    return added, scale, rows


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--assets", default=os.path.join(REPO, "app", "src", "main", "assets"))
    ap.add_argument("--next-rows", type=int, default=30000)
    ap.add_argument("--context-rows", type=int, default=60000)
    ap.add_argument("--width", type=int, default=8)
    ap.add_argument("--dialect-source", default=os.path.join(HERE, "out_jo"))
    ap.add_argument("--en-source", default=os.path.join(HERE, "out_en"))
    ap.add_argument("--ar-source", default=os.path.join(HERE, "out_ar"))
    ap.add_argument("--es-source", default=os.path.join(HERE, "out_es"))
    ap.add_argument("--only-spanish", action="store_true", help="Build words_es.tsv, next_es.tsv, and context_es.tsv from --es-source")
    ap.add_argument("--es-min-word-count", type=int, default=15)
    ap.add_argument("--es-max-words", type=int, default=120000)
    ap.add_argument("--only-continuations", action="store_true", help="Refresh next_* and context_* (and jordanian_next.tsv unless --skip-jordanian-next) only")
    ap.add_argument("--skip-jordanian-next", action="store_true", help="Keep existing jordanian_next.tsv unchanged in --only-continuations mode")
    ap.add_argument("--only-english-words", action="store_true", help="Refresh English vocabulary only; preserve all continuation and Arabic assets")
    ap.add_argument("--only-jordanian-next", action="store_true", help="Refresh continuation counts only; preserve lexical spelling guards")
    ap.add_argument("--only-arabic-stem", action="store_true", help="Copy/prune only stem_next_{ar,jo}.tsv into assets; preserve all other assets")
    ap.add_argument("--stem-source-ar", default=os.path.join(HERE, "out_ar"))
    ap.add_argument("--stem-source-jo", default=os.path.join(HERE, "out_jo_split"))
    a = ap.parse_args()
    exclusive_modes = [a.only_continuations, a.only_english_words, a.only_jordanian_next, a.only_arabic_stem, a.only_spanish]
    if sum(1 for m in exclusive_modes if m) > 1:
        ap.error("choose only one asset-only mode")
    if a.only_spanish:
        es_word_re = re.compile(r"^[a-záéíóúüñ]{2,32}$")
        es_singles = {"a", "e", "o", "u", "y"}
        uni_path = os.path.join(a.es_source, "unigram_es.tsv")
        raw_words = {}
        with open(uni_path, encoding="utf-8") as f:
            for line in f:
                parts = line.rstrip("\n").split("\t")
                if len(parts) < 2:
                    continue
                w = parts[0].strip().lower()
                try:
                    c = int(parts[1])
                except ValueError:
                    continue
                if c < a.es_min_word_count:
                    continue
                if w in es_singles or es_word_re.match(w):
                    raw_words[w] = raw_words.get(w, 0) + c
        ordered = sorted(raw_words.items(), key=lambda x: (-x[1], x[0]))[: a.es_max_words]
        total_raw = max(1, sum(c for _, c in ordered))
        # Match words_en.tsv's frequency mass so WordDictionary thresholds calibrate identically.
        en_mass = 730_587_764.0
        scale = en_mass / total_raw
        words = [(w, max(1, round(c * scale))) for w, c in ordered]
        words.sort(key=lambda x: (-x[1], x[0]))
        with open(os.path.join(a.assets, "words_es.tsv"), "w", encoding="utf-8", newline="\n") as out:
            for w, c in words:
                out.write(f"{w}\t{c}\n")
        es_next_rows = a.next_rows if a.next_rows != 30000 else 60000
        es_context_rows = a.context_rows if a.context_rows != 60000 else 200000
        es_width = a.width if a.width != 8 else 12
        next_rows = read_rows(os.path.join(a.es_source, "next_es.tsv"), es_next_rows, es_width)
        ctx_rows = read_rows(os.path.join(a.es_source, "context_es.tsv"), es_context_rows, es_width)
        write_rows(os.path.join(a.assets, "next_es.tsv"), next_rows)
        write_rows(os.path.join(a.assets, "context_es.tsv"), ctx_rows)
        print(
            f"spanish assets written (words={len(words)}, scale={scale:.4f}, "
            f"next={len(next_rows)}, context={len(ctx_rows)}, width={es_width})"
        )
        return
    if a.only_continuations:
        for code, src in (("en", a.en_source), ("ar", a.ar_source)):
            write_rows(os.path.join(a.assets, f"next_{code}.tsv"), read_rows(os.path.join(src, f"next_{code}.tsv"), a.next_rows, a.width))
            write_rows(
                os.path.join(a.assets, f"context_{code}.tsv"),
                read_rows(os.path.join(src, f"context_{code}.tsv"), a.context_rows, a.width),
            )
        jo_msg = "unchanged"
        if not a.skip_jordanian_next:
            jo = jordanian_next(a.assets, a.width, a.dialect_source, a.next_rows, a.context_rows)
            write_rows(os.path.join(a.assets, "jordanian_next.tsv"), jo)
            jo_msg = str(len(jo))
        print(f"continuations updated (next={a.next_rows}, context={a.context_rows}, width={a.width}, jo={jo_msg})")
        return
    if a.only_arabic_stem:
        ar_rows = read_rows(os.path.join(a.stem_source_ar, "stem_next_ar.tsv"), a.next_rows, a.width)
        jo_rows = read_rows(os.path.join(a.stem_source_jo, "stem_next_jo.tsv"), a.next_rows, a.width)
        write_rows(os.path.join(a.assets, "stem_next_ar.tsv"), ar_rows)
        write_rows(os.path.join(a.assets, "stem_next_jo.tsv"), jo_rows)
        print("stem_next_ar.tsv and stem_next_jo.tsv copied/pruned; lexical and continuation assets unchanged")
        return
    if a.only_english_words:
        added, scale, words = english_words(a.assets)
        with open(os.path.join(a.assets, "words_en.tsv"), "w", encoding="utf-8", newline="\n") as f:
            for w, c in words:
                f.write(f"{w}\t{c}\n")
        print(f"words_en {len(words)} (+{added} contractions, scale {scale:.4f}); other assets unchanged")
        return
    if a.only_jordanian_next:
        jo = jordanian_next(a.assets, a.width, a.dialect_source)
        write_rows(os.path.join(a.assets, "jordanian_next.tsv"), jo)
        print(f"jordanian_next rows {len(jo)}; lexical assets unchanged")
        return
    for code in ("en", "ar"):
        write_rows(os.path.join(a.assets, f"next_{code}.tsv"), read_rows(os.path.join(HERE, f"out_{code}", f"next_{code}.tsv"), a.next_rows, a.width))
        write_rows(
            os.path.join(a.assets, f"context_{code}.tsv"),
            read_rows(os.path.join(HERE, f"out_{code}", f"context_{code}.tsv"), a.context_rows, a.width),
        )
    jo = jordanian_next(a.assets, a.width, a.dialect_source)
    curated, vocab = jordanian_vocabulary(a.assets)
    write_rows(os.path.join(a.assets, "jordanian_next.tsv"), jo)
    with open(os.path.join(a.assets, "jordanian.tsv"), "w", encoding="utf-8", newline="\n") as f:
        for w, t in vocab:
            f.write(f"{w}\t{t}\n")
    added, scale, words = english_words(a.assets)
    with open(os.path.join(a.assets, "words_en.tsv"), "w", encoding="utf-8", newline="\n") as f:
        for w, c in words:
            f.write(f"{w}\t{c}\n")
    print(f"jordanian_next rows {len(jo)}, jordanian vocab {len(vocab)} (curated {curated})")
    print(f"words_en {len(words)} (+{added} contractions, scale {scale:.4f})")


if __name__ == "__main__":
    main()
