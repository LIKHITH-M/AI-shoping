#!/usr/bin/env python3
"""
Benchmark H: Overall API Load Testing with Grafana k6 (1, 10, 25, 50, 100 VUs)
- Runs warmup + 3 repetitions per VU tier on benchmarks/k6_api_load.js
- Also executes existing root k6-script.js (isolated against ecom_bench)
- Captures Actuator JVM/CPU metrics and Docker container stats
"""
import json
import subprocess
import time
from pathlib import Path
import requests

BASE_URL = "http://localhost:8081"
RESULTS_DIR = Path("benchmarks/results/bench_h")
RESULTS_DIR.mkdir(parents=True, exist_ok=True)


def run_cmd(cmd, check=True):
    return subprocess.run(cmd, capture_output=True, text=True, check=check)


def sample_actuator_metrics():
    metrics = {}
    for name in ("process.cpu.usage", "system.cpu.usage", "jvm.memory.used", "jvm.memory.max", "hikaricp.connections.active"):
        try:
            r = requests.get(f"{BASE_URL}/actuator/metrics/{name}", timeout=3)
            if r.status_code == 200:
                val = r.json()["measurements"][0]["value"]
                metrics[name] = round(val, 4)
        except Exception:
            pass
    return metrics


def sample_docker_stats():
    res = run_cmd([
        "docker", "stats", "--no-stream",
        "--format", "{{.Name}}|{{.CPUPerc}}|{{.MemUsage}}|{{.MemPerc}}"
    ], check=False)
    stats = {}
    for line in res.stdout.splitlines():
        parts = line.strip().split("|")
        if len(parts) == 4:
            stats[parts[0]] = {"cpu": parts[1], "mem_usage": parts[2], "mem_pct": parts[3]}
    return stats


def ensure_high_stock_for_load():
    # Snapshot all products' stock inside isolated ecom_bench and set high stock across all rows
    # so neither PostgreSQL heap order nor k6-script's dynamic products[0] selection ever hits stockout.
    rows = run_cmd([
        "docker", "exec", "ecom-postgres", "psql", "-U", "ecom_user", "-d", "ecom_bench", "-t", "-A", "-c",
        "SELECT id, stock_quantity, available FROM product ORDER BY id;"
    ]).stdout.strip().splitlines()
    snapshot = []
    for line in rows:
        if not line.strip():
            continue
        pid_s, stock_s, avail_s = line.split("|")
        snapshot.append((int(pid_s), int(stock_s), avail_s == "t"))
    top_up_stock()
    return snapshot


def top_up_stock():
    run_cmd([
        "docker", "exec", "ecom-postgres", "psql", "-U", "ecom_user", "-d", "ecom_bench", "-c",
        "UPDATE product SET stock_quantity = 100000, available = true;"
    ])
    run_cmd(["docker", "exec", "ecom-redis", "redis-cli", "-n", "1", "FLUSHDB"])


def restore_stock_after_load(snapshot):
    stmts = []
    for pid, stock_quantity, available in snapshot:
        avail_sql = "true" if available else "false"
        stmts.append(f"UPDATE product SET stock_quantity = {int(stock_quantity)}, available = {avail_sql} WHERE id = {int(pid)};")
    if stmts:
        run_cmd([
            "docker", "exec", "ecom-postgres", "psql", "-U", "ecom_user", "-d", "ecom_bench", "-c",
            " ".join(stmts)
        ])
    # Evict Redis cache so subsequent runs see restored DB state
    run_cmd(["docker", "exec", "ecom-redis", "redis-cli", "-n", "1", "FLUSHDB"])


def main():
    snapshot = ensure_high_stock_for_load()
    vu_levels = [1, 10, 25, 50, 100]
    summary = {"vu_tiers": {}, "existing_k6_script": {}}

    try:
        # Warm-up (10 VUs for 5s)
        warmup_out = RESULTS_DIR / "warmup.json"
        run_cmd([
            "k6", "run",
            "-e", f"BASE_URL={BASE_URL}",
            "-e", f"OUT_FILE={warmup_out.as_posix()}",
            "-e", "VUS=10",
            "-e", "DURATION=5s",
            "benchmarks/k6_api_load.js"
        ])

        for vus in vu_levels:
            runs = []
            for run_idx in range(1, 4):
                out_file = RESULTS_DIR / f"load_vus{vus}_run{run_idx}.json"
                top_up_stock()
                # Pre-warm listing/detail cache with 1 request
                requests.get(f"{BASE_URL}/api/products", timeout=5)

                run_cmd([
                    "k6", "run",
                    "-e", f"BASE_URL={BASE_URL}",
                    "-e", f"OUT_FILE={out_file.as_posix()}",
                    "-e", f"VUS={vus}",
                    "-e", "DURATION=15s",
                    "benchmarks/k6_api_load.js"
                ])
                act = sample_actuator_metrics()
                dstats = sample_docker_stats()
                k6_json = json.loads(out_file.read_text(encoding="utf-8"))
                m = k6_json["metrics"]
                runs.append({
                    "run": run_idx,
                    "http_reqs": m["http_reqs"]["values"]["count"],
                    "rps": round(m["http_reqs"]["values"]["rate"], 2),
                    "error_rate": round(m["http_req_failed"]["values"]["rate"], 5),
                    "avg_ms": round(m["http_req_duration"]["values"]["avg"], 3),
                    "med_ms": round(m["http_req_duration"]["values"]["med"], 3),
                    "p95_ms": round(m["http_req_duration"]["values"]["p(95)"], 3),
                    "p99_ms": round(m["http_req_duration"]["values"]["p(99)"], 3),
                    "actuator": act,
                    "docker_stats": dstats,
                })
            summary["vu_tiers"][str(vus)] = runs

        # Also run existing root k6-script.js at 10 VUs and 50 VUs with summary export
        for vus in (10, 50):
            top_up_stock()
            raw_out = RESULTS_DIR / f"root_k6_vus{vus}.json"
            res = run_cmd([
                "k6", "run",
                "--vus", str(vus),
                "--duration", "15s",
                "--summary-export", raw_out.as_posix(),
                "k6-script.js"
            ], check=False)
            k6_root = json.loads(raw_out.read_text(encoding="utf-8")) if raw_out.exists() else {}
            summary["existing_k6_script"][f"vus_{vus}"] = {
                "exit_code": res.returncode,
                "metrics": k6_root.get("metrics", {}),
            }

        (RESULTS_DIR / "bench_h_summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
        print("Benchmark H complete.")
    finally:
        restore_stock_after_load(snapshot)


if __name__ == "__main__":
    main()
