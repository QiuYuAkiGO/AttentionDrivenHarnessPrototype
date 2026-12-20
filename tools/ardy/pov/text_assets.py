"""Pinned local weights for ARDY's bundled bidirectional LLM2Vec encoder."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import tempfile

DEFAULT_DIR = Path(os.environ.get("ARDY_TEXT_DIR") or
                   Path(os.environ.get("LOCALAPPDATA", Path.home())) / "VRlite" / "ardy-llm2vec")
REPOS = {
    "base": ("NousResearch/Meta-Llama-3-8B-Instruct", "53346005fb0ef11d3b6a83b12c895cca40156b6c"),
    "mntp": ("McGill-NLP/LLM2Vec-Meta-Llama-3-8B-Instruct-mntp", "31474e395ada192e8ed1586db6be79fb3b70c9c0"),
    "supervised": ("McGill-NLP/LLM2Vec-Meta-Llama-3-8B-Instruct-mntp-supervised", "baa8ebf04a1c2500e61288e7dad65e8ae42601a7"),
}
# The four base shards have the original Meta-Llama-3-8B-Instruct digests.
WEIGHTS = {
    "base/model-00001-of-00004.safetensors": "d8cf9c4d0dd972e1a2131bfe656235ee98221679711a3beef6d46dadf0f20b5c",
    "base/model-00002-of-00004.safetensors": "8d4782b4a69ef03845159ce1a15e272aadaaf134dc138d68f616098e8531729c",
    "base/model-00003-of-00004.safetensors": "3acdd690e65c24f42a24581b8467af98bd3ca357444580f8012aacd2bd607921",
    "base/model-00004-of-00004.safetensors": "67e9ad31c8c32abf3a55ee7fc7217b3ecb35fd3c74d98a5bd233e0e4d6964f46",
    "mntp/adapter_model.safetensors": "de9c8736618a13173c6a1623cdef1b75e86c69317f1073ae82cd516ac36a632d",
    "supervised/adapter_model.safetensors": "53f8f94ebdf396667ba99dd96e78203edae27bbcdbd1cf5f12b611e1d916b225",
}


def verify_weights(root):
    for name, expected in WEIGHTS.items():
        with (root / name).open("rb") as f:
            digest = hashlib.sha256()
            for data in iter(lambda: f.read(8 << 20), b""):
                digest.update(data)
        if digest.hexdigest() != expected:
            raise ValueError("Unexpected weights in " + name)
    for name in ("base/config.json", "base/model.safetensors.index.json",
                 "mntp/config.json", "mntp/tokenizer.json", "mntp/adapter_config.json",
                 "supervised/adapter_config.json"):
        if not (root / name).is_file():
            raise FileNotFoundError(name)


def encoder(root):
    """Resolve the PEFT base locally without editing a downloaded model config."""
    from ardy.model import LLM2VecEncoder
    root = root.resolve()
    source = root / "mntp"
    with tempfile.TemporaryDirectory(dir=root, prefix="load-") as tmp:
        adapter = Path(tmp)
        # Transformers 5 uses the local config's directory for the base weights
        # when both config.json and adapter_config.json are present. Hard links
        # on the cache's volume avoid duplicating the 16 GB checkpoint.
        for src in (root / "base").glob("model*.safetensors*"):
            os.link(src, adapter / src.name)
        for src in source.iterdir():
            if src.is_file() and src.name != "adapter_config.json" and src.suffix in (".safetensors", ".json"):
                try:
                    os.link(src, adapter / src.name)
                except OSError:
                    shutil.copyfile(src, adapter / src.name)
        config = json.loads((source / "adapter_config.json").read_bytes())
        config["base_model_name_or_path"] = str(root / "base")
        (adapter / "adapter_config.json").write_text(json.dumps(config), encoding="utf-8")
        return LLM2VecEncoder(base_model_name_or_path=str(adapter),
                              peft_model_name_or_path=str(root / "supervised"),
                              dtype="bfloat16", llm_dim=4096, device="cuda")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--dir", type=Path, default=DEFAULT_DIR)
    parser.add_argument("--download", action="store_true")
    options = parser.parse_args()
    if options.download:
        from huggingface_hub import snapshot_download
        for key, (repo, revision) in REPOS.items():
            snapshot_download(repo, revision=revision, local_dir=options.dir / key,
                              allow_patterns=["*.safetensors", "*.json", "LICENSE", "USE_POLICY.md", "README.md"],
                              max_workers=4, token=False)
    verify_weights(options.dir)
    print("Verified local ARDY text weights", options.dir)
