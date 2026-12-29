#!/usr/bin/env python3
"""
DuckDB Embedded Columnar OLAP Engine for Local Analytics & Parquet Querying.
Complements PySpark:
1. Executes identical behavioral ETL, time-decay scoring, spend/category stats,
   24h trending, and co-purchase pair extraction in-process with zero JVM startup.
2. Persists columnar OLAP tables to a local `.duckdb` file and queries existing
   Spark `.parquet` outputs instantaneously via SQL.
3. Reuses spark_pipeline._sync_to_postgres when syncing summary tables to PostgreSQL.
"""
import argparse
import json
import os
import time
from pathlib import Path

import duckdb

VALID_TYPES_SQL = (
    "'PRODUCT_VIEWED','PRODUCT_SEARCHED','CART_ITEM_ADDED','CART_ITEM_REMOVED',"
    "'ORDER_PLACED','ORDER_PAID','AI_RECOMMENDATION_SHOWN',"
    "'AI_RECOMMENDATION_CLICKED','AI_RECOMMENDATION_ACCEPTED'"
)


def _escape_sql_path(path_str: str) -> str:
    return Path(path_str).resolve().as_posix().replace("'", "''")


def run_duckdb_batch(
    input_path: str,
    output_dir: str,
    db_path: str | None = None,
    pg_dsn: str | None = None,
    write_parquet: bool = False,
) -> dict:
    """Runs vectorized DuckDB SQL ETL over behavioral JSONL and updates local OLAP tables."""
    start = time.perf_counter()
    out = Path(output_dir)
    out.mkdir(parents=True, exist_ok=True)
    target_db = db_path if db_path is not None else str(out / "ecom_analytics.duckdb")

    escaped_in = _escape_sql_path(input_path)
    now_ms = int(time.time() * 1000)
    cutoff_ms = now_ms - 24 * 3600 * 1000

    con = duckdb.connect(target_db)
    try:
        con.execute("PRAGMA threads=4;")

        con.execute(f"""
            CREATE OR REPLACE TEMP TABLE cleaned_events AS
            WITH raw AS (
                SELECT
                    eventId,
                    eventType,
                    schemaVersion,
                    pseudonymousCustomerId,
                    productId,
                    category,
                    brand,
                    price,
                    "timestamp" AS ts
                FROM read_json(
                    '{escaped_in}',
                    format='newline_delimited',
                    columns={{
                        eventId: 'VARCHAR',
                        eventType: 'VARCHAR',
                        schemaVersion: 'INTEGER',
                        pseudonymousCustomerId: 'VARCHAR',
                        productId: 'INTEGER',
                        category: 'VARCHAR',
                        brand: 'VARCHAR',
                        price: 'DOUBLE',
                        "timestamp": 'BIGINT',
                        is_synthetic: 'BOOLEAN'
                    }},
                    ignore_errors=true
                )
                WHERE eventId IS NOT NULL
                  AND pseudonymousCustomerId IS NOT NULL
                  AND eventType IN ({VALID_TYPES_SQL})
                  AND "timestamp" > 0
            ),
            dedup AS (
                SELECT *, ROW_NUMBER() OVER (PARTITION BY eventId ORDER BY ts) AS rn
                FROM raw
            )
            SELECT
                eventId,
                eventType,
                pseudonymousCustomerId,
                productId,
                category,
                brand,
                price,
                ts,
                (
                    CASE
                        WHEN eventType IN ('ORDER_PAID', 'ORDER_PLACED') THEN 5.0
                        WHEN eventType IN ('AI_RECOMMENDATION_ACCEPTED', 'CART_ITEM_ADDED') THEN 3.0
                        WHEN eventType = 'AI_RECOMMENDATION_CLICKED' THEN 2.0
                        WHEN eventType = 'PRODUCT_VIEWED' THEN 1.0
                        WHEN eventType = 'PRODUCT_SEARCHED' THEN 0.8
                        WHEN eventType = 'AI_RECOMMENDATION_SHOWN' THEN 0.2
                        ELSE -0.5
                    END
                    * EXP(-0.015 * GREATEST(0.0, ({now_ms} - ts) / 3600000.0))
                ) AS decayedWeight
            FROM dedup
            WHERE rn = 1;
        """)

        con.execute("""
            CREATE OR REPLACE TABLE category_affinities AS
            SELECT
                pseudonymousCustomerId,
                LOWER(category) AS category,
                ROUND(SUM(decayedWeight), 4) AS score
            FROM cleaned_events
            WHERE category IS NOT NULL
            GROUP BY pseudonymousCustomerId, LOWER(category);
        """)

        con.execute("""
            CREATE OR REPLACE TABLE spend_stats AS
            SELECT
                pseudonymousCustomerId,
                ROUND(AVG(price), 2) AS avgSpend,
                MIN(price) AS minSpend,
                MAX(price) AS maxSpend,
                COUNT(*) AS orderCount
            FROM cleaned_events
            WHERE eventType IN ('ORDER_PAID', 'ORDER_PLACED') AND price > 0
            GROUP BY pseudonymousCustomerId;
        """)

        con.execute(f"""
            CREATE OR REPLACE TABLE trending_top20 AS
            SELECT
                productId,
                ROUND(SUM(decayedWeight), 3) AS popularityScore
            FROM cleaned_events
            WHERE ts >= {cutoff_ms} AND productId IS NOT NULL
            GROUP BY productId
            ORDER BY popularityScore DESC
            LIMIT 20;
        """)

        con.execute("""
            CREATE OR REPLACE TABLE category_stats AS
            SELECT
                category,
                ROUND(SUM(decayedWeight), 4) AS interaction_score,
                COUNT(*) AS event_count,
                COUNT(DISTINCT pseudonymousCustomerId) AS unique_customers,
                ROUND(COALESCE(AVG(CASE
                    WHEN eventType IN ('ORDER_PAID', 'ORDER_PLACED') AND price > 0 THEN price
                END), 0.0), 2) AS avg_order_value
            FROM cleaned_events
            WHERE category IS NOT NULL
            GROUP BY category;
        """)

        con.execute("""
            CREATE OR REPLACE TABLE product_pairs AS
            WITH baskets AS (
                SELECT DISTINCT pseudonymousCustomerId, productId
                FROM cleaned_events
                WHERE eventType IN ('ORDER_PAID', 'CART_ITEM_ADDED') AND productId IS NOT NULL
            ),
            multi_baskets AS (
                SELECT pseudonymousCustomerId
                FROM baskets
                GROUP BY pseudonymousCustomerId
                HAVING COUNT(*) >= 2
            ),
            valid_baskets AS (
                SELECT b.pseudonymousCustomerId, b.productId
                FROM baskets b
                JOIN multi_baskets m ON b.pseudonymousCustomerId = m.pseudonymousCustomerId
            ),
            totals AS (
                SELECT COUNT(DISTINCT pseudonymousCustomerId) AS total_baskets FROM valid_baskets
            ),
            item_counts AS (
                SELECT productId, COUNT(*) AS cnt FROM valid_baskets GROUP BY productId
            ),
            co_occur AS (
                SELECT a.productId AS item_a, b.productId AS item_b, COUNT(*) AS co_cnt
                FROM valid_baskets a
                JOIN valid_baskets b
                  ON a.pseudonymousCustomerId = b.pseudonymousCustomerId
                 AND a.productId <> b.productId
                GROUP BY a.productId, b.productId
            )
            SELECT
                c.item_a AS product_id,
                c.item_b AS recommended_product_id,
                ROUND(c.co_cnt::DOUBLE / GREATEST(ia.cnt, 1), 4) AS confidence,
                ROUND(c.co_cnt::DOUBLE / GREATEST(t.total_baskets, 1), 4) AS support,
                ROUND(
                    (c.co_cnt::DOUBLE / GREATEST(ia.cnt, 1))
                    / GREATEST(ib.cnt::DOUBLE / GREATEST(t.total_baskets, 1), 1e-6),
                    4
                ) AS lift,
                'duckdb_co_occurrence' AS source
            FROM co_occur c
            CROSS JOIN totals t
            JOIN item_counts ia ON ia.productId = c.item_a
            JOIN item_counts ib ON ib.productId = c.item_b
            ORDER BY c.co_cnt DESC
            LIMIT 500;
        """)

        if write_parquet:
            for tbl in ("category_affinities", "spend_stats", "trending_top20", "product_pairs"):
                pq_path = _escape_sql_path(str(out / f"duckdb_{tbl}.parquet"))
                con.execute(f"COPY {tbl} TO '{pq_path}' (FORMAT PARQUET);")

        valid_count = int(con.execute("SELECT COUNT(*) FROM cleaned_events").fetchone()[0])
        pair_rows = con.execute(
            "SELECT product_id, recommended_product_id, confidence, support, lift, source FROM product_pairs"
        ).fetchall()
        category_rows = con.execute(
            "SELECT category, interaction_score, event_count, unique_customers, avg_order_value FROM category_stats"
        ).fetchall()
        trending_rows = [
            (int(pid), float(score), idx + 1)
            for idx, (pid, score) in enumerate(
                con.execute("SELECT productId, popularityScore FROM trending_top20 ORDER BY popularityScore DESC").fetchall()
            )
        ]
    finally:
        con.close()

    pg_synced = False
    if pg_dsn:
        from spark_pipeline import _sync_to_postgres
        _sync_to_postgres(pg_dsn, pair_rows, category_rows, trending_rows)
        pg_synced = True

    elapsed_ms = (time.perf_counter() - start) * 1000.0
    return {
        "engine": "duckdb",
        "validRows": valid_count,
        "pairCount": len(pair_rows),
        "categoryCount": len(category_rows),
        "trendingCount": len(trending_rows),
        "pgSynced": pg_synced,
        "dbPath": target_db,
        "elapsedMs": round(elapsed_ms, 2),
        "throughputEventsPerSec": round(valid_count / max(elapsed_ms / 1000.0, 1e-6), 2),
    }


