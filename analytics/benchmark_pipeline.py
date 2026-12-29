#!/usr/bin/env python3
"""
Benchmarks the baseline Python personalization pipeline against DuckDB (embedded OLAP)
and PySpark batch processing across multiple synthetic dataset sizes.
"""
import json
from pathlib import Path
from generate_synthetic_dataset import generate_events
from baseline_pipeline import run_baseline


def main() -> int:
    sizes = [1000, 10000, 50000]
    tmp_dir = Path("analytics/data/bench")
    tmp_dir.mkdir(parents=True, exist_ok=True)
    results = []

    try:
        import duckdb  # noqa: F401
        from duckdb_analytics import run_duckdb_batch
        duckdb_available = True
    except ImportError:
        duckdb_available = False

    try:
        import pyspark  # noqa: F401
        spark_available = True
    except ImportError:
        spark_available = False

    for n in sizes:
        dataset_path = tmp_dir / f"events_{n}.jsonl"
        events = generate_events(n, max(100, n // 20))
        with dataset_path.open("w", encoding="utf-8") as f:
            for e in events:
                f.write(json.dumps(e) + "\n")

        base_stats = run_baseline(dataset_path, Path("analytics/output/bench"))
        entry = {"datasetSize": n, "baseline": base_stats}

        if duckdb_available:
            entry["duckdb"] = run_duckdb_batch(
                str(dataset_path),
                "analytics/output/bench_duckdb",
                db_path=":memory:",
            )
        else:
            entry["duckdb"] = {"status": "skipped", "reason": "duckdb package not installed"}

        if spark_available:
            try:
                from spark_pipeline import run_spark_batch
                entry["pyspark"] = run_spark_batch(str(dataset_path), "analytics/output/bench_spark")
            except Exception as exc:
                entry["pyspark"] = {
                    "status": "skipped",
                    "reason": f"PySpark local execution unavailable on host ({type(exc).__name__}); use ecom-spark container",
                }
        else:
            entry["pyspark"] = {"status": "skipped", "reason": "pyspark package not installed in local Python environment"}

        results.append(entry)

    out_report = Path("analytics/output/benchmark_results.json")
    out_report.parent.mkdir(parents=True, exist_ok=True)
    out_report.write_text(json.dumps(results, indent=2), encoding="utf-8")
    print(json.dumps(results, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
