#!/usr/bin/env python3
"""Reproducibly wrap official FunASR Paraformer-large quant ONNX for sherpa-onnx.

Does NOT change graph nodes or weights. Only adds ModelProto.metadata_props and
converts the official tokens.json to sherpa's ``token id`` text format.

Inputs are downloaded outside Git (see docs/m28):
  iic/speech_paraformer-large_asr_nat-zh-cn-16k-common-vocab8404-onnx @ master
  model_quant.onnx, tokens.json, am.mvn

Dependency: pip install onnx==1.17.0 numpy==1.26.4 protobuf==4.25.5 ml_dtypes==0.4.0
Usage: python build_paraformer_onnx.py --input-dir DIR --output-dir DIR
"""
from __future__ import annotations
import argparse
import hashlib
import json
from pathlib import Path

EXPECTED_MODEL_BYTES = 238_380_216
EXPECTED_MODEL_SHA256 = "c3a06538f867c8e3d9bb9c9e1b44b126a50d732862f6c428b1b5896ee9be65c5"
VOCAB_SIZE = 8404
LFR_WINDOW_SIZE = 7
LFR_WINDOW_SHIFT = 6
FEATURE_DIM = 560


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def read_mvn_vector(text: str, tag: str) -> list[str]:
    start = text.index("[", text.index(f"<{tag}>")) + 1
    end = text.index("]", start)
    values = text[start:end].split()
    if len(values) != FEATURE_DIM:
        raise ValueError(f"{tag}: expected {FEATURE_DIM} floats, got {len(values)}")
    # Reject accidental non-finite/non-float text before putting it in model metadata.
    floats = [float(v) for v in values]
    if not all(abs(v) < 1000 for v in floats):
        raise ValueError(f"{tag}: implausible CMVN parameter")
    return values


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--input-dir", type=Path, default=Path("build/paraformer-official"))
    ap.add_argument("--output-dir", type=Path, default=Path("build/paraformer-sherpa"))
    args = ap.parse_args()
    src, dst = args.input_dir, args.output_dir
    model_path = src / "model_quant.onnx"
    if model_path.stat().st_size != EXPECTED_MODEL_BYTES or sha256(model_path) != EXPECTED_MODEL_SHA256:
        raise SystemExit("official model size/SHA-256 mismatch; refusing to wrap unknown weights")
    mvn = (src / "am.mvn").read_text(encoding="utf-8")
    shift = read_mvn_vector(mvn, "AddShift")
    scale = read_mvn_vector(mvn, "Rescale")
    tokens = json.loads((src / "tokens.json").read_text(encoding="utf-8"))
    if len(tokens) != VOCAB_SIZE or any(not isinstance(t, str) or not t or any(c.isspace() for c in t) for t in tokens):
        raise SystemExit("unexpected token table; refusing to write")
    try:
        import onnx
    except ImportError as exc:
        raise SystemExit("missing conversion dependencies; see module docstring") from exc
    model = onnx.load(str(model_path), load_external_data=False)
    # Defensive: only the metadata field is mutated. Graph/weights serialized as loaded.
    meta = {
        "vocab_size": str(VOCAB_SIZE), "lfr_window_size": str(LFR_WINDOW_SIZE),
        "lfr_window_shift": str(LFR_WINDOW_SHIFT),
        "neg_mean": ",".join(shift), "inv_stddev": ",".join(scale),
    }
    by_key = {p.key: p for p in model.metadata_props}
    for key, value in meta.items():
        if key in by_key:
            by_key[key].value = value
        else:
            prop = model.metadata_props.add()
            prop.key, prop.value = key, value
    # Vendor quantized Loop subgraph is rejected by onnx.checker's topological check,
    # so validation uses actual sherpa decoding on device; do not rewrite graph to appease it.
    dst.mkdir(parents=True, exist_ok=True)
    out_model = dst / "model_quant_sherpa.onnx"
    onnx.save_model(model, str(out_model), save_as_external_data=False)
    out_tokens = dst / "tokens.txt"
    out_tokens.write_text("".join(f"{token} {i}\n" for i, token in enumerate(tokens)), encoding="utf-8")
    print(f"model={out_model} bytes={out_model.stat().st_size} sha256={sha256(out_model)}")
    print(f"tokens={out_tokens} bytes={out_tokens.stat().st_size} vocab={len(tokens)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
