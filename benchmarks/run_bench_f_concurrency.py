#!/usr/bin/env python3
"""
Benchmark F: Inventory Concurrency & Checkout Consistency
Tests live Spring Boot + PostgreSQL (ecom_bench) under simultaneous purchase bursts:
1. 25 concurrent buyers for stock=5 (3 trials) -> expected 5 success, 20 rejected, 0 oversell
2. 50 concurrent buyers for stock=5 (3 trials) -> expected 5 success, 45 rejected, 0 oversell
3. Duplicate orderId / paymentId replay under concurrency -> expected 1 order created, 0 duplicate charges/stock decrements
"""
import concurrent.futures
import json
import math
import statistics
import subprocess
import threading
import time
from pathlib import Path
import psycopg2
import requests

BASE_URL = "http://localhost:8081"
RESULTS_DIR = Path("benchmarks/results/bench_f")
RESULTS_DIR.mkdir(parents=True, exist_ok=True)


def get_pg():
    return psycopg2.connect(host="localhost", port=5433, dbname="ecom_bench", user="ecom_user", password="ecom_dev_pass")


def percentile(vals, p):
    if not vals:
        return 0.0
    s = sorted(vals)
    idx = max(0, min(len(s) - 1, int(math.ceil((p / 100.0) * len(s))) - 1))
    return s[idx]


def register_and_login(prefix, count):
    tokens = []
    for i in range(count):
        uname = f"{prefix}_{i}_{int(time.time()*1000)}"
        pwd = "Password123!"
        email = f"{uname}@example.com"
        requests.post(f"{BASE_URL}/api/auth/register", json={"username": uname, "password": pwd, "email": email}, timeout=10)
        r = requests.post(f"{BASE_URL}/api/auth/login", json={"username": uname, "password": pwd}, timeout=10)
        tokens.append((uname, email, r.json()["token"]))
    return tokens


def run_burst(conn, product_id, stock_qty, users):
    cur = conn.cursor()
    cur.execute("UPDATE product SET stock_quantity = %s, available = true WHERE id = %s", (stock_qty, product_id))
    conn.commit()
    subprocess.run(["docker", "exec", "ecom-redis", "redis-cli", "-n", "1", "FLUSHDB"], check=False, capture_output=True)

    n = len(users)
    barrier = threading.Barrier(n)
    run_tag = f"CONC_{int(time.time()*1000)}"

    cur.execute("SELECT count(*) FROM orders")
    orders_before = cur.fetchone()[0]

    def worker(idx):
        uname, email, tok = users[idx]
        payload = {
            "orderId": f"ORD-{run_tag}-{idx}",
            "paymentId": f"PAY_MANUAL_{run_tag}_{idx}",
            "email": email,
            "items": [{"productId": product_id, "quantity": 1}],
        }
        barrier.wait()
        t0 = time.perf_counter()
        resp = requests.post(
            f"{BASE_URL}/api/orders/checkout",
            json=payload,
            headers={"Authorization": f"Bearer {tok}"},
            timeout=30,
        )
        ms = (time.perf_counter() - t0) * 1000.0
        return resp.status_code, ms

    with concurrent.futures.ThreadPoolExecutor(max_workers=n) as pool:
        results = list(pool.map(worker, range(n)))

    cur.execute("SELECT stock_quantity, available FROM product WHERE id = %s", (product_id,))
    final_stock, final_avail = cur.fetchone()
    cur.execute("SELECT count(*) FROM orders WHERE order_id LIKE %s", (f"ORD-{run_tag}-%",))
    orders_created = cur.fetchone()[0]
    cur.execute("SELECT count(*) FROM orders")
    orders_after = cur.fetchone()[0]

    successes = [ms for code, ms in results if code in (200, 201)]
    rejections = [ms for code, ms in results if code not in (200, 201)]
    all_lats = [ms for _, ms in results]

    oversold = max(0, len(successes) - stock_qty) + max(0, -final_stock)
    consistent = (len(successes) == stock_qty) and (final_stock == 0) and (not final_avail) and (orders_created == stock_qty) and (orders_after - orders_before == stock_qty)

    return {
        "concurrency": n,
        "initial_stock": stock_qty,
        "successful_orders": len(successes),
        "rejected_orders": len(rejections),
        "orders_persisted_in_db": orders_created,
        "final_stock_in_db": final_stock,
        "final_available_flag": final_avail,
        "overselling_incidents": oversold,
        "inventory_consistent": consistent,
        "avg_latency_ms": round(statistics.mean(all_lats), 2),
        "p95_latency_ms": round(percentile(all_lats, 95), 2),
        "p99_latency_ms": round(percentile(all_lats, 99), 2),
    }