def query_parquet_summary(parquet_dir: str) -> dict:
    """Queries existing Spark Parquet output folders directly with zero Spark/JVM startup."""
    t0 = time.perf_counter()
    base = Path(parquet_dir)
    con = duckdb.connect(":memory:")
    summary = {"parquetDir": str(base), "datasets": {}}
    try:
        for sub in sorted(base.glob("*.parquet")):
            if sub.is_dir():
                glob_path = _escape_sql_path(str(sub)) + "/*.parquet"
                cnt = int(con.execute(f"SELECT COUNT(*) FROM read_parquet('{glob_path}')").fetchone()[0])
                cols = [r[0] for r in con.execute(f"DESCRIBE SELECT * FROM read_parquet('{glob_path}')").fetchall()]
                sample = [
                    dict(zip(cols, row))
                    for row in con.execute(f"SELECT * FROM read_parquet('{glob_path}') LIMIT 5").fetchall()
                ]
                summary["datasets"][sub.name] = {"rows": cnt, "columns": cols, "sample": sample}
    finally:
        con.close()
    summary["queryMs"] = round((time.perf_counter() - t0) * 1000.0, 2)
    return summary


def run_sql_query(sql: str, db_path: str) -> list[dict]:
    con = duckdb.connect(db_path, read_only=True)
    try:
        cur = con.execute(sql)
        cols = [d[0] for d in cur.description]
        return [dict(zip(cols, row)) for row in cur.fetchall()]
    finally:
        con.close()


