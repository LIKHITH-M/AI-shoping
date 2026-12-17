#!/usr/bin/env python3
"""
Benchmark A: Redis Caching Performance & Cold-vs-Warm Analysis
Measures:
1. Cold-cache vs Warm-cache per-endpoint latency (3 trials, flushing Redis DB 1 each trial)
2. 3x k6 concurrent runs (10 VUs, 15s + 5s warmup) with Redis ON vs Redis OFF
3. Exact PostgreSQL scan/commit counts (pg_stat_user_tables / pg_stat_database) & Redis hit/miss rates
"""
import json
import os
import statistics
import subprocess
import time
from pathlib import Path
import requests

BASE_URL = "http://localhost:8081"
RESULTS_DIR = Path("benchmarks/results/bench_a")
RESULTS_DIR.mkdir(parents=True, exist_ok=True)


def run_cmd(cmd, check=True):
    return subprocess.run(cmd, capture_output=True, text=True, check=check)


def psql_stats():
    q = (
        "SELECT coalesce(sum(seq_scan),0) || '|' || coalesce(sum(idx_scan),0) "
        "FROM pg_stat_user_tables;"
    )
    out1 = run_cmd(["docker", "exec", "ecom-postgres", "psql", "-U", "ecom_user", "-d", "ecom_bench", "-tAc", q]).stdout.strip()
    seq, idx = [int(x) for x in out1.split("|")]
    q2 = (
        "SELECT xact_commit || '|' || tup_fetched || '|' || blks_read || '|' || blks_hit "
        "FROM pg_stat_database WHERE datname='ecom_bench';"
    )
    out2 = run_cmd(["docker", "exec", "ecom-postgres", "psql", "-U", "ecom_user", "-d", "ecom_bench", "-tAc", q2]).stdout.strip()
    xact, fetched, blks_read, blks_hit = [int(x) for x in out2.split("|")]
    return {
        "seq_scan": seq,
        "idx_scan": idx,
        "total_table_scans": seq + idx,
        "xact_commit": xact,
        "tup_fetched": fetched,
        "blks_read": blks_read,
        "blks_hit": blks_hit,
    }


def redis_stats():
    res = run_cmd(["docker", "exec", "ecom-redis", "redis-cli", "INFO", "stats"], check=False)
    if res.returncode != 0:
        return None
    hits = misses = 0
    for line in res.stdout.splitlines():
        if line.startswith("keyspace_hits:"):
            hits = int(line.split(":")[1].strip())
        elif line.startswith("keyspace_misses:"):
            misses = int(line.split(":")[1].strip())
    return {"hits": hits, "misses": misses}


def flush_redis_db1():
    run_cmd(["docker", "exec", "ecom-redis", "redis-cli", "-n", "1", "FLUSHDB"])


def auth_headers():
    uname = f"bench_a_{int(time.time()*1000)}"
    pwd = "Password123!"
    requests.post(f"{BASE_URL}/api/auth/register", json={"username": uname, "password": pwd, "email": f"{uname}@example.com"}, timeout=10)
    r = requests.post(f"{BASE_URL}/api/auth/login", json={"username": uname, "password": pwd}, timeout=10)
    token = r.json()["token"]
    headers = {"Authorization": f"Bearer {token}"}
    prods = requests.get(f"{BASE_URL}/api/products", timeout=10).json()
    pid = prods[0]["id"]
    requests.post(f"{BASE_URL}/api/events/behavior", json={"eventType": "PRODUCT_VIEWED", "productId": pid, "metadata": {"bench": "A"}}, headers=headers, timeout=10)
    return headers, pid


def measure_cold_vs_warm(headers, pid, trials=3, warm_reqs=50):
    endpoints = [
        ("GET /api/products", f"{BASE_URL}/api/products", {}),
        ("GET /api/product/{id}", f"{BASE_URL}/api/product/{pid}", {}),
        ("GET /api/preferences/me", f"{BASE_URL}/api/preferences/me", headers),
        ("GET /api/products/trending", f"{BASE_URL}/api/products/trending", headers),
    ]
    data = {name: {"cold_ms": [], "warm_ms": [], "cold_db_scans": [], "warm_db_scans": []} for name, _, _ in endpoints}

    for _ in range(trials):
        for name, url, hdrs in endpoints:
            flush_redis_db1()
            time.sleep(0.2)
            pg_before = psql_stats()
            t0 = time.perf_counter()
            resp = requests.get(url, headers=hdrs, timeout=10)
            cold_ms = (time.perf_counter() - t0) * 1000.0
            assert resp.status_code == 200, f"{name} failed: {resp.status_code}"
            time.sleep(0.05)
            pg_after = psql_stats()
            data[name]["cold_ms"].append(cold_ms)
            data[name]["cold_db_scans"].append(pg_after["total_table_scans"] - pg_before["total_table_scans"])

            # Warm requests
            pg_w_before = psql_stats()
            w_lat = []
            for _ in range(warm_reqs):
                tw = time.perf_counter()
                rw = requests.get(url, headers=hdrs, timeout=10)
                w_lat.append((time.perf_counter() - tw) * 1000.0)
                assert rw.status_code == 200
            time.sleep(0.05)
            pg_w_after = psql_stats()
            data[name]["warm_ms"].append(statistics.mean(w_lat))
            data[name]["warm_db_scans"].append(pg_w_after["total_table_scans"] - pg_w_before["total_table_scans"])

    summary = {}
    for name, d in data.items():
        cold_avg = statistics.mean(d["cold_ms"])
        warm_avg = statistics.mean(d["warm_ms"])
        reduction = ((cold_avg - warm_avg) / cold_avg) * 100.0 if cold_avg > 0 else 0.0
        summary[name] = {
            "cold_avg_ms": round(cold_avg, 3),
            "cold_trials_ms": [round(x, 3) for x in d["cold_ms"]],
            "warm_avg_ms": round(warm_avg, 3),
            "warm_trials_ms": [round(x, 3) for x in d["warm_ms"]],
            "reduction_pct": round(reduction, 2),
            "cold_db_scans_per_req": round(statistics.mean(d["cold_db_scans"]), 2),
            "warm_db_scans_per_50reqs": round(statistics.mean(d["warm_db_scans"]), 2),
        }
    return summary


