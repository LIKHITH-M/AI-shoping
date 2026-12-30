#!/usr/bin/env python3
"""
High-Cardinality Redis Caching Benchmark (500 Users x 1,000 Products)
=====================================================================
Tests realistic mixed cache-hit / cache-miss workloads in total isolation
against ecom_bench (PostgreSQL), ecom_bench_catalog (MongoDB), and Redis DB 1.

Workloads:
1. 80/20 Mixed + Write Invalidations (3x 15s @ 10 VUs, FLUSHDB before Run 1)
   - Exercises product_detail, product, user_auth, customer_profile, products, trending
   - 75% traffic to 15% hot keys; 25% traffic to 85% long-tail keys + behavior writes
2. Uniform Random Cold-Stress (1x 15s @ 10 VUs, FLUSHDB before run)
   - Pure uniform random across all 1,000 products and 500 users
"""
import json
import os
import statistics
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

import psycopg2
import pymongo
import redis
import requests

ROOT_DIR = Path(__file__).resolve().parent.parent
RESULTS_DIR = ROOT_DIR / "benchmarks" / "results" / "bench_a_hc"
RESULTS_DIR.mkdir(parents=True, exist_ok=True)
WORKLOAD_FILE = RESULTS_DIR / "hc_workload.json"
BACKEND_JAR = ROOT_DIR / "backend" / "target" / "ecom-proj-0.0.1-SNAPSHOT.jar"
BASE_URL = "http://localhost:8081"

PG_DSN = dict(host="localhost", port=5433, dbname="ecom_bench", user="ecom_user", password="ecom_dev_pass")
MONGO_URI = "mongodb://ecom_mongo:ecom_mongo_pass@localhost:27018/ecom_bench_catalog?authSource=admin"
REDIS_CFG = dict(host="localhost", port=6380, db=1, decode_responses=True)

NUM_PRODUCTS = 1000
NUM_USERS = 500
TEST_PASSWORD = "Password123!"


def load_dotenv() -> dict:
    env = os.environ.copy()
    env_file = ROOT_DIR / ".env"
    if env_file.exists():
        for raw in env_file.read_text(encoding="utf-8").splitlines():
            line = raw.strip()
            if line and not line.startswith("#") and "=" in line:
                k, v = line.split("=", 1)
                env[k.strip()] = v.strip()
    return env


def ensure_bench_postgres_db():
    conn = psycopg2.connect(host="localhost", port=5433, dbname="ecom_proj", user="ecom_user", password="ecom_dev_pass")
    conn.autocommit = True
    cur = conn.cursor()
    cur.execute("SELECT 1 FROM pg_database WHERE datname = 'ecom_bench'")
    if not cur.fetchone():
        cur.execute("CREATE DATABASE ecom_bench")
    cur.close()
    conn.close()

    bconn = psycopg2.connect(**PG_DSN)
    bconn.autocommit = True
    bcur = bconn.cursor()
    bcur.execute("CREATE EXTENSION IF NOT EXISTS vector")
    bcur.close()
    bconn.close()


