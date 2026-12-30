#!/usr/bin/env python3
"""Offline unit tests for build_douban_offline_map.py (no network, no sleeping)."""

from __future__ import annotations

import contextlib
import gzip
import hashlib
import importlib.util
import io
import json
import struct
import tempfile
import unittest
import urllib.error
import urllib.parse
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT_PATH = HERE / "build_douban_offline_map.py"
_spec = importlib.util.spec_from_file_location("build_douban_offline_map", SCRIPT_PATH)
assert _spec is not None and _spec.loader is not None
builder = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(builder)


def literal(value: object) -> dict[str, str]:
    return {"type": "literal", "value": str(value)}


def row(
    tmdb: object,
    douban: object | None,
    *,
    ordinal: object | None = None,
    instance: str | None = None,
) -> dict[str, object]:
    binding: dict[str, object] = {
        "item": {"type": "uri", "value": "http://www.wikidata.org/entity/Q1"},
        "tmdb": literal(tmdb),
    }
    if douban is not None:
        binding["douban"] = literal(douban)
    if ordinal is not None:
        binding["ordinal"] = literal(ordinal)
    if instance is not None:
        binding["instance_of"] = {
            "type": "uri",
            "value": f"http://www.wikidata.org/entity/{instance}",
        }
    return binding


def payload(rows: list[dict[str, object]]) -> dict[str, object]:
    return {
        "head": {"vars": ["item", "tmdb", "douban", "ordinal"]},
        "results": {"bindings": rows},
    }


def write_fixture(path: Path, rows: list[dict[str, object]]) -> None:
    path.write_text(json.dumps(payload(rows)), encoding="utf-8")


def decode_records(raw: bytes) -> tuple[tuple[int, int, int, int, int], list[tuple[int, int]]]:
    header = builder.HEADER_STRUCT.unpack_from(raw, 0)
    magic, version, flags, count, built_at = header
    records: list[tuple[int, int]] = []
    offset = builder.HEADER_SIZE
    for _ in range(count):
        key, value = builder.RECORD_STRUCT.unpack_from(raw, offset)
        records.append((key, value))
        offset += builder.RECORD_SIZE
    if offset != len(raw):
        raise AssertionError("record section length mismatch")
    return header, records