def run_k6_suite(mode_label, vus=10, duration="15s", runs=3, check_redis=True):
    # Warm-up
    warmup_out = RESULTS_DIR / f"k6_{mode_label}_warmup.json"
    run_cmd([
        "k6", "run",
        "-e", f"BASE_URL={BASE_URL}",
        "-e", f"OUT_FILE={warmup_out.as_posix()}",
        "-e", f"VUS={vus}",
        "-e", "DURATION=5s",
        "benchmarks/k6_redis_bench.js"
    ])

    run_records = []
    for i in range(1, runs + 1):
        out_file = RESULTS_DIR / f"k6_{mode_label}_run{i}.json"
        pg_before = psql_stats()
        red_before = redis_stats() if check_redis else None

        res = run_cmd([
            "k6", "run",
            "-e", f"BASE_URL={BASE_URL}",
            "-e", f"OUT_FILE={out_file.as_posix()}",
            "-e", f"VUS={vus}",
            "-e", f"DURATION={duration}",
            "benchmarks/k6_redis_bench.js"
        ])
        time.sleep(0.1)
        pg_after = psql_stats()
        red_after = redis_stats() if check_redis else None

        k6_data = json.loads(out_file.read_text(encoding="utf-8"))
        metrics = k6_data["metrics"]

        rec = {
            "run": i,
            "http_reqs": metrics["http_reqs"]["values"]["count"],
            "rps": round(metrics["http_reqs"]["values"]["rate"], 2),
            "http_req_failed_rate": round(metrics["http_req_failed"]["values"]["rate"], 5),
            "overall_duration_ms": {
                k: round(metrics["http_req_duration"]["values"][k], 3)
                for k in ("avg", "med", "p(95)", "p(99)")
            },
            "endpoints": {},
            "pg_delta": {
                "seq_scan": pg_after["seq_scan"] - pg_before["seq_scan"],
                "idx_scan": pg_after["idx_scan"] - pg_before["idx_scan"],
                "total_table_scans": pg_after["total_table_scans"] - pg_before["total_table_scans"],
                "xact_commit": pg_after["xact_commit"] - pg_before["xact_commit"],
                "tup_fetched": pg_after["tup_fetched"] - pg_before["tup_fetched"],
            },
        }
        for ep in ("ep_products_listing_ms", "ep_product_detail_ms", "ep_customer_profile_ms", "ep_products_trending_ms"):
            rec["endpoints"][ep] = {
                k: round(metrics[ep]["values"][k], 3)
                for k in ("avg", "med", "p(95)", "p(99)")
            }
            rec["endpoints"][ep]["count"] = metrics[ep]["values"].get("count", 0)

        if red_before and red_after:
            hits = red_after["hits"] - red_before["hits"]
            misses = red_after["misses"] - red_before["misses"]
            total = hits + misses
            rec["redis_delta"] = {
                "hits": hits,
                "misses": misses,
                "hit_rate_pct": round((hits / total) * 100.0, 2) if total > 0 else 0.0,
            }
        run_records.append(rec)
    return run_records


if __name__ == "__main__":
    import sys
    mode = sys.argv[1]  # "with_redis" or "without_redis"
    if mode == "with_redis":
        headers, pid = auth_headers()
        cold_warm = measure_cold_vs_warm(headers, pid, trials=3, warm_reqs=50)
        k6_runs = run_k6_suite("with_redis", vus=10, duration="15s", runs=3, check_redis=True)
        out = {"mode": mode, "cold_vs_warm": cold_warm, "k6_runs": k6_runs}
        (RESULTS_DIR / "with_redis_summary.json").write_text(json.dumps(out, indent=2), encoding="utf-8")
        print(json.dumps(out, indent=2))
    elif mode == "without_redis":
        k6_runs = run_k6_suite("without_redis", vus=10, duration="15s", runs=3, check_redis=False)
        out = {"mode": mode, "k6_runs": k6_runs}
        (RESULTS_DIR / "without_redis_summary.json").write_text(json.dumps(out, indent=2), encoding="utf-8")
        print(json.dumps(out, indent=2))
