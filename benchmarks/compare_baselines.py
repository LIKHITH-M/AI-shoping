#!/usr/bin/env python3
"""
Compare two benchmark result directories (e.g., stored baseline vs new run):
  python benchmarks/compare_baselines.py benchmarks/baselines/v1_initial_2026-12-18 benchmarks/results
"""
import json
import statistics
import sys
from pathlib import Path


def load_json(path: Path):
    if not path.exists():
        return None
    return json.loads(path.read_text(encoding="utf-8"))


def fmt_delta(base, curr, lower_is_better=True):
    if base is None or curr is None:
        return "N/A"
    if base == 0:
        if curr == 0:
            return "0.00% (SAME)"
        return "N/A (from 0)"
    pct = ((curr - base) / base) * 100.0
    sign = "+" if pct > 0 else ""
    good = (pct < 0) if lower_is_better else (pct > 0)
    tag = "IMPROVED" if (abs(pct) > 0.01 and good) else ("REGRESSED" if abs(pct) > 0.01 else "SAME")
    return f"{sign}{pct:.2f}% ({tag})"


def print_row(metric, base_v, curr_v, unit="", lower_is_better=True):
    b_str = f"{base_v:.2f}{unit}" if isinstance(base_v, (int, float)) else str(base_v)
    c_str = f"{curr_v:.2f}{unit}" if isinstance(curr_v, (int, float)) else str(curr_v)
    delta = fmt_delta(base_v, curr_v, lower_is_better) if isinstance(base_v, (int, float)) and isinstance(curr_v, (int, float)) else "-"
    print(f"| {metric} | {b_str} | {c_str} | {delta} |")


def extract_metrics(root: Path):
    m = {}
    a_with = load_json(root / "bench_a" / "with_redis_summary.json")
    if a_with:
        runs = a_with["k6_runs"]
        m["redis_overall_avg_ms"] = statistics.mean(r["overall_duration_ms"]["avg"] for r in runs)
        m["redis_overall_p95_ms"] = statistics.mean(r["overall_duration_ms"]["p(95)"] for r in runs)
        m["redis_overall_rps"] = statistics.mean(r["rps"] for r in runs)
        m["redis_products_avg_ms"] = statistics.mean(r["endpoints"]["ep_products_listing_ms"]["avg"] for r in runs)
        m["redis_detail_avg_ms"] = statistics.mean(r["endpoints"]["ep_product_detail_ms"]["avg"] for r in runs)
        m["redis_profile_avg_ms"] = statistics.mean(r["endpoints"]["ep_customer_profile_ms"]["avg"] for r in runs)
        m["redis_trending_avg_ms"] = statistics.mean(r["endpoints"]["ep_products_trending_ms"]["avg"] for r in runs)
        m["redis_hit_rate_pct"] = statistics.mean(r["redis_delta"]["hit_rate_pct"] for r in runs)

    be = load_json(root / "bench_be" / "bench_be_summary.json")
    if be:
        m["kafka_seq_checkout_avg_ms"] = be["bench_b"]["sequential_15_orders"]["api_avg_ms"]
        m["kafka_seq_e2e_avg_ms"] = be["bench_b"]["sequential_15_orders"]["e2e_outbox_to_consumer_avg_ms"]
        m["kafka_25conc_rps"] = statistics.mean(x["api_throughput_rps"] for x in be["bench_b"]["concurrent_25_checkouts_3trials"])
        m["outage_lost_events"] = be["bench_e"]["kafka_outage_recovery"]["lost_events"]

    bec = load_json(root / "bench_be" / "bench_be_clean_summary.json")
    if be and be.get("bench_b", {}).get("direct_kafka_200_events", {}).get("events_consumed", 0) > 0:
        m["kafka_200burst_eps"] = be["bench_b"]["direct_kafka_200_events"]["consume_throughput_eps"]
        m["kafka_dup_side_effects"] = be["bench_e"]["duplicate_event_delivery"]["duplicate_side_effects"]
    elif bec:
        m["kafka_200burst_eps"] = statistics.mean(x["throughput_eps"] for x in bec["valid_200_event_burst_3runs"])
        m["kafka_dup_side_effects"] = bec["duplicate_event_delivery"]["duplicate_side_effects"]

    c = load_json(root / "bench_c" / "bench_c_summary.json")
    if c:
        m["pgvector_hybrid_mrr"] = c["retrieval_quality"]["methods"]["hybrid_rrf"]["mrr"]
        m["pgvector_hybrid_ndcg5"] = c["retrieval_quality"]["methods"]["hybrid_rrf"]["ndcg_at_5"]
        m["pgvector_api_warm_avg_ms"] = c["retrieval_quality"]["methods"]["api_hybrid_warm"]["avg_latency_ms"]
        for row in c["catalog_scale_hnsw_vs_seq"]:
            if row["catalog_size"] == 25000:
                m["pgvector_25k_hnsw_avg_ms"] = row["vector_hnsw_avg_ms"]

    d = load_json(root / "bench_d" / "bench_d_summary.json")
    if d:
        for row in d["datasets"]:
            if row["datasetSize"] == 250000:
                m["analytics_250k_python_ms"] = row["python"]["avgElapsedMs"]
                m["analytics_250k_spark_ms"] = row["pyspark"]["avgTotalMs"]

    f = load_json(root / "bench_f" / "bench_f_summary.json")
    if f:
        m["conc50_avg_ms"] = statistics.mean(x["avg_latency_ms"] for x in f["concurrency_50_stock_5"])
        m["conc50_oversells"] = sum(x["overselling_incidents"] for x in f["concurrency_50_stock_5"])

    g = load_json(root / "bench_g" / "bench_g_summary.json")
    if g:
        m["ai_chat_avg_ms"] = g["chat_latency_ms"]["avg"]
        m["ai_chat_p95_ms"] = g["chat_latency_ms"]["p95"]
        m["ai_voice_stt_avg_ms"] = g["voice_stt_latency_ms"]["avg"]
        m["ai_budget_violation_pct"] = g["quality_rates"]["budget_violation_rate"] * 100.0
        m["ai_relevance_pct"] = g["quality_rates"]["recommendation_relevance_rate"] * 100.0
        m["ai_unsupported_claims"] = g["quality_rates"]["unsupported_claim_rate"]

    h = load_json(root / "bench_h" / "bench_h_summary.json")
    if h:
        for vus in ("10", "50", "100"):
            if vus in h["vu_tiers"]:
                m[f"load_{vus}vu_rps"] = statistics.mean(r["rps"] for r in h["vu_tiers"][vus])
                m[f"load_{vus}vu_p95_ms"] = statistics.mean(r["p95_ms"] for r in h["vu_tiers"][vus])
    return m


