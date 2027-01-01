#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Build a deterministic, mmap-friendly Chinese word n-gram context model.

Training data (downloaded beforehand into build/, not committed):
  pleisto/wikipedia-cn-20230720-filtered, completion texts, CC-BY-SA-3.0
  https://huggingface.co/datasets/pleisto/wikipedia-cn-20230720-filtered

Word vocabulary is selected from the existing ERCI Frost lexicon asset (first 60k
by weight); text is tokenized with MIT-licensed jieba. Raw text is never written
into the model, only word strings, counts and their integer IDs.

File format ERCI-NG1 (little endian, header 128 bytes):
  0  magic 8 bytes "ERCI-NG1"
  8  u32 version=1
 12  u32 headerBytes=128
 16  u32 vocabCount (<=65535)
 20  u32 flags=0
 24  u64 totalTokens (sum of unigram counts in model vocab)
 32  u32 vocabOffset
 36  u32 vocabBytes
 40  u32 unigramOffset      vocabCount * u32
 44  u32 followOffset       vocabCount * u32
 48  u32 bigramOffset
 52  u32 bigramCount        records sorted by u32 key=(prev<<16)|cur: key u32,count u32
 56  u32 trigramOffset
 60  u32 trigramCount       records sorted by u64 key=(prev2<<32)|(prev1<<16)|cur:
 64  u64 fileBytes                   key u64,count u16(saturated)
 72..127 zero reserved
 vocabOffset: repeated (u16 utf8Len, utf8 bytes), ID = index.