def start_backend(cache_type: str) -> subprocess.Popen:
    env = load_dotenv()
    env.update({
        "SPRING_PROFILES_ACTIVE": "dev",
        "SERVER_PORT": "8081",
        "SPRING_DATASOURCE_URL": "jdbc:postgresql://localhost:5433/ecom_bench",
        "SPRING_DATASOURCE_USERNAME": "ecom_user",
        "SPRING_DATASOURCE_PASSWORD": "ecom_dev_pass",
        "MONGO_DB": "ecom_bench_catalog",
        "MONGODB_URI": MONGO_URI,
        "SEAWEEDFS_BUCKET": "ecom-bench-media",
        "CACHE_TYPE": cache_type,
        "REDIS_HOST": "localhost",
        "REDIS_PORT": "6380",
        "SPRING_DATA_REDIS_DATABASE": "1",
        "KAFKA_ENABLED": "false",
        "SPRING_TASK_SCHEDULING_ENABLED": "false",
        "AI_SHOPPING_ENABLED": "false",
        "CATALOG_SEED_ENABLED": "true",
        "MANUAL_CHECKOUT_ENABLED": "true",
    })
    if cache_type == "none":
        env["SPRING_AI_AUTOCONFIG_EXCLUDE"] = (
            "org.springframework.ai.model.google.genai.autoconfigure.embedding.GoogleGenAiEmbeddingConnectionAutoConfiguration,"
            "org.springframework.ai.model.google.genai.autoconfigure.embedding.GoogleGenAiTextEmbeddingAutoConfiguration,"
            "org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration,"
            "org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration,"
            "org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration,"
            "org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration,"
            "org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration,"
            "org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration,"
            "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
            "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration"
        )
    log_path = RESULTS_DIR / f"backend_{cache_type}.log"
    log_fh = open(log_path, "w", encoding="utf-8")
    proc = subprocess.Popen(
        ["java", "-Xmx1024m", "-jar", str(BACKEND_JAR)],
        cwd=str(ROOT_DIR),
        env=env,
        stdout=log_fh,
        stderr=subprocess.STDOUT,
    )
    proc._log_fh = log_fh  # keep handle open cleanly

    deadline = time.time() + 90
    while time.time() < deadline:
        if proc.poll() is not None:
            raise RuntimeError(f"Backend ({cache_type}) exited early with code {proc.returncode}. Check {log_path}")
        try:
            r = requests.get(f"{BASE_URL}/api/products", timeout=2)
            if r.status_code == 200:
                print(f"[backend] Ready with CACHE_TYPE={cache_type}")
                return proc
        except Exception:
            pass
        time.sleep(1.0)
    stop_backend(proc)
    raise TimeoutError(f"Backend ({cache_type}) timed out starting. Check {log_path}")


def stop_backend(proc: subprocess.Popen):
    if proc is None:
        return
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=15)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=5)
    if hasattr(proc, "_log_fh") and proc._log_fh:
        proc._log_fh.close()


def cleanup_hc_data():
    conn = psycopg2.connect(**PG_DSN)
    conn.autocommit = True
    cur = conn.cursor()
    cur.execute("DELETE FROM customer_preference_profiles WHERE username LIKE 'hc_user_%' OR username = 'hc_seed_anchor'")
    cur.execute("DELETE FROM users WHERE username LIKE 'hc_user_%' OR username = 'hc_seed_anchor'")
    cur.execute("DELETE FROM product WHERE name LIKE 'HC-Prod-%'")
    cur.close()
    conn.close()

    mclient = pymongo.MongoClient(MONGO_URI)
    mdb = mclient["ecom_bench_catalog"]
    mdb["product_catalog"].delete_many({"name": {"$regex": "^HC-Prod-"}})
    mclient.close()

    r = redis.Redis(**REDIS_CFG)
    r.flushdb()