def main():
    base_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("benchmarks/baselines/v1_initial_2026-12-18")
    curr_dir = Path(sys.argv[2]) if len(sys.argv) > 2 else Path("benchmarks/results")
    b = extract_metrics(base_dir)
    c = extract_metrics(curr_dir)

    specs = [
        ("Redis Overall Read Avg Latency", "redis_overall_avg_ms", " ms", True),
        ("Redis Overall Read p95 Latency", "redis_overall_p95_ms", " ms", True),
        ("Redis Overall Throughput", "redis_overall_rps", " RPS", False),
        ("GET /api/products Avg Latency", "redis_products_avg_ms", " ms", True),
        ("GET /api/product/{id} Avg Latency", "redis_detail_avg_ms", " ms", True),
        ("GET /api/preferences/me Avg Latency", "redis_profile_avg_ms", " ms", True),
        ("GET /api/products/trending Avg Latency", "redis_trending_avg_ms", " ms", True),
        ("Redis Hit Rate", "redis_hit_rate_pct", "%", False),
        ("Kafka Checkout API Avg Latency", "kafka_seq_checkout_avg_ms", " ms", True),
        ("Kafka 25-Conc Checkout Throughput", "kafka_25conc_rps", " RPS", False),
        ("Kafka 200-Event Burst Throughput", "kafka_200burst_eps", " ev/s", False),
        ("Outage Lost Events", "outage_lost_events", "", True),
        ("Hybrid Search Warm API Latency", "pgvector_api_warm_avg_ms", " ms", True),
        ("pgvector 25k HNSW Latency", "pgvector_25k_hnsw_avg_ms", " ms", True),
        ("Hybrid Retrieval NDCG@5", "pgvector_hybrid_ndcg5", "", False),
        ("Python 250k Analytics Time", "analytics_250k_python_ms", " ms", True),
        ("PySpark 250k Analytics Time", "analytics_250k_spark_ms", " ms", True),
        ("50-Thread Checkout Avg Latency", "conc50_avg_ms", " ms", True),
        ("50-Thread Overselling Incidents", "conc50_oversells", "", True),
        ("AI Chat Avg Latency", "ai_chat_avg_ms", " ms", True),
        ("AI Voice STT Avg Latency", "ai_voice_stt_avg_ms", " ms", True),
        ("AI Budget Violation Rate", "ai_budget_violation_pct", "%", True),
        ("AI Recommendation Relevance", "ai_relevance_pct", "%", False),
        ("Load 10 VUs Throughput", "load_10vu_rps", " RPS", False),
        ("Load 50 VUs Throughput", "load_50vu_rps", " RPS", False),
        ("Load 100 VUs Throughput", "load_100vu_rps", " RPS", False),
        ("Load 100 VUs p95 Latency", "load_100vu_p95_ms", " ms", True),
    ]

    print(f"Baseline: {base_dir}")
    print(f"Current : {curr_dir}\n")
    print("| Metric | Baseline | Current | Delta |")
    print("|---|---|---|---|")
    for label, key, unit, lower_good in specs:
        if key in b or key in c:
            print_row(label, b.get(key), c.get(key), unit, lower_good)


if __name__ == "__main__":
    main()
