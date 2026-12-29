#!/usr/bin/env python3
"""
Benchmark D: Single-Process Python vs DuckDB vs PySpark (apache/spark:3.5.3-python3 in Docker)
Datasets: 1,000 | 10,000 | 50,000 | 100,000 | 250,000 events
Runs: 1 warmup + 3 measured runs per size
Measures: Total execution time, startup overhead, post-startup execution time,
          events/sec, and peak memory / CPU consumption.
"""
import argparse
import json
import os
import statistics
import subprocess
import sys
import time
import tracemalloc
from pathlib import Path

sys.path.insert(0, str(Path("analytics").resolve()))
from generate_synthetic_dataset import generate_events
from baseline_pipeline import run_baseline

RESULTS_DIR = Path("benchmarks/results/bench_d")
RESULTS_DIR.mkdir(parents=True, exist_ok=True)
DATA_DIR = Path("analytics/data/bench_d")
DATA_DIR.mkdir(parents=True, exist_ok=True)


def run_cmd(cmd, check=True):
    return subprocess.run(cmd, capture_output=True, text=True, check=check)


def write_spark_helper():
    helper = Path("analytics/bench_spark_helper.py")
    helper.write_text(
        '''#!/usr/bin/env python3
import json
import resource
import sys
import time
from pathlib import Path
from pyspark.sql import SparkSession, functions as F
from pyspark.sql.types import StructType, StructField, StringType, IntegerType, LongType, DoubleType, BooleanType

def run_once(input_path: str, output_dir: str, fp_min_orders: int = 50):
    t_total0 = time.perf_counter()
    t_init0 = time.perf_counter()
    spark = (
        SparkSession.builder
        .appName("EcomBenchSpark")
        .master("local[*]")
        .config("spark.driver.memory", "1g")
        .config("spark.sql.shuffle.partitions", "4")
        .getOrCreate()
    )
    spark.sparkContext.setLogLevel("WARN")
    startup_ms = (time.perf_counter() - t_init0) * 1000.0

    t_proc0 = time.perf_counter()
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
    cat_affinities.write.mode("overwrite").parquet(str(out / "cat.parquet"))
    spend_stats.write.mode("overwrite").parquet(str(out / "spend.parquet"))
    trending_df.write.mode("overwrite").parquet(str(out / "trending.parquet"))
    valid_count = cleaned_df.count()
    proc_ms = (time.perf_counter() - t_proc0) * 1000.0
    spark.stop()
    total_ms = (time.perf_counter() - t_total0) * 1000.0
    rss_kb = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
    return {
        "validRows": valid_count,
        "startupMs": round(startup_ms, 2),
        "processingMs": round(proc_ms, 2),
        "totalMs": round(total_ms, 2),
        "totalThroughput": round(valid_count / (total_ms / 1000.0), 2),
        "procThroughput": round(valid_count / (proc_ms / 1000.0), 2),
        "pythonDriverMaxRssMB": round(rss_kb / 1024.0, 2),
    }

if __name__ == "__main__":
    print(json.dumps(run_once(sys.argv[1], sys.argv[2])))
''',
        encoding="utf-8",
    )
    return helper


def measure_python_baseline(dataset_path: Path):
    # Run in isolated subprocess so peak tracemalloc and wall time are clean per run
    code = (
        "import json, time, tracemalloc; "
        "from pathlib import Path; "
        "import sys; sys.path.insert(0, 'analytics'); "
        "from baseline_pipeline import run_baseline; "
        "tracemalloc.start(); "
        "t0 = time.perf_counter(); "
        f"stats = run_baseline(Path('{dataset_path.as_posix()}'), Path('analytics/output/bench_d_py')); "
        "wall = (time.perf_counter() - t0) * 1000.0; "
        "curr, peak = tracemalloc.get_traced_memory(); "
        "tracemalloc.stop(); "
        "stats['wallMs'] = round(wall, 2); "
        "stats['peakPythonMemMB'] = round(peak / (1024*1024), 3); "
        "print(json.dumps(stats))"
    )
    res = run_cmd([sys.executable, "-c", code])
    return json.loads(res.stdout.strip().splitlines()[-1])


def measure_duckdb(dataset_path: Path):
    code = (
        "import json, time, tracemalloc; "
        "import sys; sys.path.insert(0, 'analytics'); "
        "from duckdb_analytics import run_duckdb_batch; "
        "tracemalloc.start(); "
        "t0 = time.perf_counter(); "
        f"stats = run_duckdb_batch('{dataset_path.as_posix()}', 'analytics/output/bench_d_duckdb', db_path=':memory:'); "
        "wall = (time.perf_counter() - t0) * 1000.0; "
        "curr, peak = tracemalloc.get_traced_memory(); "
        "tracemalloc.stop(); "
        "stats['wallMs'] = round(wall, 2); "
        "stats['peakPythonMemMB'] = round(peak / (1024*1024), 3); "
        "print(json.dumps(stats))"
    )
    res = run_cmd([sys.executable, "-c", code])
    return json.loads(res.stdout.strip().splitlines()[-1])