def seed_high_cardinality_data():
    cleanup_hc_data()

    # 1. Obtain genuine BCrypt(12) hash via 1 real registration call
    anchor = "hc_seed_anchor"
    reg = requests.post(
        f"{BASE_URL}/api/auth/register",
        json={"username": anchor, "password": TEST_PASSWORD, "email": f"{anchor}@bench.local"},
        timeout=15,
    )
    if reg.status_code not in (200, 201):
        raise RuntimeError(f"Anchor registration failed: {reg.status_code} {reg.text}")

    conn = psycopg2.connect(**PG_DSN)
    conn.autocommit = True
    cur = conn.cursor()
    cur.execute("SELECT password FROM users WHERE username = %s", (anchor,))
    bcrypt_hash = cur.fetchone()[0]

    # 2. Bulk insert 500 users + 500 customer preference profiles
    categories = ["Laptops", "Smartphones", "Audio", "Wearables", "Accessories"]
    brands = ["ApexTech", "NovaGear", "PulseAudio", "AeroBook", "Vertex"]

    user_rows = [
        (f"hc_user_{i:04d}", bcrypt_hash, f"hc_user_{i:04d}@bench.local", "USER")
        for i in range(1, NUM_USERS + 1)
    ]
    cur.executemany(
        "INSERT INTO users (username, password, email, role) VALUES (%s, %s, %s, %s)",
        user_rows,
    )

    prof_rows = []
    for i in range(1, NUM_USERS + 1):
        cat = categories[i % len(categories)]
        br = brands[i % len(brands)]
        prof_rows.append((
            f"hc_user_{i:04d}",
            f"pseudo_hc_{i:04d}",
            json.dumps({cat: 5.0 + (i % 10)}),
            json.dumps({br: 3.0 + (i % 5)}),
            round(15000 + (i % 20) * 1500.0, 2),
            5000.0,
            85000.0,
            json.dumps([{"productName": f"HC-Prod-{(i % 100) + 1:04d}", "category": cat}]),
            "{}",
            i % 4,
            True,
        ))
    cur.executemany(
        """
        INSERT INTO customer_preference_profiles
        (username, pseudonymous_id, preferred_categories_json, preferred_brands_json,
         avg_spend, min_spend, max_spend, recent_interests_json, spec_preferences_json,
         order_count, personalization_enabled, updated_at)
        VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, NOW())
        """,
        prof_rows,
    )

    # 3. Bulk insert 1,000 products into PostgreSQL and matching MongoDB catalog docs
    product_ids = []
    mongo_docs = []
    for i in range(1, NUM_PRODUCTS + 1):
        cat = categories[i % len(categories)]
        br = brands[i % len(brands)]
        name = f"HC-Prod-{i:04d}"
        desc = f"High-cardinality benchmark {cat} item {i} engineered by {br} for throughput and cache miss testing."
        price = round(999.0 + (i % 200) * 450.0, 2)
        cur.execute(
            """
            INSERT INTO product
            (name, description, brand, price, category, release_date, available, stock_quantity, version)
            VALUES (%s, %s, %s, %s, %s, NOW(), true, 500, 0)
            RETURNING id
            """,
            (name, desc, br, price, cat),
        )
        pid = cur.fetchone()[0]
        product_ids.append(pid)
        mongo_docs.append({
            "productId": pid,
            "name": name,
            "brand": br,
            "category": cat,
            "description": desc,
            "attributes": {"sku": f"HC-{i:04d}", "tier": "hot" if i <= 150 else "longtail", "warrantyMonths": 12 + (i % 3) * 12},
            "metadata": {"source": "hc_benchmark"},
            "media": [],
            "schemaVersion": 1,
            "catalogVersion": 1,
        })

    cur.close()
    conn.close()

    mclient = pymongo.MongoClient(MONGO_URI)
    mdb = mclient["ecom_bench_catalog"]
    mdb["product_catalog"].insert_many(mongo_docs)
    mclient.close()

    # 4. Login all 500 users in parallel to get genuine server-signed JWTs
    print(f"[seed] Obtaining {NUM_USERS} JWT tokens...")
    tokens = [None] * NUM_USERS

    def do_login(idx: int):
        uname = f"hc_user_{idx + 1:04d}"
        resp = requests.post(
            f"{BASE_URL}/api/auth/login",
            json={"username": uname, "password": TEST_PASSWORD},
            timeout=20,
        )
        if resp.status_code != 200:
            raise RuntimeError(f"Login failed for {uname}: {resp.status_code} {resp.text}")
        return idx, resp.json()["token"]

    with ThreadPoolExecutor(max_workers=12) as pool:
        futs = [pool.submit(do_login, idx) for idx in range(NUM_USERS)]
        for fut in as_completed(futs):
            idx, tok = fut.result()
            tokens[idx] = tok

    WORKLOAD_FILE.write_text(
        json.dumps({"productIds": product_ids, "tokens": tokens}),
        encoding="utf-8",
    )
    print(f"[seed] Seeded {len(product_ids)} products and {len(tokens)} users -> {WORKLOAD_FILE}")


