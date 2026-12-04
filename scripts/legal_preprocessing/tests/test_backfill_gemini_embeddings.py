"""Offline unit tests for scripts.legal_preprocessing.backfill_gemini_embeddings."""

from __future__ import annotations

import io
import json
import unittest
from unittest.mock import patch
import urllib.error

from scripts.legal_preprocessing import backfill_gemini_embeddings as bf


class BackfillGeminiEmbeddingsTest(unittest.TestCase):
    def test_build_batch_embed_payload_sets_1024_dimensions_and_retrieval_document(self) -> None:
        payload = bf.build_batch_embed_payload(
            ["Điều 5 khoản 10", "Điều 6 khoản 2"],
            model="gemini-embedding-001",
            dimensions=1024,
        )

        self.assertEqual(2, len(payload["requests"]))
        first = payload["requests"][0]
        self.assertEqual("models/gemini-embedding-001", first["model"])
        self.assertEqual("RETRIEVAL_DOCUMENT", first["taskType"])
        self.assertEqual(1024, first["outputDimensionality"])
        self.assertEqual("Điều 5 khoản 10", first["content"]["parts"][0]["text"])

    def test_parse_batch_embed_response_validates_count_and_dimension(self) -> None:
        raw = json.dumps(
            {
                "embeddings": [
                    {"values": [0.1, 0.2, 0.3]},
                    {"values": [0.4, -0.5, 0.6]},
                ]
            }
        )

        vectors = bf.parse_batch_embed_response(raw, expected_count=2, expected_dim=3)
        self.assertEqual([[0.1, 0.2, 0.3], [0.4, -0.5, 0.6]], vectors)

        with self.assertRaises(ValueError):
            bf.parse_batch_embed_response(raw, expected_count=2, expected_dim=1024)

    def test_run_backfill_batches_persists_and_throttles(self) -> None:
        rows = [
            bf.ChunkRow("id-1", "Nội dung 1"),
            bf.ChunkRow("id-2", "Nội dung 2"),
            bf.ChunkRow("id-3", "Nội dung 3"),
        ]
        persisted: list[list[tuple[str, str]]] = []
        sleeps: list[float] = []

        def fake_embed(texts: list[str]) -> list[list[float]]:
            return [[0.5, -0.5] for _ in texts]

        updated = bf.run_backfill(
            rows,
            embed_batch_fn=fake_embed,
            persist_batch_fn=lambda batch: persisted.append(batch),
            batch_size=2,
            target_tpm=24000,
            min_delay_seconds=1.0,
            sleep_fn=sleeps.append,
        )

        self.assertEqual(3, updated)
        self.assertEqual(2, len(persisted))
        self.assertEqual(("[0.5,-0.5]", "id-1"), persisted[0][0])
        self.assertEqual(("[0.5,-0.5]", "id-3"), persisted[1][0])
        self.assertEqual(1, len(sleeps))
        self.assertGreaterEqual(sleeps[0], 1.0)

    def test_call_gemini_batch_embed_retries_on_429(self) -> None:
        attempts = {"count": 0}
        sleeps: list[float] = []

        class _FakeResponse:
            def __init__(self, body: bytes) -> None:
                self._body = body

            def read(self) -> bytes:
                return self._body

            def __enter__(self) -> "_FakeResponse":
                return self

            def __exit__(self, *args: object) -> None:
                return None

        def fake_urlopen(req: object, timeout: int = 30) -> _FakeResponse:
            attempts["count"] += 1
            if attempts["count"] == 1:
                raise urllib.error.HTTPError(
                    url="https://example.com",
                    code=429,
                    msg="Too Many Requests",
                    hdrs=None,  # type: ignore[arg-type]
                    fp=io.BytesIO(b"rate limit exceeded"),
                )
            return _FakeResponse(json.dumps({"embeddings": [{"values": [0.1, 0.2]}]}).encode("utf-8"))

        with patch.object(bf.urllib.request, "urlopen", side_effect=fake_urlopen):
            vectors = bf.call_gemini_batch_embed(
                ["test"],
                api_key="dummy-key",
                dimensions=2,
                sleep_fn=sleeps.append,
            )

        self.assertEqual(2, attempts["count"])
        self.assertEqual([[0.1, 0.2]], vectors)
        self.assertEqual([15.0], sleeps)

    def test_build_missing_chunks_query_handles_missing_column(self) -> None:
        sql_no_col, params_no_col = bf.build_missing_chunks_query(has_gemini_column=False, limit=10)
        self.assertNotIn("embedding_gemini IS NULL", sql_no_col)
        self.assertEqual((10,), params_no_col)

        sql_with_col, params_with_col = bf.build_missing_chunks_query(has_gemini_column=True)
        self.assertIn("embedding_gemini IS NULL", sql_with_col)
        self.assertEqual((), params_with_col)


if __name__ == "__main__":
    unittest.main()
