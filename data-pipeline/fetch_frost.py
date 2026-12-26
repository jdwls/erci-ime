#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""按 frost-upstream.json 的固定 commit/SHA-256 下载白霜主词库原始表（约 18.4 MB）。

用法：python fetch_frost.py [--raw-dir data-pipeline/raw-frost] [--base-url URL]
已存在且哈希正确的文件直接跳过。脚本只下载数据，不执行上游代码。
"""
from __future__ import annotations
import argparse, hashlib, json, os, time, urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
DEFAULT_RAW = HERE / "raw-frost"
OFFICIAL = "https://raw.githubusercontent.com/gaboolic/rime-frost/{commit}/{path}"


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for block in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--raw-dir", default=str(DEFAULT_RAW))
    ap.add_argument("--base-url", default=OFFICIAL, help="可选镜像模板，须含 {commit} 与 {path}")
    args = ap.parse_args()
    meta = json.loads((HERE / "frost-upstream.json").read_text(encoding="utf-8"))
    root = Path(args.raw_dir)
    for item in meta["files"]:
        rel = item["path"]
        dest = root / rel
        if dest.is_file() and dest.stat().st_size == item["bytes"] and sha256(dest) == item["sha256"]:
            print("OK existing", rel)
            continue
        dest.parent.mkdir(parents=True, exist_ok=True)
        url = args.base_url.format(commit=meta["commit"], path=urllib.request.quote(rel))
        last = None
        for attempt in range(1, 5):
            try:
                req = urllib.request.Request(url, headers={"User-Agent": "erci-ime-frost-pinned-fetch"})
                with urllib.request.urlopen(req, timeout=120) as resp:
                    data = resp.read()
                if len(data) != item["bytes"] or hashlib.sha256(data).hexdigest() != item["sha256"]:
                    raise ValueError("size or sha256 mismatch")
                tmp = dest.with_suffix(dest.suffix + ".part")
                tmp.write_bytes(data)
                os.replace(tmp, dest)
                print("downloaded", rel, len(data))
                last = None
                break
            except Exception as exc:  # network/校验错误重试，四轮后如实失败
                last = exc
                print(f"retry {attempt}/4 {rel}: {exc}")
                time.sleep(attempt * 2)
        if last is not None:
            raise SystemExit(f"无法获取 {rel}: {last}\n请检查网络，或从 {meta['repository']} 的固定 commit {meta['commit']} 手工下载同名文件到 {root}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