def measure_spark_in_container(container_input: str, container_output: str):
    res = run_cmd([
        "docker", "exec", "ecom-spark",
        "/opt/spark/bin/spark-submit",
        "--master", "local[*]",
        "--driver-memory", "1g",
        "/opt/ecom-analytics/bench_spark_helper.py",
        container_input,
        container_output,
    ])
    # Parse last JSON line from stdout
    for line in reversed(res.stdout.strip().splitlines()):
        s = line.strip()
        if s.startswith("{") and s.endswith("}"):
            d = json.loads(s)
            break
    else:
        raise RuntimeError(f"Could not parse Spark output: {res.stdout}\nERR:{res.stderr}")
    # Also grab docker stats snapshot right after
    st = run_cmd(["docker", "stats", "--no-stream", "--format", "{{.CPUPerc}}|{{.MemUsage}}", "ecom-spark"], check=False)
    d["containerStats"] = st.stdout.strip()
    return d


def main():
    parser = argparse.ArgumentParser(description="Benchmark D: Python vs DuckDB vs PySpark")
    parser.add_argument("--mode", choices=["all", "duckdb"], default="all")
    args = parser.parse_args()

    helper = write_spark_helper() if args.mode == "all" else None
    sizes = [1000, 10000, 50000, 100000, 250000]
    results = []

    try:
        kafka_jar_present = False
        if args.mode == "all":
            jar_check = run_cmd(["docker", "exec", "ecom-spark", "sh", "-c", "ls /opt/spark/jars | grep -i kafka || true"], check=False)
            kafka_jar_present = bool(jar_check.stdout.strip())

        for n in sizes:
            ds_path = DATA_DIR / f"events_{n}.jsonl"
            if not ds_path.exists():
                evts = generate_events(n, max(100, n // 20))
                with ds_path.open("w", encoding="utf-8") as f:
                    for e in evts:
                        f.write(json.dumps(e) + "\n")

            # Warmup + 3 runs for Python baseline
            measure_python_baseline(ds_path)
            py_runs = [measure_python_baseline(ds_path) for _ in range(3)]
            py_avg_ms = statistics.mean(r["elapsedMs"] for r in py_runs)

            # Warmup + 3 runs for DuckDB
            measure_duckdb(ds_path)
            dk_runs = [measure_duckdb(ds_path) for _ in range(3)]
            dk_avg_ms = statistics.mean(r["elapsedMs"] for r in dk_runs)

            entry = {
                "datasetSize": n,
                "fileSizeMB": round(ds_path.stat().st_size / (1024 * 1024), 2),
                "python": {
                    "avgElapsedMs": round(py_avg_ms, 2),
                    "runsMs": [r["elapsedMs"] for r in py_runs],
                    "avgThroughput": round(statistics.mean(r["throughputEventsPerSec"] for r in py_runs), 2),
                    "peakMemMB": round(max(r["peakPythonMemMB"] for r in py_runs), 3),
                },
                "duckdb": {
                    "avgElapsedMs": round(dk_avg_ms, 2),
                    "runsMs": [r["elapsedMs"] for r in dk_runs],
                    "avgThroughput": round(statistics.mean(r["throughputEventsPerSec"] for r in dk_runs), 2),
                    "peakPythonMemMB": round(max(r["peakPythonMemMB"] for r in dk_runs), 3),
                    "speedupVsPython": round(py_avg_ms / max(dk_avg_ms, 1e-6), 3),
                },
            }

            if args.mode == "all":
                c_in = f"/opt/ecom-analytics/data/bench_d/events_{n}.jsonl"
                c_out = f"/opt/ecom-analytics/output/bench_d_spark_{n}"
                if n == 1000:
                    measure_spark_in_container(c_in, c_out)
                sp_runs = [measure_spark_in_container(c_in, c_out) for _ in range(3)]

                sp_total_avg_ms = statistics.mean(r["totalMs"] for r in sp_runs)
                sp_proc_avg_ms = statistics.mean(r["processingMs"] for r in sp_runs)
                sp_startup_avg_ms = statistics.mean(r["startupMs"] for r in sp_runs)

                entry["pyspark"] = {
                    "avgTotalMs": round(sp_total_avg_ms, 2),
                    "avgStartupMs": round(sp_startup_avg_ms, 2),
                    "avgProcessingMs": round(sp_proc_avg_ms, 2),
                    "runsTotalMs": [r["totalMs"] for r in sp_runs],
                    "avgTotalThroughput": round(statistics.mean(r["totalThroughput"] for r in sp_runs), 2),
                    "avgProcThroughput": round(statistics.mean(r["procThroughput"] for r in sp_runs), 2),
                    "containerStats": sp_runs[-1].get("containerStats"),
                }
                entry["speedupVsPythonTotal"] = round(py_avg_ms / sp_total_avg_ms, 3)

            results.append(entry)

        out = {
            "kafka_streaming_jar_bundled": kafka_jar_present,
            "datasets": results,
        }
        out_name = "bench_d_duckdb_summary.json" if args.mode == "duckdb" else "bench_d_summary.json"
        (RESULTS_DIR / out_name).write_text(json.dumps(out, indent=2), encoding="utf-8")
        print(json.dumps(out, indent=2))
    finally:
        if helper and helper.exists():
            helper.unlink()


if __name__ == "__main__":
    main()
