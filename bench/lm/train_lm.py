#!/usr/bin/env python3
"""Sentence-stream MRK2 mmap LM trainer launcher for mboard (zero third-party deps).

Streams licensed OPUS OpenSubtitles2018 training slices strictly inside rebuild.sh's
allowed byte ranges ([0, 125M) EN, [0, 125M) AR) and local Jordanian split training files,
applying build_ngrams.py's exact subtitle junk filter and bench/data/ exclusion list.

Usage:
  nix develop -c python3 -I bench/lm/train_lm.py --prototype --out bench/lm/out_lm_proto
  nix develop -c python3 -I bench/lm/train_lm.py --arch ffn --out bench/lm/out_lm_ship
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import urllib.request
import zlib

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
sys.path.insert(0, str(HERE))
import build_ngrams  # noqa: E402

OPUS_BASE = "https://object.pouta.csc.fi/OPUS-OpenSubtitles/v2018/mono"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def tokenize_sentence(line: str, lang: str, exclude_set: set) -> list[str]:
    s = line.strip()
    if not s or s in exclude_set or build_ngrams.is_subtitle_junk(s, lang):
        return []
    sents = []
    cur = []
    for m in build_ngrams.WORD_OR_BOUNDARY.finditer(s):
        tok = m.group()
        if tok in ".!?؟":
            if len(cur) >= 2:
                sents.append(" ".join(cur))
            cur = []
            continue
        k = build_ngrams.normalize_key(tok)
        if not k or len(k) > 32:
            continue
        cur.append(k)
    if len(cur) >= 2:
        sents.append(" ".join(cur))
    return sents


def prepare_opus_corpus(lang: str, out_file: Path, exclude_set: set, max_compressed_bytes: int, max_sentences: int) -> dict:
    if out_file.exists() and out_file.stat().st_size > 100_000:
        return {"path": str(out_file), "bytes": out_file.stat().st_size, "sha256": sha256_file(out_file), "cached": True}
    # Strictly stay inside [0, 125_000_000) which is the verified training-only range in rebuild.sh
    assert max_compressed_bytes <= 125_000_000, "Refusing to read outside [0, 125M) training window"
    url = f"{OPUS_BASE}/{lang}.txt.gz"
    req = urllib.request.Request(url, headers={"Range": f"bytes=0-{max_compressed_bytes - 1}"})
    decomp = zlib.decompressobj(16 + zlib.MAX_WBITS)
    out_file.parent.mkdir(parents=True, exist_ok=True)
    tmp = out_file.with_suffix(".tmp")
    written = 0
    raw_bytes = 0
    rem = ""
    with urllib.request.urlopen(req, timeout=60) as resp, tmp.open("w", encoding="utf-8", newline="\n") as fout:
        while written < max_sentences:
            chunk = resp.read(262144)
            if not chunk:
                break
            raw_bytes += len(chunk)
            try:
                text = decomp.decompress(chunk).decode("utf-8", errors="ignore")
            except zlib.error:
                break
            lines = (rem + text).split("\n")
            rem = lines.pop()
            for line in lines:
                for sent in tokenize_sentence(line, lang, exclude_set):
                    fout.write(sent + "\n")
                    written += 1
                    if written >= max_sentences:
                        break
                if written >= max_sentences:
                    break
    tmp.replace(out_file)
    return {
        "path": str(out_file),
        "source_url": url,
        "compressed_range": f"0:{raw_bytes}",
        "sentences": written,
        "bytes": out_file.stat().st_size,
        "sha256": sha256_file(out_file),
        "cached": False,
    }


def prepare_jo_corpus(out_file: Path, exclude_set: set) -> dict:
    if out_file.exists() and out_file.stat().st_size > 100_000:
        return {"path": str(out_file), "bytes": out_file.stat().st_size, "sha256": sha256_file(out_file), "cached": True}
    sources = [
        ("jo_shami_train.txt", 6),
        ("jo_sister_train.txt", 1),
        ("jo_train_1.txt", 2),
        ("jo_train_2.txt", 2),
        ("jo_train_3.txt", 2),
        ("jo_train_4a.txt", 2),
        ("jo_train_4b.txt", 2),
        ("jo_train_4c.txt", 2),
    ]
    out_file.parent.mkdir(parents=True, exist_ok=True)
    tmp = out_file.with_suffix(".tmp")
    written = 0
    src_hashes = {}
    with tmp.open("w", encoding="utf-8", newline="\n") as fout:
        for name, weight in sources:
            p = HERE / name
            src_hashes[name] = sha256_file(p)
            with p.open("r", encoding="utf-8") as fin:
                lines = fin.readlines()
            for _ in range(weight):
                for line in lines:
                    for sent in tokenize_sentence(line, "jo", exclude_set):
                        fout.write(sent + "\n")
                        written += 1
    tmp.replace(out_file)
    return {
        "path": str(out_file),
        "sources": src_hashes,
        "sentences": written,
        "bytes": out_file.stat().st_size,
        "sha256": sha256_file(out_file),
        "cached": False,
    }


def find_unigram(lang: str, explicit_dir: Path | None) -> Path:
    candidates = []
    if explicit_dir:
        candidates.append(explicit_dir / f"unigram_{lang}.tsv")
    folder = "out_jo_split" if lang == "jo" else f"out_{lang}"
    candidates.append(HERE / folder / f"unigram_{lang}.tsv")
    candidates.append(Path("/home/m57/Projects/mboard/bench/lm") / folder / f"unigram_{lang}.tsv")
    for c in candidates:
        if c.exists():
            return c
    raise FileNotFoundError(f"Could not locate unigram_{lang}.tsv in {candidates}")


def run_train(lang: str, arch: str, unigram: Path, corpus: Path, out_bin: Path,
              vocab: int, subwords: int, dim: int, hidden: int, epochs: int,
              threads: int, max_sentences: int, seed: int, lr: float) -> dict:
    cmd = [
        "java", str(HERE / "TrainLM.java"),
        "--lang", lang,
        "--arch", arch,
        "--unigram", str(unigram),
        "--corpus", str(corpus),
        "--out", str(out_bin),
        "--vocab", str(vocab),
        "--subwords", str(subwords),
        "--dim", str(dim),
        "--hidden", str(hidden),
        "--epochs", str(epochs),
        "--threads", str(threads),
        "--max-sentences", str(max_sentences),
        "--seed", str(seed),
        "--lr", str(lr),
    ]
    res = subprocess.run(cmd, check=True, capture_output=True, text=True)
    if res.stderr:
        sys.stderr.write(res.stderr)
    line = [l for l in res.stdout.strip().splitlines() if l.startswith("{")][-1]
    info = json.loads(line)
    info["sha256"] = sha256_file(out_bin)
    return info


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--prototype", action="store_true", help="Run Variant B (FFN) vs Variant C (GRU) prototype suite")
    ap.add_argument("--arch", choices=("ffn", "gru"), default="ffn")
    ap.add_argument("--langs", default="en,ar,jo")
    ap.add_argument("--out", type=Path, default=HERE / "out_lm_proto")
    ap.add_argument("--en-tables", type=Path, default=None)
    ap.add_argument("--ar-tables", type=Path, default=None)
    ap.add_argument("--jo-tables", type=Path, default=None)
    ap.add_argument("--es-tables", type=Path, default=None)
    ap.add_argument("--threads", type=int, default=6)
    ap.add_argument("--epochs", type=int, default=2)
    ap.add_argument("--max-sentences", type=int, default=350000)
    ap.add_argument("--seed", type=int, default=57485)
    ap.add_argument("--skip-existing", action="store_true", help="Reuse existing output binaries and only re-benchmark them")
    args = ap.parse_args()

    langs = [x.strip() for x in args.langs.split(",") if x.strip()]
    args.out.mkdir(parents=True, exist_ok=True)
    corpora_dir = args.out / "corpora"
    exclude_set = build_ngrams.load_exclusion_lines(str(REPO))

    corpora = {}
    for lang in langs:
        cfile = corpora_dir / f"{lang}_train.txt"
        if lang in ("en", "ar", "es"):
            corpora[lang] = prepare_opus_corpus(lang, cfile, exclude_set, 28_000_000, args.max_sentences + 5000)
        else:
            corpora[lang] = prepare_jo_corpus(cfile, exclude_set)
        print(f"[corpus] {lang}: {corpora[lang]['bytes'] // 1024} KB (sha256={corpora[lang]['sha256'][:12]})", file=sys.stderr)

    table_dirs = {"en": args.en_tables, "ar": args.ar_tables, "jo": args.jo_tables, "es": args.es_tables}
    archs = ["ffn", "gru"] if args.prototype else [args.arch]
    results = {"seed": args.seed, "corpora": corpora, "models": {}}

    for arch in archs:
        results["models"][arch] = {}
        total_bytes = 0
        for lang in langs:
            uni = find_unigram(lang, table_dirs[lang])
            vocab = 32000 if lang in ("en", "ar", "es") else 20000
            subwords = 8192
            dim = 128 if arch == "ffn" else 64
            hidden = 256 if arch == "ffn" else 128
            lr = 0.025 if arch == "ffn" else 0.020
            out_bin = args.out / (f"rerank_{lang}_{arch}.bin" if args.prototype else f"rerank_{lang}.bin")
            if args.skip_existing and out_bin.exists() and out_bin.stat().st_size > 1000:
                res = subprocess.run(["java", str(HERE / "TrainLM.java"), "--bench-only", str(out_bin)], check=True, capture_output=True, text=True)
                line = [l for l in res.stdout.strip().splitlines() if l.startswith("{")][-1]
                info = json.loads(line)
                info.update({"lang": lang, "arch": arch, "vocab": vocab, "subwords": subwords, "dim": dim, "hidden": hidden, "sha256": sha256_file(out_bin)})
                info.setdefault("dev_ppl", -1.0)
            else:
                info = run_train(
                    lang, arch, uni, Path(corpora[lang]["path"]), out_bin,
                    vocab, subwords, dim, hidden, args.epochs, args.threads,
                    args.max_sentences, args.seed, lr,
                )
            results["models"][arch][lang] = info
            total_bytes += info["bytes"]
            print(
                f"[result] {arch}/{lang}: {info['bytes']/1e6:.2f} MB, dev_ppl={info['dev_ppl']:.1f}, "
                f"open={info['open_ms']:.1f}ms, p95={info['p95_ms']:.3f}ms",
                file=sys.stderr,
            )
        results["models"][arch]["total_bytes"] = total_bytes
        if total_bytes > 100_000_000:
            raise RuntimeError(f"Combined {arch} bytes {total_bytes} exceed 100 MB budget")

    manifest_path = args.out / "lm_proto_manifest.json"
    manifest_path.write_text(json.dumps(results, indent=2, sort_keys=True) + "\n")
    print(json.dumps(results["models"], indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
