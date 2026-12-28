#!/usr/bin/env python3
"""
Apache Spark + PySpark Distributed Batch & Structured Streaming Pipeline.
Demonstrates justified distributed workloads:
1. Batch ingestion, schema validation, deduplication, exponential time-decay preferences,
   category/spend/trending aggregations, FP-Growth co-purchase mining (with pure-PySpark
   co-occurrence fallback), Parquet archive export, and closed-loop PostgreSQL serving sync.
2. Structured Streaming Kafka consumer mode with watermarking and checkpointing for
   late-arriving events and sliding-window product trending aggregations.
"""
import argparse
import json
import os
import time
from datetime import datetime, timezone
from pathlib import Path


def _extract_cooccurrence_pairs(order_baskets, total_baskets: int, F):
    """Pure-PySpark pairwise co-occurrence fallback when FP-Growth yields no rules or lacks numpy."""
    if total_baskets <= 0:
        return []
    exploded_a = order_baskets.select(
        F.col("pseudonymousCustomerId"),
        F.explode("items").alias("item_a"),
    )
    exploded_b = exploded_a.select(
        F.col("pseudonymousCustomerId"),
        F.col("item_a").alias("item_b"),
    )
    item_counts = {
        int(r["item_a"]): int(r["cnt"])
        for r in exploded_a.groupBy("item_a").agg(F.count("*").alias("cnt")).collect()
    }
    pair_rows = (
        exploded_a.join(exploded_b, on="pseudonymousCustomerId")
        .filter(F.col("item_a") != F.col("item_b"))
        .groupBy("item_a", "item_b")
        .agg(F.count("*").alias("co_cnt"))
        .orderBy(F.desc("co_cnt"))
        .limit(200)
        .collect()
    )
    results = []
    for row in pair_rows:
        a = int(row["item_a"])
        b = int(row["item_b"])
        co_cnt = int(row["co_cnt"])
        cnt_a = max(item_counts.get(a, 1), 1)
        cnt_b = max(item_counts.get(b, 1), 1)
        support = co_cnt / float(total_baskets)
        confidence = co_cnt / float(cnt_a)
        prob_b = cnt_b / float(total_baskets)
        lift = confidence / max(prob_b, 1e-6)
        results.append((a, b, round(confidence, 4), round(support, 4), round(lift, 4), "co_occurrence"))
    return results


def _sync_to_postgres(pg_dsn: str, pair_rows, category_rows, trending_rows):
    import psycopg2  # pyrefly: ignore[missing-import]
    from psycopg2.extras import execute_values  # pyrefly: ignore[missing-import]

    now = datetime.now(timezone.utc).replace(tzinfo=None)
    conn = psycopg2.connect(pg_dsn)
    try:
        with conn:
            with conn.cursor() as cur:
                cur.execute("""
                    CREATE TABLE IF NOT EXISTS analytics_product_pairs (
                        id BIGSERIAL PRIMARY KEY,
                        product_id INTEGER NOT NULL,
                        recommended_product_id INTEGER NOT NULL,
                        confidence DOUBLE PRECISION NOT NULL,
                        support DOUBLE PRECISION NOT NULL,
                        lift DOUBLE PRECISION NOT NULL,
                        source VARCHAR(32) NOT NULL,
                        updated_at TIMESTAMP NOT NULL,
                        CONSTRAINT uk_analytics_pair UNIQUE (product_id, recommended_product_id)
                    );
                    CREATE INDEX IF NOT EXISTS idx_analytics_pairs_product
                        ON analytics_product_pairs (product_id, confidence DESC, lift DESC);

                    CREATE TABLE IF NOT EXISTS analytics_category_stats (
                        category VARCHAR(120) PRIMARY KEY,
                        interaction_score DOUBLE PRECISION NOT NULL,
                        event_count BIGINT NOT NULL,
                        unique_customers BIGINT NOT NULL,
                        avg_order_value DOUBLE PRECISION NOT NULL,
                        updated_at TIMESTAMP NOT NULL
                    );

                    CREATE TABLE IF NOT EXISTS analytics_trending_snapshot (
                        product_id INTEGER PRIMARY KEY,
                        popularity_score DOUBLE PRECISION NOT NULL,
                        rank_position INTEGER NOT NULL,
                        updated_at TIMESTAMP NOT NULL
                    );
                """)

                cur.execute("TRUNCATE TABLE analytics_product_pairs RESTART IDENTITY;")
                if pair_rows:
                    execute_values(
                        cur,
                        """
                        INSERT INTO analytics_product_pairs
                            (product_id, recommended_product_id, confidence, support, lift, source, updated_at)
                        VALUES %s
                        ON CONFLICT (product_id, recommended_product_id) DO UPDATE SET
                            confidence = EXCLUDED.confidence,
                            support = EXCLUDED.support,
                            lift = EXCLUDED.lift,
                            source = EXCLUDED.source,
                            updated_at = EXCLUDED.updated_at
                        """,
                        [(a, b, conf, sup, lift, src, now) for (a, b, conf, sup, lift, src) in pair_rows],
                    )

                cur.execute("TRUNCATE TABLE analytics_category_stats;")
                if category_rows:
                    execute_values(
                        cur,
                        """
                        INSERT INTO analytics_category_stats
                            (category, interaction_score, event_count, unique_customers, avg_order_value, updated_at)
                        VALUES %s
                        """,
                        [(cat, score, cnt, custs, aov, now) for (cat, score, cnt, custs, aov) in category_rows],
                    )

                cur.execute("TRUNCATE TABLE analytics_trending_snapshot;")
                if trending_rows:
                    execute_values(
                        cur,
                        """
                        INSERT INTO analytics_trending_snapshot
                            (product_id, popularity_score, rank_position, updated_at)
                        VALUES %s
                        """,
                        [(pid, score, rank, now) for (pid, score, rank) in trending_rows],
                    )
    finally:
        conn.close()