def psql_stats() -> dict:
    conn = psycopg2.connect(**PG_DSN)
    cur = conn.cursor()
    cur.execute("SELECT coalesce(sum(seq_scan),0), coalesce(sum(idx_scan),0) FROM pg_stat_user_tables")
    seq, idx = [int(x) for x in cur.fetchone()]
    cur.execute(
        "SELECT xact_commit, tup_fetched, blks_read, blks_hit FROM pg_stat_database WHERE datname = 'ecom_bench'"
    )
    xact, fetched, blks_read, blks_hit = [int(x) for x in cur.fetchone()]
    cur.close()
    conn.close()
    return {
        "seq_scan": seq,
        "idx_scan": idx,
        "total_table_scans": seq + idx,
        "xact_commit": xact,
        "tup_fetched": fetched,
        "blks_read": blks_read,
        "blks_hit": blks_hit,
    }


def redis_stats(r: redis.Redis) -> dict:
    st = r.info("stats")
    mem = r.info("memory")
    return {
        "hits": int(st.get("keyspace_hits", 0)),
        "misses": int(st.get("keyspace_misses", 0)),
        "evicted_keys": int(st.get("evicted_keys", 0)),
        "used_memory_bytes": int(mem.get("used_memory", 0)),
        "used_memory_human": mem.get("used_memory_human", ""),
        "db1_keys": int(r.dbsize()),
    }


def run_k6(out_file: Path, vus: int, duration: str, dist_mode: str):
    cmd = [
        "k6", "run",
        "-e", f"BASE_URL={BASE_URL}",
        "-e", f"OUT_FILE={out_file.as_posix()}",
        "-e", "WORKLOAD_FILE=results/bench_a_hc/hc_workload.json",
        "-e", f"VUS={vus}",
        "-e", f"DURATION={duration}",
        "-e", f"DIST_MODE={dist_mode}",
        str(ROOT_DIR / "benchmarks" / "k6_redis_high_card.js"),
    ]
    res = subprocess.run(cmd, cwd=str(ROOT_DIR), capture_output=True, text=True)
    if res.returncode != 0:
        raise RuntimeError(f"k6 failed ({res.returncode}):\n{res.stdout}\n{res.stderr}")


def parse_k6_record(run_idx: int, out_file: Path, pg_before: dict, pg_after: dict, red_before=None, red_after=None) -> dict:
    k6_data = json.loads(out_file.read_text(encoding="utf-8"))
    metrics = k6_data["metrics"]

    rec = {
        "run": run_idx,
        "http_reqs": metrics["http_reqs"]["values"]["count"],
        "rps": round(metrics["http_reqs"]["values"]["rate"], 2),
        "http_req_failed_rate": round(metrics["http_req_failed"]["values"]["rate"], 5),
        "overall_duration_ms": {
            k: round(metrics["http_req_duration"]["values"][k], 3)
            for k in ("avg", "med", "p(95)", "p(99)")
        },
        "endpoints": {},
        "pg_delta": {
            k: pg_after[k] - pg_before[k]
            for k in ("seq_scan", "idx_scan", "total_table_scans", "xact_commit", "tup_fetched")
        },
    }
    for ep in (
        "ep_product_detail_ms",
        "ep_customer_profile_ms",
        "ep_products_listing_ms",
        "ep_products_trending_ms",
        "ep_behavior_write_ms",
    ):
        if ep in metrics and "values" in metrics[ep]:
            rec["endpoints"][ep] = {
                k: round(metrics[ep]["values"][k], 3)
                for k in ("avg", "med", "p(95)", "p(99)")
            }

    if red_before is not None and red_after is not None:
        hits = red_after["hits"] - red_before["hits"]
        misses = red_after["misses"] - red_before["misses"]
        evictions = red_after["evicted_keys"] - red_before["evicted_keys"]
        total = hits + misses
        rec["redis_delta"] = {
            "hits": hits,
            "misses": misses,
            "hit_rate_pct": round((hits / total) * 100.0, 2) if total > 0 else 0.0,
            "evicted_keys_delta": evictions,
            "used_memory_human_end": red_after["used_memory_human"],
            "db1_keys_end": red_after["db1_keys"],
        }
    return rec