"""
from __future__ import annotations

import argparse
import collections
import hashlib
import heapq
import json
import os
import struct
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
LEXICON = os.path.join(ROOT, "app-mobile", "src", "main", "assets", "lexicon.bin")
DEFAULT_CORPUS = os.path.join(ROOT, "build", "wiki-zh-20230720-filtered.json")
DEFAULT_OUT = os.path.join(ROOT, "build", "context-zh-v1.erng")
DEFAULT_REPORT = os.path.join(ROOT, "build", "context-ngram-report.json")
MAGIC = b"ERCI-NG1"
HEADER_BYTES = 128
HARD_LIMIT = 80_000_000
HEADER = struct.Struct("<8sIIIIQIIIIIIIIQ")
assert HEADER.size == 72


def load_lexicon_words(path: str):
    raw = open(path, "rb").read()
    if raw[:4] != b"ERCI" or struct.unpack_from("<H", raw, 4)[0] != 1:
        raise SystemExit("bad ERCI lexicon header")
    n = struct.unpack_from("<I", raw, 6)[0]
    pos = 10
    best = {}
    for _ in range(n):
        pl = raw[pos]; pos += 1
        pos += pl
        wl = raw[pos]; pos += 1
        word = raw[pos:pos + wl].decode("utf-8"); pos += wl
        freq = struct.unpack_from("<I", raw, pos)[0]; pos += 4
        if word not in best or freq > best[word]:
            best[word] = freq
    if pos != len(raw):
        raise SystemExit("lexicon trailing bytes")
    return best


def select_vocab(best: dict[str, int], count: int, tokenizer_freq: dict[str, int]):
    # jieba's corpus frequencies rank everyday words much better than Rime weights;
    # restrict candidates to the existing ERCI lexicon so model IDs cover real candidates.
    ordered = heapq.nlargest(count, best.keys(), key=lambda w: (tokenizer_freq.get(w, 0), best[w], w))
    return ordered


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--corpus", default=DEFAULT_CORPUS)
    ap.add_argument("--lexicon", default=LEXICON)
    ap.add_argument("--out", default=DEFAULT_OUT)
    ap.add_argument("--report", default=DEFAULT_REPORT)
    ap.add_argument("--budget", type=int, default=HARD_LIMIT)
    ap.add_argument("--vocab", type=int, default=60000)
    ap.add_argument("--max-docs", type=int, default=0)
    ap.add_argument("--progress-every", type=int, default=25000)
    args = ap.parse_args(argv)
    if not (256 <= args.vocab <= 65535) or not (1_000_000 <= args.budget <= HARD_LIMIT):
        raise SystemExit("vocab or budget out of bounds")
    if not os.path.isfile(args.corpus):
        raise SystemExit("missing corpus: " + args.corpus)
    t0 = time.time()
    # Isolated --target build/pydeps; caller sets PYTHONPATH.
    import ijson
    import jieba
    jieba.setLogLevel(30)
    jieba.initialize()

    best = load_lexicon_words(args.lexicon)
    vocab_words = select_vocab(best, args.vocab, jieba.dt.FREQ)
    vocab = {w: i for i, w in enumerate(vocab_words)}
    V = len(vocab_words)
    print(f"[init] lexicon unique={len(best)} selected={V} elapsed={time.time()-t0:.1f}s", flush=True)
    uni = [0] * V
    follow = [0] * V
    bigram: dict[int, int] = {}
    trigram: dict[int, int] = {}
    docs = 0
    kept_tokens = 0
    all_tokens = 0
    corpus_hash = hashlib.sha256()
    with open(args.corpus, "rb") as raw:
        # Streaming keeps peak RAM tied to ngram counters, not parsed JSON objects.
        for text in ijson.items(raw, "item.completion"):
            docs += 1
            if args.max_docs and docs > args.max_docs:
                break
            prev2 = -1
            prev1 = -1
            for token in jieba.cut(text, HMM=False):
                all_tokens += 1
                wid = vocab.get(token)
                if wid is None:
                    if token == "":
                        continue
                    prev2 = -1
                    prev1 = -1
                    continue
                kept_tokens += 1
                uni[wid] += 1
                if prev1 >= 0:
                    key = (prev1 << 16) | wid
                    bigram[key] = bigram.get(key, 0) + 1
                    follow[prev1] += 1
                    if prev2 >= 0:
                        tri = (prev2 << 32) | (prev1 << 16) | wid
                        trigram[tri] = trigram.get(tri, 0) + 1
                prev2, prev1 = prev1, wid
            if docs % args.progress_every == 0:
                print(f"[pass] docs={docs} kept={kept_tokens} bigrams={len(bigram)} trigrams={len(trigram)} elapsed={time.time()-t0:.1f}s", flush=True)
    raw_hash = None
    with open(args.corpus, "rb") as raw:
        for chunk in iter(lambda: raw.read(8 << 20), b""):
            corpus_hash.update(chunk)
    raw_hash = corpus_hash.hexdigest()
    print(f"[count] docs={docs} tokens_seen={all_tokens} kept={kept_tokens} coverage={kept_tokens/max(1,all_tokens):.2%} bigram_unique={len(bigram)} trigram_unique={len(trigram)} elapsed={time.time()-t0:.1f}s", flush=True)

    bigram_unique_seen = len(bigram)
    trigram_unique_seen = len(trigram)
    # Deterministic byte layout and hard budget.
    vbytes = bytearray()
    for w in vocab_words:
        b = w.encode("utf-8")
        if not (1 <= len(b) <= 65535):
            raise SystemExit("invalid vocabulary utf8 length")
        vbytes += struct.pack("<H", len(b)) + b
    vocab_offset = HEADER_BYTES
    uni_offset = vocab_offset + len(vbytes)
    follow_offset = uni_offset + V * 4
    bigram_offset = follow_offset + V * 4
    overhead = bigram_offset
    if overhead + 10 > args.budget:
        raise SystemExit("vocab/header overhead exceeds budget")
    available = args.budget - overhead
    # 70% for bigram records, rest trigram; unused capacity flows into trigram.
    bg_max = min(len(bigram), (available * 70 // 100) // 8)
    if bg_max < len(bigram):
        bg_items = heapq.nlargest(bg_max, bigram.items(), key=lambda kv: (kv[1], -kv[0]))
    else:
        bg_items = list(bigram.items())
    bg_items.sort(key=lambda kv: kv[0])
    bg_count = len(bg_items)
    tri_max = (available - bg_count * 8) // 10
    tri_count = min(len(trigram), tri_max)
    if tri_count < len(trigram):
        tri_items = heapq.nlargest(tri_count, trigram.items(), key=lambda kv: (kv[1], -kv[0]))
    else:
        tri_items = list(trigram.items())
    tri_sorted = sorted(tri_items, key=lambda kv: kv[0])
    tri_count = len(tri_sorted)
    bg_offset = bigram_offset
    tri_offset = bg_offset + bg_count * 8
    file_bytes = tri_offset + tri_count * 10
    if file_bytes > args.budget:
        raise SystemExit(f"budget exceeded: {file_bytes} > {args.budget}")

    # Drop huge training dicts before writing the compact output.
    bigram = trigram = None
    del tri_items
    out_dir = os.path.dirname(os.path.abspath(args.out)); os.makedirs(out_dir, exist_ok=True)
    tmp = args.out + ".part"
    h = hashlib.sha256()
    def emit(fh, data: bytes):
        fh.write(data); h.update(data)
    with open(tmp, "wb") as fh:
        header = bytearray(HEADER_BYTES)
        HEADER.pack_into(header, 0, MAGIC, 1, HEADER_BYTES, V, 0, sum(uni),
                         vocab_offset, len(vbytes), uni_offset, follow_offset,
                         bg_offset, bg_count, tri_offset, tri_count, file_bytes)
        emit(fh, bytes(header))
        emit(fh, bytes(vbytes))
        emit(fh, struct.pack(f"<{V}I", *[min(x, 0xFFFFFFFF) for x in uni]))
        emit(fh, struct.pack(f"<{V}I", *[min(x, 0xFFFFFFFF) for x in follow]))
        batch = bytearray()
        for key, count in bg_items:
            batch += struct.pack("<II", key, min(count, 0xFFFFFFFF))
            if len(batch) >= 1 << 20:
                emit(fh, bytes(batch)); batch.clear()
        if batch:
            emit(fh, bytes(batch)); batch.clear()
        del bg_items
        for key, count in tri_sorted:
            batch += struct.pack("<QH", key, min(count, 65535))
            if len(batch) >= 1 << 20:
                emit(fh, bytes(batch)); batch.clear()
        if batch:
            emit(fh, bytes(batch))
        fh.flush(); os.fsync(fh.fileno())
    actual = os.path.getsize(tmp)
    if actual != file_bytes or actual > HARD_LIMIT or actual > args.budget:
        os.remove(tmp)
        raise SystemExit(f"size invariant failed: {actual} vs {file_bytes}, hard={HARD_LIMIT}")
    os.replace(tmp, args.out)
    sha = h.hexdigest()
    report = {
        "schema": "ERCI-NG1", "model_version": 1, "output": os.path.abspath(args.out),
        "bytes": actual, "hard_limit": HARD_LIMIT, "budget": args.budget, "sha256": sha,
        "vocab": V, "docs": docs, "tokens_seen": all_tokens, "kept_tokens": kept_tokens,
        "coverage": round(kept_tokens / max(1, all_tokens), 6),
        "total_ngram_tokens": sum(uni), "bigram_records": bg_count,
        "bigram_unique_seen": bigram_unique_seen, "trigram_records": tri_count,
        "trigram_unique_seen": trigram_unique_seen, "trigram_kept_fraction": round(tri_count / max(1, trigram_unique_seen), 6),
        "vocab_bytes": len(vbytes), "header_bytes": HEADER_BYTES,
        "offsets": {"unigram": uni_offset, "follow": follow_offset, "bigram": bg_offset, "trigram": tri_offset},
        "score_model": {"lambda_trigram": 0.60, "lambda_bigram_with_trigram": 0.25,
                        "lambda_unigram_with_trigram": 0.15, "lambda_bigram": 0.75,
                        "lambda_unigram_with_bigram": 0.25},
        "corpus": {"id": "pleisto/wikipedia-cn-20230720-filtered", "license": "CC-BY-SA-3.0",
                   "sha256": raw_hash, "text_field": "completion"},
        "tokenizer": {"name": "jieba", "version": getattr(jieba, "__version__", "unknown"), "hmm": False, "license": "MIT"},
        "vocabulary_source": {"path": "app-mobile/src/main/assets/lexicon.bin", "selection": "top jieba corpus frequency within lexicon", "count": V},
        "elapsed_sec": round(time.time() - t0, 2),
    }
    with open(args.report, "w", encoding="utf-8") as fh:
        json.dump(report, fh, ensure_ascii=False, indent=2)
    print(f"[out] {args.out} bytes={actual} ({actual/1e6:.2f}MB) sha256={sha}", flush=True)
    print(f"[out] bigram={bg_count} trigram={tri_count} vocab={V} coverage={report['coverage']:.2%} elapsed={report['elapsed_sec']}s", flush=True)
    print(f"[report] {args.report}", flush=True)
    return 0


if __name__ == "__main__":
    main()
