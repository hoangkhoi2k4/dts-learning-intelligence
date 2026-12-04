"""
One-time idempotent backfill script to populate `embedding_gemini` (1024-dim)
in PostgreSQL `legal_knowledge_chunk` using `gemini-embedding-001`.

Usage (from repo root, pass DB_PASSWORD & GEMINI_API_KEY via environment variables):
  python -m scripts.legal_preprocessing.backfill_gemini_embeddings --host 103.20.96.85
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
import os
from pathlib import Path
import sys
import time
from typing import Any, Callable
import urllib.error
import urllib.request

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent.parent))

from scripts.import_legal_data import DatabaseConfig
from scripts.legal_preprocessing.embedder import validate_embedding_vector

DEFAULT_GEMINI_EMBEDDING_MODEL = "gemini-embedding-001"
DEFAULT_DIMENSIONS = 1024
DEFAULT_BATCH_SIZE = 20
DEFAULT_TARGET_TPM = 24000
GEMINI_API_BASE = "https://generativelanguage.googleapis.com/v1beta"


@dataclass(frozen=True)
class ChunkRow:
    chunk_id: str
    content: str


def normalize_model_name(model_name: str) -> str:
    cleaned = model_name.strip()
    if cleaned.startswith("models/"):
        cleaned = cleaned[len("models/") :]
    return cleaned or DEFAULT_GEMINI_EMBEDDING_MODEL


def build_batch_embed_payload(
    texts: list[str],
    *,
    model: str = DEFAULT_GEMINI_EMBEDDING_MODEL,
    dimensions: int = DEFAULT_DIMENSIONS,
    task_type: str = "RETRIEVAL_DOCUMENT",
) -> dict[str, Any]:
    """Builds request payload for Gemini :batchEmbedContents."""
    short_model = normalize_model_name(model)
    full_model = f"models/{short_model}"
    return {
        "requests": [
            {
                "model": full_model,
                "content": {"parts": [{"text": text}]},
                "taskType": task_type,
                "outputDimensionality": dimensions,
            }
            for text in texts
        ]
    }


def parse_batch_embed_response(
    response_json: str | dict[str, Any],
    *,
    expected_count: int,
    expected_dim: int = DEFAULT_DIMENSIONS,
) -> list[list[float]]:
    """Parses and validates Gemini :batchEmbedContents response vectors."""
    data = json.loads(response_json) if isinstance(response_json, str) else response_json
    embeddings = data.get("embeddings")
    if not isinstance(embeddings, list) or len(embeddings) != expected_count:
        actual = len(embeddings) if isinstance(embeddings, list) else 0
        raise ValueError(
            f"Số vector Gemini trả về không khớp: nhận {actual}, kỳ vọng {expected_count}."
        )

    vectors: list[list[float]] = []
    for entry in embeddings:
        values = entry.get("values") if isinstance(entry, dict) else None
        vectors.append(validate_embedding_vector(values, expected_dim=expected_dim))
    return vectors


def format_pgvector_literal(vector: list[float]) -> str:
    return "[" + ",".join(str(v) for v in vector) + "]"


def estimate_batch_tokens(texts: list[str]) -> int:
    """Conservative Vietnamese UTF-8 token estimator (~1 token per 2.5 chars)."""
    total_chars = sum(len(t) for t in texts)
    return max(1, int(total_chars / 2.5) + len(texts) * 4)


def calculate_throttle_delay(
    estimated_tokens: int,
    *,
    target_tpm: int = DEFAULT_TARGET_TPM,
    min_delay_seconds: float = 1.0,
) -> float:
    """Returns sleep seconds to stay safely below Gemini Free Tier TPM (30,000 TPM)."""
    if target_tpm <= 0:
        return min_delay_seconds
    token_delay = (estimated_tokens / float(target_tpm)) * 60.0
    return max(min_delay_seconds, token_delay)


def call_gemini_batch_embed(
    texts: list[str],
    *,
    api_key: str,
    model: str = DEFAULT_GEMINI_EMBEDDING_MODEL,
    dimensions: int = DEFAULT_DIMENSIONS,
    max_retries: int = 5,
    timeout_seconds: int = 30,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> list[list[float]]:
    """Calls Gemini batchEmbedContents with exponential backoff on 429/5xx."""
    short_model = normalize_model_name(model)
    url = f"{GEMINI_API_BASE}/models/{short_model}:batchEmbedContents"
    payload = build_batch_embed_payload(texts, model=short_model, dimensions=dimensions)
    body_bytes = json.dumps(payload).encode("utf-8")

    for attempt in range(max_retries + 1):
        req = urllib.request.Request(
            url,
            data=body_bytes,
            method="POST",
            headers={
                "Content-Type": "application/json",
                "x-goog-api-key": api_key,
            },
        )
        try:
            with urllib.request.urlopen(req, timeout=timeout_seconds) as resp:
                raw_json = resp.read().decode("utf-8")
                return parse_batch_embed_response(
                    raw_json,
                    expected_count=len(texts),
                    expected_dim=dimensions,
                )
        except urllib.error.HTTPError as err:
            err_body = err.read().decode("utf-8", errors="replace")
            err.close()
            if err.code in (429, 500, 502, 503, 504) and attempt < max_retries:
                backoff = min(120.0, 15.0 * (2**attempt))
                print(
                    f"[WARN] Gemini HTTP {err.code} (attempt {attempt + 1}/{max_retries + 1}), "
                    f"retrying in {backoff:.0f}s... Detail: {err_body[:200]}"
                )
                sleep_fn(backoff)
                continue
            raise RuntimeError(f"Gemini batchEmbedContents HTTP {err.code}: {err_body}") from err
        except urllib.error.URLError as err:
            if attempt < max_retries:
                backoff = min(60.0, 10.0 * (2**attempt))
                print(f"[WARN] Network error ({err.reason}), retrying in {backoff:.0f}s...")
                sleep_fn(backoff)
                continue
            raise

    raise RuntimeError("Exceeded max retries calling Gemini batchEmbedContents.")


def run_backfill(
    rows: list[ChunkRow],
    *,
    embed_batch_fn: Callable[[list[str]], list[list[float]]],
    persist_batch_fn: Callable[[list[tuple[str, str]]], None],
    batch_size: int = DEFAULT_BATCH_SIZE,
    target_tpm: int = DEFAULT_TARGET_TPM,
    min_delay_seconds: float = 1.0,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> int:
    """Processes missing rows in batches, persisting after each batch for resumability."""
    if not rows:
        return 0

    updated = 0
    total = len(rows)
    for start in range(0, total, batch_size):
        batch = rows[start : start + batch_size]
        texts = [r.content for r in batch]
        vectors = embed_batch_fn(texts)
        if len(vectors) != len(batch):
            raise ValueError(
                f"Batch vector count mismatch: got {len(vectors)}, expected {len(batch)}."
            )

        updates = [
            (format_pgvector_literal(vec), row.chunk_id)
            for row, vec in zip(batch, vectors)
        ]
        persist_batch_fn(updates)
        updated += len(updates)

        if start + batch_size < total:
            delay = calculate_throttle_delay(
                estimate_batch_tokens(texts),
                target_tpm=target_tpm,
                min_delay_seconds=min_delay_seconds,
            )
            print(f"[INFO] Backfilled {updated}/{total} chunks. Sleeping {delay:.1f}s (TPM limit guard)...")
            sleep_fn(delay)
        else:
            print(f"[INFO] Backfilled {updated}/{total} chunks.")

    return updated


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Backfill embedding_gemini (1024-dim) for legal_knowledge_chunk."
    )
    parser.add_argument("--host", default=None, help="PostgreSQL host (overrides DB_HOST)")
    parser.add_argument("--port", default=None, help="PostgreSQL port (overrides DB_PORT)")
    parser.add_argument("--db-name", default=None, help="Database name (overrides DB_NAME)")
    parser.add_argument("--db-user", default=None, help="Database user (overrides DB_USER)")
    parser.add_argument("--db-password", default=None, help="Database password (overrides DB_PASSWORD)")
    parser.add_argument("--api-key", default=None, help="Gemini API key (overrides GEMINI_API_KEY)")
    parser.add_argument("--model", default=DEFAULT_GEMINI_EMBEDDING_MODEL, help="Gemini embedding model")
    parser.add_argument("--dimensions", type=int, default=DEFAULT_DIMENSIONS, help="Output vector dimensions")
    parser.add_argument("--batch-size", type=int, default=DEFAULT_BATCH_SIZE, help="Rows per batch request")
    parser.add_argument("--target-tpm", type=int, default=DEFAULT_TARGET_TPM, help="Throttle target tokens/min")
    parser.add_argument("--limit", type=int, default=0, help="Max rows to backfill (0 = all missing)")
    parser.add_argument("--dry-run", action="store_true", help="Inspect missing count & estimated cost without writing")
    return parser.parse_args(argv)


def build_missing_chunks_query(*, has_gemini_column: bool, limit: int = 0) -> tuple[str, tuple[Any, ...]]:
    """Builds SELECT query safely whether or not embedding_gemini column already exists."""
    filter_clause = "AND embedding_gemini IS NULL" if has_gemini_column else ""
    query = f"""
        SELECT id::text, content
        FROM legal_knowledge_chunk
        WHERE validity_status = 'VALID'
          {filter_clause}
        ORDER BY created_at ASC, id ASC
    """
    if limit and limit > 0:
        return query + " LIMIT %s", (limit,)
    return query, ()


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    db_cfg = DatabaseConfig.from_env(password_override=args.db_password, require_password=True)
    host = args.host or db_cfg.host
    port = args.port or db_cfg.port
    dbname = args.db_name or db_cfg.dbname
    user = args.db_user or db_cfg.user

    api_key = (args.api_key if args.api_key is not None else os.getenv("GEMINI_API_KEY", "")).strip()
    if not args.dry_run and not api_key:
        raise ValueError("Thiếu GEMINI_API_KEY. Hãy đặt env GEMINI_API_KEY hoặc truyền --api-key.")

    import psycopg2

    conn = psycopg2.connect(host=host, port=port, dbname=dbname, user=user, password=db_cfg.password)
    try:
        with conn.cursor() as cur:
            if not args.dry_run:
                cur.execute("CREATE EXTENSION IF NOT EXISTS vector;")
                cur.execute(
                    f"ALTER TABLE legal_knowledge_chunk ADD COLUMN IF NOT EXISTS embedding_gemini VECTOR({args.dimensions});"
                )
                conn.commit()
                has_gemini_column = True
            else:
                cur.execute(
                    """
                    SELECT EXISTS (
                        SELECT 1
                        FROM information_schema.columns
                        WHERE table_name = 'legal_knowledge_chunk'
                          AND column_name = 'embedding_gemini'
                    )
                    """
                )
                has_gemini_column = bool(cur.fetchone()[0])
                if not has_gemini_column:
                    print("[INFO] Column 'embedding_gemini' chưa tồn tại (sẽ được tự tạo khi chạy bỏ --dry-run).")

            query, params = build_missing_chunks_query(
                has_gemini_column=has_gemini_column,
                limit=args.limit,
            )
            cur.execute(query, params)
            rows = [ChunkRow(chunk_id=r[0], content=r[1]) for r in cur.fetchall()]

        est_tokens = estimate_batch_tokens([r.content for r in rows]) if rows else 0
        print(f"[INFO] Found {len(rows)} VALID chunks needing embedding_gemini (~{est_tokens:,} estimated tokens).")

        if args.dry_run or not rows:
            return 0

        def persist_batch(updates: list[tuple[str, str]]) -> None:
            with conn.cursor() as cur:
                cur.executemany(
                    "UPDATE legal_knowledge_chunk SET embedding_gemini = %s::vector WHERE id = %s::uuid",
                    updates,
                )
            conn.commit()

        count = run_backfill(
            rows,
            embed_batch_fn=lambda texts: call_gemini_batch_embed(
                texts,
                api_key=api_key,
                model=args.model,
                dimensions=args.dimensions,
            ),
            persist_batch_fn=persist_batch,
            batch_size=args.batch_size,
            target_tpm=args.target_tpm,
        )
        try:
            with conn.cursor() as cur:
                cur.execute(
                    "CREATE INDEX IF NOT EXISTS idx_legal_knowledge_embedding_gemini "
                    "ON legal_knowledge_chunk USING hnsw (embedding_gemini vector_cosine_ops);"
                )
            conn.commit()
        except Exception as idx_err:
            conn.rollback()
            print(f"[WARN] Could not create HNSW index idx_legal_knowledge_embedding_gemini: {idx_err}")

        print(f"[SUCCESS] Completed backfill for {count} chunks.")
        return 0
    finally:
        conn.close()


if __name__ == "__main__":
    raise SystemExit(main())