def execute_suite(mode_label: str, dist_mode: str, check_redis: bool, runs: int = 3, vus: int = 10, duration: str = "10s") -> list:
    r_client = redis.Redis(**REDIS_CFG)

    # JVM JIT warm-up (flush DB1 immediately AFTER JVM warm-up so Redis starts genuinely cold)
    warmup_out = RESULTS_DIR / f"k6_{mode_label}_{dist_mode}_warmup.json"
    run_k6(warmup_out, vus=vus, duration="5s", dist_mode=dist_mode)
    r_client.flushdb()
    time.sleep(0.2)

    records = []
    for i in range(1, runs + 1):
        # Flush Redis DB 1 before each trial so each run starts cold across 1,000 products x 500 users
        r_client.flushdb()
        time.sleep(0.1)

        out_file = RESULTS_DIR / f"k6_{mode_label}_{dist_mode}_run{i}.json"
        pg_before = psql_stats()
        red_before = redis_stats(r_client)

        run_k6(out_file, vus=vus, duration=duration, dist_mode=dist_mode)
        time.sleep(0.25)

        pg_after = psql_stats()
        red_after = redis_stats(r_client)
        records.append(parse_k6_record(i, out_file, pg_before, pg_after, red_before, red_after))
    return records


def summarize_runs(runs: list) -> dict:
    out = {
        "avg_rps": round(statistics.mean(r["rps"] for r in runs), 2),
        "avg_latency_ms": round(statistics.mean(r["overall_duration_ms"]["avg"] for r in runs), 3),
        "med_latency_ms": round(statistics.mean(r["overall_duration_ms"]["med"] for r in runs), 3),
        "p95_latency_ms": round(statistics.mean(r["overall_duration_ms"]["p(95)"] for r in runs), 3),
        "p99_latency_ms": round(statistics.mean(r["overall_duration_ms"]["p(99)"] for r in runs), 3),
        "avg_pg_table_scans_per_run": round(statistics.mean(r["pg_delta"]["total_table_scans"] for r in runs), 1),
        "avg_error_rate": round(statistics.mean(r["http_req_failed_rate"] for r in runs), 5),
        "endpoints_avg_ms": {},
    }
    ep_keys = runs[0]["endpoints"].keys()
    for ep in ep_keys:
        vals = [r["endpoints"][ep]["avg"] for r in runs if ep in r["endpoints"]]
        if vals:
            out["endpoints_avg_ms"][ep] = round(statistics.mean(vals), 3)
    if "redis_delta" in runs[0]:
        out["avg_hit_rate_pct"] = round(statistics.mean(r["redis_delta"]["hit_rate_pct"] for r in runs), 2)
        out["total_hits"] = sum(r["redis_delta"]["hits"] for r in runs)
        out["total_misses"] = sum(r["redis_delta"]["misses"] for r in runs)
        out["max_db1_keys"] = max(r["redis_delta"]["db1_keys_end"] for r in runs)
        out["end_used_memory_human"] = runs[-1]["redis_delta"]["used_memory_human_end"]
        out["total_evictions"] = sum(r["redis_delta"]["evicted_keys_delta"] for r in runs)
    return out


