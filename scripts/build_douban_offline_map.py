#!/usr/bin/env python3
"""Build the client-side Douban <-> TMDB offline ID map (LVDM v1).

Outputs:
  * douban_tmdb_map.bin     - 16-byte big-endian header + 8-byte records, key-sorted
  * douban_tmdb_map.bin.gz  - gzip of the raw binary
  * manifest.json           - schema/format/sizes/sha256 metadata

The script is pure Python 3 standard library. It supports offline SPARQL JSON
fixtures (--input-movie-json / --input-tv-json) and paginated online Wikidata
SPARQL queries (default). The binary layout matches DoubanOfflineIdMap.kt:

  Header (Big-Endian): magic "LVDM", uint16 version=1, uint16 flags=0,
                       uint32 recordCount, uint32 builtAtSec
  Record (Big-Endian): int32 key = (typeBit << 30) | (tmdbId & 0x3FFFFFFF),
                       uint32 value = doubanId
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import struct
import sys
import time
from pathlib import Path
from typing import Any, Callable, Iterable, TextIO
from urllib import error as urlerror
from urllib import parse as urlparse
from urllib import request as urlrequest

MAGIC = 0x4C56444D  # "LVDM"
VERSION = 1
FLAGS = 0
HEADER_STRUCT = struct.Struct(">IHHII")
RECORD_STRUCT = struct.Struct(">II")
HEADER_SIZE = HEADER_STRUCT.size  # 16
RECORD_SIZE = RECORD_STRUCT.size  # 8

MAX_TMDB_ID = 0x3FFFFFFF
MAX_DOUBAN_ID = 0xFFFFFFFF
MIN_TMDB_ID = 1
MIN_DOUBAN_ID = 1

WIKIDATA_SEASON_ITEM = "Q3464665"
MOVIE_TMDB_PROPERTY = "P4947"
TV_TMDB_PROPERTY = "P4983"
DOUBAN_PROPERTY = "P4529"

DEFAULT_ENDPOINT = "https://query.wikidata.org/sparql"
DEFAULT_USER_AGENT = (
    "livetv-douban-offline-map-builder/1.0 "
    "(https://github.com/arbaleast/livetv; offline metadata index build)"
)
DEFAULT_PAGE_SIZE = 2_000
DEFAULT_MAX_RETRIES = 5
DEFAULT_BACKOFF_BASE = 2.0
DEFAULT_BACKOFF_MAX = 60.0


def build_sparql_query(
    media_type: str,
    limit: int,
    offset: int,
) -> str:
    tmdb_property = MOVIE_TMDB_PROPERTY if media_type == "movie" else TV_TMDB_PROPERTY
    return (
        "SELECT ?item ?tmdb ?douban ?ordinal WHERE {\n"
        f"  ?item wdt:{tmdb_property} ?tmdb .\n"
        f"  ?item p:{DOUBAN_PROPERTY} ?stmt .\n"
        f"  ?stmt ps:{DOUBAN_PROPERTY} ?douban .\n"
        "  OPTIONAL { ?stmt pq:P1545 ?ordinal . }\n"
        f"  FILTER NOT EXISTS {{ ?item wdt:P31 wd:{WIKIDATA_SEASON_ITEM} . }}\n"
        "}\n"
        "ORDER BY ?tmdb ?douban\n"
        f"LIMIT {int(limit)} OFFSET {int(offset)}\n"
    )


def fetch_sparql(
    endpoint: str,
    query: str,
    user_agent: str = DEFAULT_USER_AGENT,
    timeout: float = 90.0,
    max_retries: int = DEFAULT_MAX_RETRIES,
    backoff_base: float = DEFAULT_BACKOFF_BASE,
    backoff_max: float = DEFAULT_BACKOFF_MAX,
    opener: Callable[..., Any] | None = None,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> dict[str, Any]:
    """POST a SPARQL query with exponential backoff on HTTP 429/504."""
    payload = urlparse.urlencode({"query": query, "format": "json"}).encode("utf-8")
    req = urlrequest.Request(
        endpoint,
        data=payload,
        method="POST",
        headers={
            "Accept": "application/sparql-results+json",
            "Content-Type": "application/x-www-form-urlencoded; charset=utf-8",
            "User-Agent": user_agent,
        },
    )
    fn = opener or urlrequest.urlopen
    last_error: Exception | None = None
    for attempt in range(max_retries + 1):
        try:
            with fn(req, timeout=timeout) as response:
                body = response.read().decode("utf-8")
            return json.loads(body)
        except urlerror.HTTPError as exc:
            last_error = exc
            if exc.code not in (429, 504) or attempt >= max_retries:
                raise
            delay = min(backoff_base * (2 ** attempt), backoff_max)
            retry_after = None
            headers = getattr(exc, "headers", None)
            if headers is not None:
                try:
                    retry_after = headers.get("Retry-After")
                except Exception:
                    retry_after = None
            if retry_after is not None:
                try:
                    delay = max(delay, float(str(retry_after).strip()))
                except (TypeError, ValueError):
                    pass
            sleep_fn(delay)
        except urlerror.URLError as exc:
            last_error = exc
            if attempt >= max_retries:
                raise
            sleep_fn(min(backoff_base * (2 ** attempt), backoff_max))
    if last_error is not None:
        raise last_error
    raise RuntimeError("SPARQL request failed without an exception")


def fetch_all_bindings(
    media_type: str,
    endpoint: str = DEFAULT_ENDPOINT,
    user_agent: str = DEFAULT_USER_AGENT,
    page_size: int = DEFAULT_PAGE_SIZE,
    timeout: float = 90.0,
    max_retries: int = DEFAULT_MAX_RETRIES,
    backoff_base: float = DEFAULT_BACKOFF_BASE,
    backoff_max: float = DEFAULT_BACKOFF_MAX,
    opener: Callable[..., Any] | None = None,
    sleep_fn: Callable[[float], None] = time.sleep,
    log: Callable[[str], None] | None = None,
) -> list[dict[str, Any]]:
    if page_size <= 0:
        raise ValueError("page_size must be positive")
    bindings: list[dict[str, Any]] = []
    offset = 0
    page = 0
    while True:
        query = build_sparql_query(media_type, page_size, offset)
        payload = fetch_sparql(
            endpoint=endpoint,
            query=query,
            user_agent=user_agent,
            timeout=timeout,
            max_retries=max_retries,
            backoff_base=backoff_base,
            backoff_max=backoff_max,
            opener=opener,
            sleep_fn=sleep_fn,
        )
        page += 1
        batch = sparql_bindings(payload)
        bindings.extend(batch)
        if log is not None:
            log(f"wikidata {media_type} page={page} rows={len(batch)} offset={offset}")
        if len(batch) < page_size:
            break
        offset += page_size
    return bindings


def sparql_bindings(payload: Any) -> list[dict[str, Any]]:
    if isinstance(payload, list):
        return [row for row in payload if isinstance(row, dict)]
    if not isinstance(payload, dict):
        return []
    results = payload.get("results")
    if not isinstance(results, dict):
        return []
    bindings = results.get("bindings")
    if not isinstance(bindings, list):
        return []
    return [row for row in bindings if isinstance(row, dict)]


def load_bindings_file(path: str | Path) -> list[dict[str, Any]]:
    with open(path, "r", encoding="utf-8") as handle:
        payload = json.load(handle)
    return sparql_bindings(payload)


def binding_value(binding: dict[str, Any], *names: str) -> str | None:
    for name in names:
        if name not in binding:
            continue
        entry = binding.get(name)
        if isinstance(entry, dict):
            raw = entry.get("value")
            if raw is None:
                continue
            text = str(raw).strip()
        elif entry is None:
            continue
        else:
            text = str(entry).strip()
        if text:
            return text
    return None


def is_season_instance_binding(binding: dict[str, Any]) -> bool:
    for name in (
        "instance_of",
        "instanceOf",
        "is_season",
        "isSeason",
        "season_item",
        "P31",
    ):
        value = binding_value(binding, name)
        if value is None:
            continue
        if value == WIKIDATA_SEASON_ITEM or value.endswith("/" + WIKIDATA_SEASON_ITEM):
            return True
        if name in ("is_season", "isSeason") and value.lower() in ("true", "1", "yes"):
            return True
    return False


def parse_unsigned_bounded(raw: str | None, low: int, high: int) -> int | None:
    if raw is None:
        return None
    text = raw.strip()
    if not text or not text.isdigit():
        return None
    try:
        value = int(text, 10)
    except ValueError:
        return None
    if value < low or value > high:
        return None
    return value


def _new_stats() -> dict[str, int]:
    return {
        "input_rows": 0,
        "filtered_single_season": 0,
        "filtered_non_first_season": 0,
        "filtered_invalid_id": 0,
        "duplicate_pairs_removed": 0,
        "ambiguous_groups_dropped": 0,
        "ambiguous_records_dropped": 0,
        "truncated_records_removed": 0,
        "movie_records": 0,
        "tv_records": 0,
        "total_records": 0,
    }


def collect_pairs(
    bindings: Iterable[dict[str, Any]],
    media_type: str,
    stats: dict[str, int],
) -> dict[int, set[int]]:
    tmdb_names = ("tmdb", "tmdb_id", "tmdbId")
    tmdb_names = tmdb_names + (
        (MOVIE_TMDB_PROPERTY,) if media_type == "movie" else (TV_TMDB_PROPERTY,)
    )
    douban_names = ("douban", "douban_id", "doubanId", DOUBAN_PROPERTY)
    ordinal_names = (
        "ordinal",
        "order",
        "season_order",
        "seasonOrder",
        "pq1545",
        "P1545",
    )

    pairs: dict[int, set[int]] = {}
    for binding in bindings:
        if not isinstance(binding, dict):
            continue
        stats["input_rows"] += 1
        if is_season_instance_binding(binding):
            stats["filtered_single_season"] += 1
            continue
        ordinal = binding_value(binding, *ordinal_names)
        if ordinal is not None and ordinal != "1":
            stats["filtered_non_first_season"] += 1
            continue
        tmdb_id = parse_unsigned_bounded(
            binding_value(binding, *tmdb_names), MIN_TMDB_ID, MAX_TMDB_ID
        )
        douban_id = parse_unsigned_bounded(
            binding_value(binding, *douban_names), MIN_DOUBAN_ID, MAX_DOUBAN_ID
        )
        if tmdb_id is None or douban_id is None:
            stats["filtered_invalid_id"] += 1
            continue
        group = pairs.setdefault(tmdb_id, set())
        if douban_id in group:
            stats["duplicate_pairs_removed"] += 1
        else:
            group.add(douban_id)
    return pairs


def finalize_pairs(
    pairs: dict[int, set[int]],
    type_bit: int,
    stats: dict[str, int],
) -> list[tuple[int, int]]:
    records: list[tuple[int, int]] = []
    for tmdb_id in sorted(pairs):
        douban_ids = pairs[tmdb_id]
        if len(douban_ids) >= 2:
            stats["ambiguous_groups_dropped"] += 1
            stats["ambiguous_records_dropped"] += len(douban_ids)
            continue
        douban_id = next(iter(douban_ids))
        key = (type_bit << 30) | (tmdb_id & MAX_TMDB_ID)
        records.append((key, douban_id))
    return records


def build_records(
    movie_bindings: Iterable[dict[str, Any]],
    tv_bindings: Iterable[dict[str, Any]],
    max_records: int | None = None,
) -> tuple[list[tuple[int, int]], dict[str, int]]:
    stats = _new_stats()
    movie_pairs = collect_pairs(movie_bindings, "movie", stats)
    tv_pairs = collect_pairs(tv_bindings, "tv", stats)
    movie_records = finalize_pairs(movie_pairs, 0, stats)
    tv_records = finalize_pairs(tv_pairs, 1, stats)
    records = movie_records + tv_records
    records.sort(key=lambda item: item[0])
    for index in range(1, len(records)):
        if records[index - 1][0] >= records[index][0]:
            raise ValueError("encoded keys are not strictly ascending")

    if max_records is not None:
        if max_records < 0:
            raise ValueError("max_records must be >= 0")
        removed = max(0, len(records) - max_records)
        stats["truncated_records_removed"] = removed
        records = records[:max_records]

    stats["movie_records"] = sum(
        1 for key, _ in records if ((key >> 30) & 1) == 0
    )
    stats["tv_records"] = sum(
        1 for key, _ in records if ((key >> 30) & 1) == 1
    )
    stats["total_records"] = len(records)
    return records, stats


def encode_binary(records: list[tuple[int, int]], built_at_sec: int) -> bytes:
    chunks = [
        HEADER_STRUCT.pack(
            MAGIC,
            VERSION,
            FLAGS,
            len(records),
            built_at_sec & 0xFFFFFFFF,
        )
    ]
    for key, douban_id in records:
        if key < 0 or key > 0x7FFFFFFF:
            raise ValueError(f"encoded key out of range: {key}")
        if douban_id < MIN_DOUBAN_ID or douban_id > MAX_DOUBAN_ID:
            raise ValueError(f"douban id out of range: {douban_id}")
        chunks.append(RECORD_STRUCT.pack(key, douban_id))
    return b"".join(chunks)


def gzip_bytes(raw: bytes, built_at_sec: int) -> bytes:
    buffer = io.BytesIO()
    with gzip.GzipFile(
        filename="",
        mode="wb",
        fileobj=buffer,
        mtime=built_at_sec & 0xFFFFFFFF,
    ) as handle:
        handle.write(raw)
    return buffer.getvalue()


def write_outputs(
    output_dir: str | Path,
    movie_bindings: Iterable[dict[str, Any]],
    tv_bindings: Iterable[dict[str, Any]],
    max_records: int | None = None,
    built_at_sec: int | None = None,
) -> tuple[dict[str, Any], dict[str, int]]:
    records, stats = build_records(movie_bindings, tv_bindings, max_records)
    built_at = int(time.time()) if built_at_sec is None else int(built_at_sec)
    raw = encode_binary(records, built_at)
    gz = gzip_bytes(raw, built_at)

    out = Path(output_dir)
    out.mkdir(parents=True, exist_ok=True)
    bin_path = out / "douban_tmdb_map.bin"
    gz_path = out / "douban_tmdb_map.bin.gz"
    manifest_path = out / "manifest.json"
    bin_path.write_bytes(raw)
    gz_path.write_bytes(gz)

    movie_count = sum(1 for key, _ in records if ((key >> 30) & 1) == 0)
    tv_count = len(records) - movie_count
    manifest: dict[str, Any] = {
        "schema_version": 1,
        "format": "LVDM",
        "version": VERSION,
        "flags": FLAGS,
        "record_count": len(records),
        "built_at_sec": built_at & 0xFFFFFFFF,
        "raw_size_bytes": len(raw),
        "gzip_size_bytes": len(gz),
        "raw_sha256": hashlib.sha256(raw).hexdigest(),
        "gzip_sha256": hashlib.sha256(gz).hexdigest(),
        "movie_count": movie_count,
        "tv_count": tv_count,
        "stats": stats,
    }
    manifest_path.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    return manifest, stats


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Build the LVDM v1 Douban/TMDB offline ID map.",
    )
    parser.add_argument(
        "--output-dir",
        default=".",
        help="directory for douban_tmdb_map.bin/.bin.gz/manifest.json (default: .)",
    )
    parser.add_argument(
        "--input-movie-json",
        help="local SPARQL JSON response for movie rows (enables offline mode)",
    )
    parser.add_argument(
        "--input-tv-json",
        help="local SPARQL JSON response for TV rows (enables offline mode)",
    )
    parser.add_argument("--endpoint", default=DEFAULT_ENDPOINT)
    parser.add_argument("--user-agent", default=DEFAULT_USER_AGENT)
    parser.add_argument("--page-size", type=int, default=DEFAULT_PAGE_SIZE)
    parser.add_argument("--timeout", type=float, default=90.0)
    parser.add_argument("--max-retries", type=int, default=DEFAULT_MAX_RETRIES)
    parser.add_argument("--backoff-base", type=float, default=DEFAULT_BACKOFF_BASE)
    parser.add_argument("--backoff-max", type=float, default=DEFAULT_BACKOFF_MAX)
    parser.add_argument(
        "--max-records",
        type=int,
        default=None,
        help="optional truncation of final sorted records (test packages)",
    )
    parser.add_argument(
        "--built-at",
        type=int,
        default=None,
        help="override build Unix timestamp (reproducible builds/tests)",
    )
    return parser


def main(argv: list[str] | None = None, stdout: TextIO | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    out = stdout or sys.stdout
    offline_mode = bool(args.input_movie_json or args.input_tv_json)

    if offline_mode:
        movie_bindings = (
            load_bindings_file(args.input_movie_json) if args.input_movie_json else []
        )
        tv_bindings = load_bindings_file(args.input_tv_json) if args.input_tv_json else []
    else:
        log = lambda message: print(message, file=sys.stderr)
        movie_bindings = fetch_all_bindings(
            "movie",
            endpoint=args.endpoint,
            user_agent=args.user_agent,
            page_size=args.page_size,
            timeout=args.timeout,
            max_retries=args.max_retries,
            backoff_base=args.backoff_base,
            backoff_max=args.backoff_max,
            log=log,
        )
        tv_bindings = fetch_all_bindings(
            "tv",
            endpoint=args.endpoint,
            user_agent=args.user_agent,
            page_size=args.page_size,
            timeout=args.timeout,
            max_retries=args.max_retries,
            backoff_base=args.backoff_base,
            backoff_max=args.backoff_max,
            log=log,
        )

    manifest, stats = write_outputs(
        output_dir=args.output_dir,
        movie_bindings=movie_bindings,
        tv_bindings=tv_bindings,
        max_records=args.max_records,
        built_at_sec=args.built_at,
    )
    summary = {
        "input_rows": stats["input_rows"],
        "filtered_single_season": stats["filtered_single_season"],
        "filtered_non_first_season": stats["filtered_non_first_season"],
        "filtered_invalid_id": stats["filtered_invalid_id"],
        "duplicate_pairs_removed": stats["duplicate_pairs_removed"],
        "ambiguous_groups_dropped": stats["ambiguous_groups_dropped"],
        "ambiguous_records_dropped": stats["ambiguous_records_dropped"],
        "movie_records": stats["movie_records"],
        "tv_records": stats["tv_records"],
        "total_records": stats["total_records"],
        "record_count": manifest["record_count"],
        "raw_size_bytes": manifest["raw_size_bytes"],
        "gzip_size_bytes": manifest["gzip_size_bytes"],
    }
    print(json.dumps(summary, ensure_ascii=False, sort_keys=True), file=out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