class BuildDoubanOfflineMapTest(unittest.TestCase):

    def test_offline_build_filters_ambiguity_dedupe_and_manifest(self) -> None:
        movie_rows = [
            row(100, 1292052),
            row(100, 1292052),  # exact duplicate pair
            row(101, 1292053),
            row(102, 1292054, instance="Q3464665"),  # single-season item
            row(103, 1292055, ordinal="2"),  # non-first-season qualifier
            row(104, 1292056, ordinal="1"),  # first season / valid
            row("abc", 1292057),
            row(0, 1292058),
            row(105, 4294967296),  # douban id above uint32
            row(106, None),
        ]
        tv_rows = [
            row(100, 7777777),  # same tmdb id as movie, different type bit
            row(200, 3_000_000_000),  # uint32 unsigned boundary
            row(201, 2000001),
            row(201, 2000002),  # ambiguous group: both dropped
            row(202, 4294967295),  # max uint32
        ]

        with tempfile.TemporaryDirectory(prefix="lvdm-build-") as tmp:
            tmp_path = Path(tmp)
            movie_json = tmp_path / "movie.json"
            tv_json = tmp_path / "tv.json"
            out_dir = tmp_path / "out"
            write_fixture(movie_json, movie_rows)
            write_fixture(tv_json, tv_rows)

            buffer = io.StringIO()
            with contextlib.redirect_stdout(buffer):
                exit_code = builder.main(
                    [
                        "--input-movie-json",
                        str(movie_json),
                        "--input-tv-json",
                        str(tv_json),
                        "--output-dir",
                        str(out_dir),
                        "--built-at",
                        "1700000000",
                    ]
                )
            self.assertEqual(0, exit_code)
            summary = json.loads(buffer.getvalue())

            raw = (out_dir / "douban_tmdb_map.bin").read_bytes()
            gz = (out_dir / "douban_tmdb_map.bin.gz").read_bytes()
            manifest = json.loads((out_dir / "manifest.json").read_text(encoding="utf-8"))

            self.assertEqual(b"LVDM", raw[:4])
            self.assertEqual((1, 0), struct.unpack(">HH", raw[4:8]))
            self.assertEqual(len(raw), 16 + 8 * 6)
            self.assertEqual(raw, gzip.decompress(gz))
            self.assertEqual(len(raw), manifest["raw_size_bytes"])
            self.assertEqual(len(gz), manifest["gzip_size_bytes"])
            self.assertEqual(hashlib.sha256(raw).hexdigest(), manifest["raw_sha256"])
            self.assertEqual(hashlib.sha256(gz).hexdigest(), manifest["gzip_sha256"])
            self.assertEqual(1, manifest["schema_version"])
            self.assertEqual("LVDM", manifest["format"])
            self.assertEqual(6, manifest["record_count"])
            self.assertEqual(1700000000, manifest["built_at_sec"])

            header, records = decode_records(raw)
            self.assertEqual(
                (builder.MAGIC, builder.VERSION, builder.FLAGS, 6, 1700000000),
                header,
            )
            self.assertEqual(
                [
                    (100, 1292052),
                    (101, 1292053),
                    (104, 1292056),
                    ((1 << 30) | 100, 7777777),
                    ((1 << 30) | 200, 3_000_000_000),
                    ((1 << 30) | 202, 4294967295),
                ],
                records,
            )
            keys = [key for key, _ in records]
            self.assertEqual(sorted(set(keys)), keys)

            stats = manifest["stats"]
            self.assertEqual(15, stats["input_rows"])
            self.assertEqual(1, stats["filtered_single_season"])
            self.assertEqual(1, stats["filtered_non_first_season"])
            self.assertEqual(4, stats["filtered_invalid_id"])
            self.assertEqual(1, stats["duplicate_pairs_removed"])
            self.assertEqual(1, stats["ambiguous_groups_dropped"])
            self.assertEqual(2, stats["ambiguous_records_dropped"])
            self.assertEqual(3, stats["movie_records"])
            self.assertEqual(3, stats["tv_records"])
            self.assertEqual(6, summary["record_count"])

    def test_max_records_truncates_sorted_prefix(self) -> None:
        movie_rows = [row(300, 100300), row(100, 100100), row(200, 100200)]
        with tempfile.TemporaryDirectory(prefix="lvdm-max-") as tmp:
            out_dir = Path(tmp)
            manifest, stats = builder.write_outputs(
                out_dir,
                movie_rows,
                [],
                max_records=2,
                built_at_sec=123,
            )
            raw = (out_dir / "douban_tmdb_map.bin").read_bytes()
            _, records = decode_records(raw)
            self.assertEqual([(100, 100100), (200, 100200)], records)
            self.assertEqual(2, manifest["record_count"])
            self.assertEqual(1, stats["truncated_records_removed"])

    def test_encode_binary_byte_level_matches_kotlin_layout(self) -> None:
        records = [(1, 3_000_000_000), ((1 << 30) | 7, 4_294_967_295)]
        raw = builder.encode_binary(records, 1712345678)
        expected = (
            struct.pack(">IHHII", builder.MAGIC, 1, 0, 2, 1712345678)
            + struct.pack(">II", 1, 3_000_000_000)
            + struct.pack(">II", (1 << 30) | 7, 4_294_967_295)
        )
        self.assertEqual(expected, raw)
        self.assertEqual(b"LVDM", raw[:4])
        header, decoded = decode_records(raw)
        self.assertEqual((builder.MAGIC, 1, 0, 2, 1712345678), header)
        self.assertEqual(records, decoded)
        # Bit 30 encodes TV, bits 0..29 encode tmdbId; bit 31 always 0.
        self.assertEqual(0x40000007, records[1][0])
        self.assertLess(records[1][0], 0x80000000)

    def test_fetch_sparql_retries_429_and_504_without_real_sleep(self) -> None:
        calls: list[object] = []
        delays: list[float] = []
        success_payload = payload([row(1, 2)])

        class FakeResponse:
            def __enter__(self) -> "FakeResponse":
                return self

            def __exit__(self, *_args: object) -> None:
                return None

            def read(self) -> bytes:
                return json.dumps(success_payload).encode("utf-8")

        def fake_opener(req: object, timeout: float = 0) -> object:
            calls.append(req)
            if len(calls) == 1:
                raise urllib.error.HTTPError(
                    "https://query.wikidata.org/sparql",
                    429,
                    "Too Many Requests",
                    {},
                    None,
                )
            if len(calls) == 2:
                raise urllib.error.HTTPError(
                    "https://query.wikidata.org/sparql",
                    504,
                    "Gateway Timeout",
                    {},
                    None,
                )
            return FakeResponse()

        result = builder.fetch_sparql(
            endpoint=builder.DEFAULT_ENDPOINT,
            query="SELECT * WHERE { ?s ?p ?o }",
            opener=fake_opener,
            sleep_fn=delays.append,
            backoff_base=2.0,
            max_retries=3,
        )
        self.assertEqual(success_payload, result)
        self.assertEqual([2.0, 4.0], delays)
        self.assertEqual(3, len(calls))
        headers = calls[0].headers  # type: ignore[attr-defined]
        self.assertIn("livetv-douban-offline-map-builder", headers.get("User-agent", ""))

    def test_fetch_all_bindings_paginates_by_offset(self) -> None:
        queries: list[str] = []

        class FakeResponse:
            def __init__(self, data: dict[str, object]) -> None:
                self._data = data

            def __enter__(self) -> "FakeResponse":
                return self

            def __exit__(self, *_args: object) -> None:
                return None

            def read(self) -> bytes:
                return json.dumps(self._data).encode("utf-8")

        def fake_opener(req: object, timeout: float = 0) -> object:
            body = req.data.decode("utf-8")  # type: ignore[attr-defined]
            query = urllib.parse.parse_qs(body)["query"][0]
            queries.append(query)
            if "OFFSET 0" in query:
                return FakeResponse(payload([row(1, 11)]))
            return FakeResponse(payload([]))

        rows = builder.fetch_all_bindings(
            "movie",
            page_size=1,
            opener=fake_opener,
            sleep_fn=lambda _delay: None,
        )
        self.assertEqual(1, len(rows))
        self.assertEqual(2, len(queries))
        self.assertIn("OFFSET 0", queries[0])
        self.assertIn("OFFSET 1", queries[1])
        self.assertIn("P4947", queries[0])
        self.assertIn("P4529", queries[0])

    def test_tv_query_uses_tv_property(self) -> None:
        query = builder.build_sparql_query("tv", 10, 0)
        self.assertIn("P4983", query)
        self.assertIn("P4529", query)
        self.assertIn("Q3464665", query)
        self.assertIn("P1545", query)


if __name__ == "__main__":
    unittest.main()