def main() -> int:
    parser = argparse.ArgumentParser(description="DuckDB OLAP analytics and Parquet SQL runner")
    parser.add_argument("--input", default="analytics/data/synthetic_events.jsonl")
    parser.add_argument("--out-dir", default="analytics/output")
    parser.add_argument("--db-path", default="")
    parser.add_argument("--write-parquet", action="store_true")
    parser.add_argument("--pg-dsn", default="")
    parser.add_argument("--sync-pg", action="store_true")
    parser.add_argument("--summary", action="store_true", help="Summarize Parquet folders under --out-dir")
    parser.add_argument("--query", default="", help="Execute a read-only SQL query against --db-path")
    args = parser.parse_args()

    if args.summary:
        print(json.dumps(query_parquet_summary(args.out_dir), indent=2, default=str))
        return 0

    if args.query:
        db = args.db_path or str(Path(args.out_dir) / "ecom_analytics.duckdb")
        print(json.dumps(run_sql_query(args.query, db), indent=2, default=str))
        return 0

    pg_dsn = args.pg_dsn.strip() or (os.getenv("PG_ANALYTICS_DSN", "").strip() if args.sync_pg else "")
    stats = run_duckdb_batch(
        args.input,
        args.out_dir,
        db_path=args.db_path or None,
        pg_dsn=pg_dsn or None,
        write_parquet=args.write_parquet,
    )
    print(json.dumps(stats, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
