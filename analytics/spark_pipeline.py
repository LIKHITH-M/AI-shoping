#!/usr/bin/env python3
"""
Apache Spark + PySpark Distributed Batch & Structured Streaming Pipeline.
Demonstrates justified distributed workloads:
1. Batch ingestion, schema validation, deduplication, exponential time-decay preferences,
   and optional FP-Growth frequent itemset mining (only when transaction count >= threshold).
2. Structured Streaming Kafka consumer mode with watermarking and checkpointing for
   late-arriving events and sliding-window product trending aggregations.
"""
import argparse
import json
import math
import time
from pathlib import Path


def run_spark_batch(input_path: str, output_dir: str, master: str = "local[*]", fp_min_orders: int = 50):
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

    # Conditional FP-Growth co-occurrence mining only when sufficient interaction volume exists
    order_baskets = (
        cleaned_df.filter(F.col("eventType").isin("ORDER_PAID", "CART_ITEM_ADDED") & F.col("productId").isNotNull())
        .groupBy("pseudonymousCustomerId")
        .agg(F.collect_set("productId").alias("items"))
        .filter(F.size("items") >= 2)
    )
    basket_count = order_baskets.count()
    rules_count = 0
    if basket_count >= fp_min_orders:
        try:
            from pyspark.ml.fpm import FPGrowth  # pyrefly: ignore[missing-import]
            fp = FPGrowth(itemsCol="items", minSupport=0.05, minConfidence=0.3)
            model = fp.fit(order_baskets)
            rules_count = model.associationRules.count()
            model.associationRules.write.mode("overwrite").parquet(str(out / "spark_fpgrowth_rules.parquet"))
        except ImportError as exc:
            print(f"[warn] Skipping FPGrowth association rules (missing optional dependency: {exc})")

    valid_count = cleaned_df.count()
    spark.stop()
    elapsed_ms = (time.perf_counter() - start) * 1000.0
    return {
        "engine": "pyspark-batch",
        "validRows": valid_count,
        "basketCount": basket_count,
        "fpGrowthRules": rules_count,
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
    args = parser.parse_args()

    if args.mode == "stream":
        run_spark_streaming(args.kafka, args.checkpoint, args.out_dir)
    else:
        stats = run_spark_batch(args.input, args.out_dir)
        print(json.dumps(stats, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
