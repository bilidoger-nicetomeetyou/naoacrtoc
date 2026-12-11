#!/usr/bin/env python3
"""Generate app/src/main/assets/model-manifest.json (ADR-022).

The APK ships no model weights. This script scans an already-downloaded
HF snapshot, computes SHA-256 for every runtime file, and writes the
manifest consumed by ModelCatalog/ModelDownloads.

Typical use (after `HF_ENDPOINT=https://hf-mirror.com hf download ...`):

  python3 tools/gen-model-manifest.py \
    --asr-dir /path/to/sensevoice-hf \
    --tts-dir /path/to/kokoro-hf \
    --llm-url https://hf-mirror.com/ggml-org/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_0.gguf \
    --llm-size 428970080 \
    --llm-sha256 da2572f16c06133561ce56accaa822216f2391ef4d37fba427801cd6736417d4 \
    --out app/src/main/assets/model-manifest.json

The script never uploads anything and never writes into the model dirs.
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import re
import sys
from pathlib import Path
from urllib.parse import quote

HF = "https://hf-mirror.com"
# 2024-07-17 是 sherpa-onnx 各版本（含本项目 AAR）验证过的 SenseVoice 基线；
# 2025-09-09 的 int8 权重在本机 sherpa-onnx 上输出错乱，暂不采用。
ASR_REPO = "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"
TTS_REPO = "csukuangfj/kokoro-int8-multi-lang-v1_1"

ASR_FILES = ("model.int8.onnx", "tokens.txt")
TTS_TOP = (
    "model.int8.onnx",
    "voices.bin",
    "tokens.txt",
    "lexicon-zh.txt",
    "lexicon-us-en.txt",
    "lexicon-gb-en.txt",
    "date-zh.fst",
    "number-zh.fst",
    "phone-zh.fst",
)
TTS_DIRS = ("dict", "espeak-ng-data")
TTS_TARGET = "tts/kokoro-multi-lang-v1_1"
ASR_TARGET = "asr/sensevoice"
LLM_NAME_DEFAULT = "Qwen3-0.6B-Q4_0.gguf"


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


LFS_POINTER = b"version https://git-lfs.github.com/spec/v1"


def lfs_meta(path: Path) -> tuple[str, int] | None:
    """Return (sha256, size) when path is a Git LFS pointer file."""
    with path.open("rb") as fh:
        head = fh.read(256)
    if not head.startswith(LFS_POINTER):
        return None
    text = head.decode("utf-8", "replace")
    oid = re.search(r"oid sha256:([0-9a-f]{64})", text)
    size = re.search(r"size (\d+)", text)
    if not oid or not size:
        raise SystemExit(f"malformed LFS pointer: {path}")
    return oid.group(1), int(size.group(1))


def entry(path: Path, target: str, repo: str, repo_path: str) -> dict:
    if not path.is_file():
        raise SystemExit(f"missing file: {path}")
    meta = lfs_meta(path)
    if meta is not None:
        digest, size = meta
    else:
        size = path.stat().st_size
        digest = sha256(path)
    if size <= 0:
        raise SystemExit(f"empty file: {path}")
    url = f"{HF}/{repo}/resolve/main/{quote(repo_path, safe='/')}"
    return {
        "path": target,
        "url": url,
        "size": size,
        "sha256": digest,
    }


def collect_tree(
    root: Path, target_root: str, repo: str, repo_prefix: str
) -> list[dict]:
    if not root.is_dir():
        raise SystemExit(f"missing directory: {root}")
    out = []
    for path in sorted(p for p in root.rglob("*") if p.is_file()):
        rel = path.relative_to(root).as_posix()
        out.append(
            entry(
                path,
                f"{target_root}/{rel}",
                repo,
                f"{repo_prefix}/{rel}",
            )
        )
    if not out:
        raise SystemExit(f"empty directory: {root}")
    return out


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--asr-dir", required=True, type=Path)
    parser.add_argument("--tts-dir", required=True, type=Path)
    parser.add_argument("--llm-url", required=True)
    parser.add_argument("--llm-size", required=True, type=int)
    parser.add_argument("--llm-sha256", required=True)
    parser.add_argument("--llm-name", default=LLM_NAME_DEFAULT)
    parser.add_argument(
        "--out",
        type=Path,
        default=Path("app/src/main/assets/model-manifest.json"),
    )
    args = parser.parse_args()

    if not args.llm_url.startswith(HF + "/"):
        raise SystemExit(f"LLM URL must start with {HF}/")
    if len(args.llm_sha256) != 64 or any(
        c not in "0123456789abcdefABCDEF" for c in args.llm_sha256
    ):
        raise SystemExit("invalid --llm-sha256")
    if args.llm_size <= 0:
        raise SystemExit("--llm-size must be positive")

    base_files: list[dict] = []
    for name in ASR_FILES:
        base_files.append(
            entry(args.asr_dir / name, f"{ASR_TARGET}/{name}", ASR_REPO, name)
        )

    for name in TTS_TOP:
        base_files.append(
            entry(args.tts_dir / name, f"{TTS_TARGET}/{name}", TTS_REPO, name)
        )
    for name in TTS_DIRS:
        base_files.extend(
            collect_tree(
                args.tts_dir / name,
                f"{TTS_TARGET}/{name}",
                TTS_REPO,
                name,
            )
        )

    targets = [f["path"] for f in base_files]
    if len(targets) != len(set(targets)):
        raise SystemExit("duplicate target paths in base pack")

    manifest = {
        "schema": 1,
        "generatedAt": datetime.datetime.now(datetime.timezone.utc)
        .date()
        .isoformat(),
        "sources": {
            "asr": f"{HF}/{ASR_REPO}",
            "tts": f"{HF}/{TTS_REPO}",
            "llm": args.llm_url.rsplit("/", 1)[0],
        },
        "packs": {
            "base": {
                "files": base_files,
            },
            "llm": {
                "files": [
                    {
                        "path": f"llm/{args.llm_name}",
                        "url": args.llm_url,
                        "size": args.llm_size,
                        "sha256": args.llm_sha256,
                    }
                ]
            },
        },
    }

    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2, sort_keys=False) + "\n",
        encoding="utf-8",
    )

    total = sum(f["size"] for f in base_files)
    print(
        f"[OK] {args.out}: base {len(base_files)} files, "
        f"{total} bytes ({total / 1048576:.1f} MiB)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