def run_spark_batch(
    input_path: str,
    output_dir: str,
    master: str = "local[*]",
    fp_min_orders: int = 50,
    pg_dsn: str | None = None,
):
    from pyspark.sql import SparkSession, functions as F  # pyrefly: ignore[missing-import]
    from pyspark.sql.types import StructType, StructField, StringType, IntegerType, LongType, DoubleType, BooleanType  # pyrefly: ignore[missing-import]

    start = time.perf_counter()
    spark = (
        SparkSession.builder
        .appName("EcomPersonalizationBatchPipeline")
        .master(master)
        .config("spark.driver.memory", "1g")
        .config("spark.sql.shuffle.partitions", "4")
        .getOrCreate()
    )
    spark.sparkContext.setLogLevel("WARN")

    schema = StructType([
        StructField("eventId", StringType(), True),
        StructField("eventType", StringType(), True),
        StructField("schemaVersion", IntegerType(), True),
        StructField("pseudonymousCustomerId", StringType(), True),
        StructField("productId", IntegerType(), True),
        StructField("category", StringType(), True),
        StructField("brand", StringType(), True),
        StructField("price", DoubleType(), True),
        StructField("timestamp", LongType(), True),
        StructField("is_synthetic", BooleanType(), True),
    ])

    raw_df = spark.read.schema(schema).json(input_path)
    valid_types = [
        "PRODUCT_VIEWED", "PRODUCT_SEARCHED", "CART_ITEM_ADDED", "CART_ITEM_REMOVED",
        "ORDER_PLACED", "ORDER_PAID", "AI_RECOMMENDATION_SHOWN",
        "AI_RECOMMENDATION_CLICKED", "AI_RECOMMENDATION_ACCEPTED",
    ]

    cleaned_df = (
        raw_df
        .filter(F.col("eventId").isNotNull() & F.col("pseudonymousCustomerId").isNotNull())
        .filter(F.col("eventType").isin(valid_types) & (F.col("timestamp") > 0))
        .dropDuplicates(["eventId"])
    )

    now_ms = int(time.time() * 1000)
    weight_expr = (
        F.when(F.col("eventType").isin("ORDER_PAID", "ORDER_PLACED"), 5.0)
        .when(F.col("eventType").isin("AI_RECOMMENDATION_ACCEPTED", "CART_ITEM_ADDED"), 3.0)
        .when(F.col("eventType") == "AI_RECOMMENDATION_CLICKED", 2.0)
        .when(F.col("eventType") == "PRODUCT_VIEWED", 1.0)
        .when(F.col("eventType") == "PRODUCT_SEARCHED", 0.8)
        .when(F.col("eventType") == "AI_RECOMMENDATION_SHOWN", 0.2)
        .otherwise(-0.5)
    )

    weighted_df = cleaned_df.withColumn(
        "decayedWeight",
        weight_expr * F.exp(F.lit(-0.015) * F.greatest(F.lit(0.0), (F.lit(now_ms) - F.col("timestamp")) / 3600000.0)),
    )

    cat_affinities = (
        weighted_df.filter(F.col("category").isNotNull())
        .groupBy("pseudonymousCustomerId", F.lower(F.col("category")).alias("category"))
        .agg(F.round(F.sum("decayedWeight"), 4).alias("score"))
    )

    spend_stats = (
        cleaned_df.filter(F.col("eventType").isin("ORDER_PAID", "ORDER_PLACED") & (F.col("price") > 0))
        .groupBy("pseudonymousCustomerId")
        .agg(
            F.round(F.avg("price"), 2).alias("avgSpend"),
            F.min("price").alias("minSpend"),
            F.max("price").alias("maxSpend"),
            F.count("*").alias("orderCount"),
        )
    )

    cutoff_ms = now_ms - 24 * 3600 * 1000
    trending_df = (
        weighted_df.filter((F.col("timestamp") >= cutoff_ms) & F.col("productId").isNotNull())
        .groupBy("productId")
        .agg(F.round(F.sum("decayedWeight"), 3).alias("popularityScore"))
        .orderBy(F.desc("popularityScore"))
        .limit(20)
    )

    out = Path(output_dir)
    out.mkdir(parents=True, exist_ok=True)
    cat_affinities.write.mode("overwrite").parquet(str(out / "spark_category_affinities.parquet"))
    spend_stats.write.mode("overwrite").parquet(str(out / "spark_spend_stats.parquet"))
    trending_df.write.mode("overwrite").parquet(str(out / "spark_trending.parquet"))

    # Conditional FP-Growth co-occurrence mining (with pure-PySpark fallback)
    order_baskets = (
        cleaned_df.filter(F.col("eventType").isin("ORDER_PAID", "CART_ITEM_ADDED") & F.col("productId").isNotNull())
        .groupBy("pseudonymousCustomerId")
        .agg(F.collect_set("productId").alias("items"))
        .filter(F.size("items") >= 2)
    )
    basket_count = order_baskets.count()
    rules_count = 0
    pair_rows = []
    if basket_count >= fp_min_orders:
        try:
            from pyspark.ml.fpm import FPGrowth  # pyrefly: ignore[missing-import]
            fp = FPGrowth(itemsCol="items", minSupport=0.005, minConfidence=0.1)
            model = fp.fit(order_baskets)
            rules_df = model.associationRules
            rules_count = rules_df.count()
            rules_df.write.mode("overwrite").parquet(str(out / "spark_fpgrowth_rules.parquet"))
            if pg_dsn and rules_count > 0:
                best_pairs = {}
                for row in (
                    rules_df
                    .filter((F.size("antecedent") == 1) & (F.size("consequent") == 1))
                    .orderBy(F.desc("confidence"), F.desc("lift"))
                    .limit(500)
                    .collect()
                ):
                    a = int(row["antecedent"][0])
                    b = int(row["consequent"][0])
                    if a == b:
                        continue
                    key = (a, b)
                    if key not in best_pairs:
                        best_pairs[key] = (
                            a, b,
                            round(float(row["confidence"]), 4),
                            round(float(row["support"]), 4),
                            round(float(row["lift"]), 4),
                            "fpgrowth",
                        )
                pair_rows = list(best_pairs.values())
        except ImportError as exc:
            print(f"[warn] Skipping FPGrowth association rules (missing optional dependency: {exc})")

    if pg_dsn and not pair_rows and basket_count > 0:
        pair_rows = _extract_cooccurrence_pairs(order_baskets, basket_count, F)

    pg_synced = False
    if pg_dsn:
        cat_summary_df = (
            weighted_df.filter(F.col("category").isNotNull())
            .groupBy(F.col("category"))
            .agg(
                F.round(F.sum("decayedWeight"), 4).alias("interaction_score"),
                F.count("*").alias("event_count"),
                F.countDistinct("pseudonymousCustomerId").alias("unique_customers"),
                F.round(
                    F.coalesce(
                        F.avg(F.when(F.col("eventType").isin("ORDER_PAID", "ORDER_PLACED") & (F.col("price") > 0), F.col("price"))),
                        F.lit(0.0),
                    ),
                    2,
                ).alias("avg_order_value"),
            )
            .collect()
        )
        category_rows = [
            (
                str(r["category"]),
                float(r["interaction_score"]),
                int(r["event_count"]),
                int(r["unique_customers"]),
                float(r["avg_order_value"]),
            )
            for r in cat_summary_df
        ]
        trending_rows = [
            (int(r["productId"]), float(r["popularityScore"]), idx + 1)
            for idx, r in enumerate(trending_df.collect())
        ]
        _sync_to_postgres(pg_dsn, pair_rows, category_rows, trending_rows)
        pg_synced = True

    valid_count = cleaned_df.count()
    spark.stop()
    elapsed_ms = (time.perf_counter() - start) * 1000.0
    return {
        "engine": "pyspark-batch",
        "validRows": valid_count,
        "basketCount": basket_count,
        "fpGrowthRules": rules_count,
        "pgPairCount": len(pair_rows),
        "pgSynced": pg_synced,
        "elapsedMs": round(elapsed_ms, 2),
        "throughputEventsPerSec": round(valid_count / max(elapsed_ms / 1000.0, 1e-6), 2),
    }


