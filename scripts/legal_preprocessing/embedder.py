"""Embedding generation for enriched legal knowledge chunks."""

from __future__ import annotations

import json
import math
import os
from pathlib import Path
from typing import Any


def validate_embedding_vector(vector: Any, expected_dim: int | None = None) -> list[float]:
    """Validate an embedding vector is a non-empty list of finite floats."""
    if not isinstance(vector, (list, tuple)) or len(vector) == 0:
        raise ValueError("Embedding vector phải là mảng số thực khác rỗng.")
    if expected_dim is not None and len(vector) != expected_dim:
        raise ValueError(f"Số chiều embedding không khớp: nhận {len(vector)}, kỳ vọng {expected_dim}.")

    validated: list[float] = []
    for idx, value in enumerate(vector):
        if isinstance(value, bool) or not isinstance(value, (int, float)):
            raise ValueError(f"Phần tử embedding tại vị trí {idx} không phải số hợp lệ.")
        fval = float(value)
        if not math.isfinite(fval):
            raise ValueError(f"Phần tử embedding tại vị trí {idx} chứa giá trị NaN/Inf.")
        validated.append(fval)
    return validated


def embed_documents(
    documents: list[dict[str, Any]],
    *,
    model_name: str = "BAAI/bge-m3",
    batch_size: int = 32,
    expected_dim: int | None = 1024,
    output_json_path: str | Path | None = None,
) -> list[dict[str, Any]]:
    """Encode document chunks into embedding vectors using SentenceTransformer."""
    if not documents:
        return []

    try:
        from sentence_transformers import SentenceTransformer
    except ImportError as exc:
        raise ImportError(
            "Thiếu thư viện 'sentence-transformers'. Cài đặt bằng: "
            "pip install -r scripts/legal_preprocessing/requirements.txt"
        ) from exc

    # Security: never hardcode tokens; huggingface_hub reads HF_TOKEN from env when set.
    model = SentenceTransformer(model_name)

    texts = [doc["page_content"] for doc in documents]
    vectors = model.encode(texts, batch_size=batch_size, show_progress_bar=True)

    records: list[dict[str, Any]] = []
    for idx, doc in enumerate(documents):
        vector_list = validate_embedding_vector(vectors[idx].tolist(), expected_dim=expected_dim)
        records.append(
            {
                "content": doc["page_content"],
                "embedding": vector_list,
                "metadata": doc["metadata"],
            }
        )

    if output_json_path is not None:
        target = Path(output_json_path)
        target.parent.mkdir(parents=True, exist_ok=True)
        with target.open("w", encoding="utf-8") as handle:
            json.dump(records, handle, ensure_ascii=False, indent=4)

    return records