def compute_comparison(off_sum: dict, on_sum: dict) -> dict:
    lat_drop = ((off_sum["avg_latency_ms"] - on_sum["avg_latency_ms"]) / off_sum["avg_latency_ms"]) * 100.0
    p95_drop = ((off_sum["p95_latency_ms"] - on_sum["p95_latency_ms"]) / off_sum["p95_latency_ms"]) * 100.0
    rps_gain = ((on_sum["avg_rps"] - off_sum["avg_rps"]) / off_sum["avg_rps"]) * 100.0
    scan_drop = ((off_sum["avg_pg_table_scans_per_run"] - on_sum["avg_pg_table_scans_per_run"]) / max(1.0, off_sum["avg_pg_table_scans_per_run"])) * 100.0
    ep_drops = {}
    for ep, off_v in off_sum["endpoints_avg_ms"].items():
        if ep in on_sum["endpoints_avg_ms"] and off_v > 0:
            on_v = on_sum["endpoints_avg_ms"][ep]
            ep_drops[ep] = {
                "without_redis_ms": off_v,
                "with_redis_ms": on_v,
                "reduction_pct": round(((off_v - on_v) / off_v) * 100.0, 2),
            }
    return {
        "avg_latency_reduction_pct": round(lat_drop, 2),
        "p95_latency_reduction_pct": round(p95_drop, 2),
        "rps_increase_pct": round(rps_gain, 2),
        "pg_table_scans_reduction_pct": round(scan_drop, 2),
        "per_endpoint": ep_drops,
    }


def main():
    ensure_bench_postgres_db()

    # Phase 1: Baseline (CACHE_TYPE=none)
    proc = start_backend("none")
    try:
        seed_high_cardinality_data()
        print("[bench] Running WITHOUT Redis: 80/20 mixed + writes (3x 10s @ 10 VUs)...")
        off_mixed = execute_suite("without_redis", "mixed", check_redis=False, runs=3, vus=10, duration="10s")
        print("[bench] Running WITHOUT Redis: uniform cold stress (1x 10s @ 10 VUs)...")
        off_uniform = execute_suite("without_redis", "uniform", check_redis=False, runs=1, vus=10, duration="10s")
    finally:
        stop_backend(proc)

    # Phase 2: Optimized (CACHE_TYPE=redis)
    proc = start_backend("redis")
    try:
        print("[bench] Running WITH Redis: 80/20 mixed + writes (3x 10s @ 10 VUs)...")
        on_mixed = execute_suite("with_redis", "mixed", check_redis=True, runs=3, vus=10, duration="10s")
        print("[bench] Running WITH Redis: uniform cold stress (1x 10s @ 10 VUs)...")
        on_uniform = execute_suite("with_redis", "uniform", check_redis=True, runs=1, vus=10, duration="10s")
    finally:
        stop_backend(proc)
        cleanup_hc_data()

    off_mixed_sum = summarize_runs(off_mixed)
    on_mixed_sum = summarize_runs(on_mixed)
    off_uni_sum = summarize_runs(off_uniform)
    on_uni_sum = summarize_runs(on_uniform)

    report = {
        "dataset": {"products": NUM_PRODUCTS, "users": NUM_USERS, "vus": 10},
        "mixed_80_20_with_writes": {
            "without_redis": {"summary": off_mixed_sum, "runs": off_mixed},
            "with_redis": {"summary": on_mixed_sum, "runs": on_mixed},
            "comparison": compute_comparison(off_mixed_sum, on_mixed_sum),
        },
        "uniform_cold_stress": {
            "without_redis": {"summary": off_uni_sum, "runs": off_uniform},
            "with_redis": {"summary": on_uni_sum, "runs": on_uniform},
            "comparison": compute_comparison(off_uni_sum, on_uni_sum),
        },
    }
    summary_path = RESULTS_DIR / "high_cardinality_summary.json"
    summary_path.write_text(json.dumps(report, indent=2), encoding="utf-8")
    print("\n=== HIGH-CARDINALITY REDIS SUMMARY ===")
    print(json.dumps({
        "mixed_80_20": {
            "without_redis": off_mixed_sum,
            "with_redis": on_mixed_sum,
            "comparison": report["mixed_80_20_with_writes"]["comparison"],
        },
        "uniform_cold_stress": {
            "without_redis": off_uni_sum,
            "with_redis": on_uni_sum,
            "comparison": report["uniform_cold_stress"]["comparison"],
        },
    }, indent=2))
    print(f"\nSaved full results to {summary_path}")


if __name__ == "__main__":
    main()