def run_spark_streaming(kafka_bootstrap: str, checkpoint_dir: str, output_dir: str):
    """Structured Streaming job reading `user-behavior-events` with 10-minute watermark & sliding window."""
    from pyspark.sql import SparkSession, functions as F  # pyrefly: ignore[missing-import]
    from pyspark.sql.types import StructType, StructField, StringType, IntegerType, LongType  # pyrefly: ignore[missing-import]

    spark = (
        SparkSession.builder
        .appName("EcomBehaviorStructuredStreaming")
        .master("local[2]")
        .config("spark.driver.memory", "1g")
        .getOrCreate()
    )
    spark.sparkContext.setLogLevel("WARN")

    schema = StructType([
        StructField("eventId", StringType(), True),
        StructField("eventType", StringType(), True),
        StructField("pseudonymousCustomerId", StringType(), True),
        StructField("productId", IntegerType(), True),
        StructField("category", StringType(), True),
        StructField("timestamp", LongType(), True),
    ])

    raw_stream = (
        spark.readStream
        .format("kafka")
        .option("kafka.bootstrap.servers", kafka_bootstrap)
        .option("subscribe", "user-behavior-events")
        .option("startingOffsets", "latest")
        .load()
    )

    events = (
        raw_stream.selectExpr("CAST(value AS STRING) as json_str")
        .select(F.from_json(F.col("json_str"), schema).alias("e"))
        .select("e.*")
        .filter(F.col("eventId").isNotNull() & F.col("productId").isNotNull())
        .withColumn("eventTime", F.to_timestamp(F.col("timestamp") / 1000.0))
        .withWatermark("eventTime", "10 minutes")
        .dropDuplicates(["eventId", "eventTime"])
    )

    windowed_popularity = (
        events
        .groupBy(F.window("eventTime", "15 minutes", "5 minutes"), F.col("productId"), F.col("category"))
        .count()
    )

    query = (
        windowed_popularity.writeStream
        .outputMode("update")
        .format("parquet")
        .option("checkpointLocation", checkpoint_dir)
        .option("path", output_dir)
        .start()
    )
    query.awaitTermination()


def main() -> int:
    parser = argparse.ArgumentParser(description="Run PySpark batch or streaming analytics pipeline")
    parser.add_argument("--mode", choices=["batch", "stream"], default="batch")
    parser.add_argument("--input", default="analytics/data/synthetic_events.jsonl")
    parser.add_argument("--out-dir", default="analytics/output")
    parser.add_argument("--kafka", default="localhost:9092")
    parser.add_argument("--checkpoint", default="analytics/checkpoints/behavior")
    parser.add_argument("--pg-dsn", default="", help="Optional PostgreSQL DSN to persist summary analytics tables")
    parser.add_argument("--sync-pg", action="store_true", help="Sync outputs using PG_ANALYTICS_DSN environment variable")
    args = parser.parse_args()

    pg_dsn = args.pg_dsn.strip() or (os.getenv("PG_ANALYTICS_DSN", "").strip() if args.sync_pg else "")
    if args.mode == "stream":
        run_spark_streaming(args.kafka, args.checkpoint, args.out_dir)
    else:
        stats = run_spark_batch(args.input, args.out_dir, pg_dsn=pg_dsn or None)
        print(json.dumps(stats, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