def run_idempotent_duplicate_burst(conn, product_id, user, concurrency=20):
    uname, email, tok = user
    cur = conn.cursor()
    cur.execute("UPDATE product SET stock_quantity = 10, available = true WHERE id = %s", (product_id,))
    conn.commit()

    tag = f"IDEM_{int(time.time()*1000)}"
    shared_order_id = f"ORD-{tag}"
    shared_payment_id = f"PAY_MANUAL_{tag}"
    barrier = threading.Barrier(concurrency)

    def worker(_idx):
        payload = {
            "orderId": shared_order_id,
            "paymentId": shared_payment_id,
            "email": email,
            "items": [{"productId": product_id, "quantity": 2}],
        }
        barrier.wait()
        t0 = time.perf_counter()
        resp = requests.post(
            f"{BASE_URL}/api/orders/checkout",
            json=payload,
            headers={"Authorization": f"Bearer {tok}"},
            timeout=30,
        )
        return resp.status_code, (time.perf_counter() - t0) * 1000.0

    with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency) as pool:
        results = list(pool.map(worker, range(concurrency)))

    cur.execute("SELECT stock_quantity FROM product WHERE id = %s", (product_id,))
    final_stock = cur.fetchone()[0]
    cur.execute("SELECT count(*) FROM orders WHERE order_id = %s OR payment_id = %s", (shared_order_id, shared_payment_id))
    order_count = cur.fetchone()[0]
    cur.execute("SELECT count(*) FROM outbox_events WHERE aggregate_id = %s", (shared_order_id,))
    outbox_count = cur.fetchone()[0]

    return {
        "concurrent_duplicate_requests": concurrency,
        "initial_stock": 10,
        "requested_qty_per_req": 2,
        "final_stock_in_db": final_stock,
        "orders_created": order_count,
        "outbox_events_created": outbox_count,
        "duplicate_side_effects": max(0, order_count - 1) + max(0, (10 - final_stock) - 2),
        "statuses": {str(c): sum(1 for sc, _ in results if sc == c) for c in set(sc for sc, _ in results)},
    }


def main():
    conn = get_pg()
    cur = conn.cursor()
    cur.execute("SELECT id, stock_quantity FROM product ORDER BY id LIMIT 1")
    pid, orig_stock = cur.fetchone()

    try:
        users_50 = register_and_login("conc_u", 50)
        trials_25 = [run_burst(conn, pid, 5, users_50[:25]) for _ in range(3)]
        trials_50 = [run_burst(conn, pid, 5, users_50) for _ in range(3)]
        dup_test = [run_idempotent_duplicate_burst(conn, pid, users_50[0], concurrency=20) for _ in range(3)]

        out = {
            "concurrency_25_stock_5": trials_25,
            "concurrency_50_stock_5": trials_50,
            "duplicate_replay_20_threads": dup_test,
        }
        (RESULTS_DIR / "bench_f_summary.json").write_text(json.dumps(out, indent=2), encoding="utf-8")
        print(json.dumps(out, indent=2))
    finally:
        # Restore original seeded stock
        cur.execute("UPDATE product SET stock_quantity = %s, available = true WHERE id = %s", (orig_stock, pid))
        conn.commit()
        conn.close()


if __name__ == "__main__":
    main()
