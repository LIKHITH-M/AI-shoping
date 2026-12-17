#!/usr/bin/env python3
"""
Benchmarks B & E: Apache Kafka Async Processing & Transactional Outbox Reliability
Requires Spring Boot backend running with KAFKA_ENABLED=true and ecom-kafka UP.
"""
import concurrent.futures
import json
import math
import statistics
import subprocess
import time
import uuid
from pathlib import Path
import psycopg2
import requests

BASE_URL = "http://localhost:8081"
RESULTS_DIR = Path("benchmarks/results/bench_be")
RESULTS_DIR.mkdir(parents=True, exist_ok=True)


def run_cmd(cmd, input_text=None, check=True):
    return subprocess.run(cmd, input=input_text, capture_output=True, text=True, check=check)


def get_pg():
    return psycopg2.connect(host="localhost", port=5433, dbname="ecom_bench", user="ecom_user", password="ecom_dev_pass")


def percentile(vals, p):
    if not vals:
        return 0.0
    s = sorted(vals)
    idx = max(0, min(len(s) - 1, int(math.ceil((p / 100.0) * len(s))) - 1))
    return s[idx]


def setup_user_and_product(conn):
    uname = f"kafkab_{int(time.time()*1000)}"
    pwd = "Password123!"
    email = f"{uname}@example.com"
    requests.post(f"{BASE_URL}/api/auth/register", json={"username": uname, "password": pwd, "email": email}, timeout=10)
    tok = requests.post(f"{BASE_URL}/api/auth/login", json={"username": uname, "password": pwd}, timeout=10).json()["token"]

    cur = conn.cursor()
    cur.execute("SELECT id, stock_quantity FROM product ORDER BY id LIMIT 1")
    pid, orig_stock = cur.fetchone()
    cur.execute("UPDATE product SET stock_quantity = 50000, available = true WHERE id = %s", (pid,))
    conn.commit()
    run_cmd(["docker", "exec", "ecom-redis", "redis-cli", "-n", "1", "FLUSHDB"], check=False)
    return uname, email, tok, pid, orig_stock


def bench_b_async_checkout(conn, email, tok, pid):
    headers = {"Authorization": f"Bearer {tok}"}
    cur = conn.cursor()

    # Warm-up checkout
    w_ord = f"ORD-WARM-{int(time.time()*1000)}"
    requests.post(f"{BASE_URL}/api/orders/checkout", json={
        "orderId": w_ord, "paymentId": f"PAY_MANUAL_{w_ord}", "email": email,
        "items": [{"productId": pid, "quantity": 1}]
    }, headers=headers, timeout=15)

    # 1. Sequential checkouts (3 trials x 5 orders): API latency vs E2E outbox->Kafka->consumer latency
    seq_api_lats = []
    seq_e2e_lats = []
    for trial in range(3):
        for i in range(5):
            oid = f"ORD-BSEQ-{trial}-{i}-{int(time.time()*1000)}"
            t0 = time.perf_counter()
            r = requests.post(f"{BASE_URL}/api/orders/checkout", json={
                "orderId": oid, "paymentId": f"PAY_MANUAL_{oid}", "email": email,
                "items": [{"productId": pid, "quantity": 1}]
            }, headers=headers, timeout=15)
            api_ms = (time.perf_counter() - t0) * 1000.0
            assert r.status_code in (200, 201), f"Checkout failed: {r.status_code} {r.text}"
            seq_api_lats.append(api_ms)

            # Wait for Outbox -> Kafka -> InventoryUpdateConsumer (processed_events row with aggregate_id = oid)
            deadline = time.perf_counter() + 20.0
            e2e_ms = None
            while time.perf_counter() < deadline:
                cur.execute("SELECT count(*) FROM processed_events WHERE aggregate_id = %s", (oid,))
                if cur.fetchone()[0] > 0:
                    e2e_ms = (time.perf_counter() - t0) * 1000.0
                    break
                time.sleep(0.1)
                conn.commit()
            if e2e_ms is not None:
                seq_e2e_lats.append(e2e_ms)

    # 2. Concurrent checkout burst (25 concurrent requests x 3 trials)
    conc_trials = []
    for trial in range(3):
        n = 25
        tag = f"BCONC_{trial}_{int(time.time()*1000)}"

        def do_checkout(idx):
            oid = f"ORD-{tag}-{idx}"
            t0 = time.perf_counter()
            r = requests.post(f"{BASE_URL}/api/orders/checkout", json={
                "orderId": oid, "paymentId": f"PAY_MANUAL_{oid}", "email": email,
                "items": [{"productId": pid, "quantity": 1}]
            }, headers=headers, timeout=30)
            return r.status_code, (time.perf_counter() - t0) * 1000.0, oid

        t_burst0 = time.perf_counter()
        with concurrent.futures.ThreadPoolExecutor(max_workers=n) as pool:
            res_list = list(pool.map(do_checkout, range(n)))
        burst_api_ms = (time.perf_counter() - t_burst0) * 1000.0
        oids = [x[2] for x in res_list if x[0] in (200, 201)]
        lats = [x[1] for x in res_list]

        # Wait for all burst events to be consumed via Outbox -> Kafka -> InventoryUpdateConsumer
        deadline = time.perf_counter() + 30.0
        consumed = 0
        while time.perf_counter() < deadline:
            cur.execute("SELECT count(*) FROM processed_events WHERE aggregate_id = ANY(%s)", (oids,))
            consumed = cur.fetchone()[0]
            conn.commit()
            if consumed >= len(oids):
                break
            time.sleep(0.15)
        e2e_drain_ms = (time.perf_counter() - t_burst0) * 1000.0

        conc_trials.append({
            "trial": trial + 1,
            "concurrency": n,
            "succeeded": len(oids),
            "consumed_by_kafka": consumed,
            "api_avg_ms": round(statistics.mean(lats), 2),
            "api_p95_ms": round(percentile(lats, 95), 2),
            "api_throughput_rps": round(len(oids) / (burst_api_ms / 1000.0), 2),
            "e2e_drain_ms": round(e2e_drain_ms, 2),
            "e2e_event_throughput_eps": round(consumed / (e2e_drain_ms / 1000.0), 2),
        })

    # 3. Direct Kafka event throughput burst (200 OrderPlacedEvent messages produced directly to order-events)
    burst_count = 200
    burst_tag = f"KAFKABURST_{int(time.time()*1000)}"
    msgs = []
    for i in range(burst_count):
        eid = f"evt_{burst_tag}_{i}"
        oid = f"ord_{burst_tag}_{i}"
        evt = {
            "eventId": eid,
            "orderId": oid,
            "username": "kafka_bench",
            "email": "",
            "paymentId": f"PAY_{oid}",
            "totalAmount": 1000.0,
            "stockAlreadyDeducted": True,
            "items": [{"productId": pid, "productName": "BenchProd", "quantity": 1, "price": 1000.0}],
        }
        msgs.append(f"{oid}:{json.dumps(evt)}")

    t_pub0 = time.perf_counter()
    proc = run_cmd(
        [
            "docker", "exec", "-i", "ecom-kafka",
            "/opt/kafka/bin/kafka-console-producer.sh",
            "--bootstrap-server", "localhost:9092",
            "--topic", "order-events",
            "--property", "parse.key=true",
            "--property", "key.separator=:",
        ],
        input_text="\n".join(msgs) + "\n",
    )
    pub_ms = (time.perf_counter() - t_pub0) * 1000.0
    assert proc.returncode == 0

    # Wait for InventoryUpdateConsumer to persist all 200 processed_events
    deadline = time.perf_counter() + 30.0
    done_cnt = 0
    while time.perf_counter() < deadline:
        cur.execute("SELECT count(*) FROM processed_events WHERE event_id LIKE %s", (f"evt_{burst_tag}_%",))
        done_cnt = cur.fetchone()[0]
        conn.commit()
        if done_cnt >= burst_count:
            break
        time.sleep(0.1)
    drain_ms = (time.perf_counter() - t_pub0) * 1000.0

    # Check consumer lag & DLT count
    lag_out = run_cmd([
        "docker", "exec", "ecom-kafka",
        "/opt/kafka/bin/kafka-consumer-groups.sh",
        "--bootstrap-server", "localhost:9092",
        "--describe", "--group", "inventory-group"
    ], check=False).stdout

    cur.execute("SELECT count(*) FROM outbox_events WHERE status = 'FAILED'")
    failed_outbox = cur.fetchone()[0]
    conn.commit()

    return {
        "limitation_note": "OrderService has no built-in synchronous email-sending flag; manual/sync baseline for email notification does not exist in business logic.",
        "sequential_15_orders": {
            "api_avg_ms": round(statistics.mean(seq_api_lats), 2),
            "api_p95_ms": round(percentile(seq_api_lats, 95), 2),
            "e2e_outbox_to_consumer_avg_ms": round(statistics.mean(seq_e2e_lats), 2),
            "e2e_outbox_to_consumer_p95_ms": round(percentile(seq_e2e_lats, 95), 2),
        },
        "concurrent_25_checkouts_3trials": conc_trials,
        "direct_kafka_200_events": {
            "events_sent": burst_count,
            "events_consumed": done_cnt,
            "publish_ms": round(pub_ms, 2),
            "end_to_end_consume_ms": round(drain_ms, 2),
            "consume_throughput_eps": round(done_cnt / (drain_ms / 1000.0), 2),
            "failed_outbox_count": failed_outbox,
            "consumer_group_describe": lag_out.strip(),
        },
    }


def bench_e_outbox_reliability(conn, email, tok, pid):
    headers = {"Authorization": f"Bearer {tok}"}
    cur = conn.cursor()
    results = {}

    # Scenario 1: Kafka temporarily unavailable -> Outbox buffers PENDING -> Kafka recovers -> all drain
    run_cmd(["docker", "stop", "ecom-kafka"])
    down_oids = []
    for i in range(5):
        oid = f"ORD-OUTAGE-{i}-{int(time.time()*1000)}"
        r = requests.post(f"{BASE_URL}/api/orders/checkout", json={
            "orderId": oid, "paymentId": f"PAY_MANUAL_{oid}", "email": email,
            "items": [{"productId": pid, "quantity": 1}]
        }, headers=headers, timeout=15)
        assert r.status_code in (200, 201)
        down_oids.append(oid)

    # Wait 6s so OutboxPublisher attempts at least 1 poll while Kafka is down
    time.sleep(6.5)
    cur.execute("SELECT status, retry_count FROM outbox_events WHERE aggregate_id = ANY(%s)", (down_oids,))
    during_outage = cur.fetchall()
    conn.commit()
    pending_during_outage = sum(1 for st, _ in during_outage if st == "PENDING")

    # Bring Kafka back UP and measure recovery time
    t_rec0 = time.perf_counter()
    run_cmd(["docker", "start", "ecom-kafka"])
    recovered = 0
    published = 0
    deadline = time.perf_counter() + 60.0
    while time.perf_counter() < deadline:
        cur.execute("SELECT count(*) FROM outbox_events WHERE aggregate_id = ANY(%s) AND status = 'PUBLISHED'", (down_oids,))
        published = cur.fetchone()[0]
        cur.execute("SELECT count(*) FROM processed_events WHERE aggregate_id = ANY(%s)", (down_oids,))
        recovered = cur.fetchone()[0]
        conn.commit()
        if published == 5 and recovered == 5:
            break
        time.sleep(0.25)
    recovery_ms = (time.perf_counter() - t_rec0) * 1000.0
    results["kafka_outage_recovery"] = {
        "orders_placed_while_kafka_down": len(down_oids),
        "pending_in_outbox_during_outage": pending_during_outage,
        "published_after_recovery": published,
        "consumed_after_recovery": recovered,
        "lost_events": len(down_oids) - recovered,
        "recovery_time_ms": round(recovery_ms, 2),
    }

    # Scenario 2: Duplicate event delivery (3 identical OrderPlacedEvent deliveries with stockAlreadyDeducted=false)
    cur.execute("UPDATE product SET stock_quantity = 20, available = true WHERE id = %s", (pid,))
    conn.commit()
    dup_eid = f"evt_dup_{uuid.uuid4().hex[:10]}"
    dup_oid = f"ord_dup_{uuid.uuid4().hex[:10]}"
    dup_evt = {
        "eventId": dup_eid,
        "orderId": dup_oid,
        "username": "dup_tester",
        "email": "",
        "paymentId": f"PAY_{dup_oid}",
        "totalAmount": 1000.0,
        "stockAlreadyDeducted": False,
        "items": [{"productId": pid, "productName": "BenchProd", "quantity": 3, "price": 1000.0}],
    }
    dup_line = f"{dup_oid}:{json.dumps(dup_evt)}\n" * 3
    run_cmd([
        "docker", "exec", "-i", "ecom-kafka",
        "/opt/kafka/bin/kafka-console-producer.sh",
        "--bootstrap-server", "localhost:9092",
        "--topic", "order-events",
        "--property", "parse.key=true",
        "--property", "key.separator=:",
    ], input_text=dup_line)
    time.sleep(3.0)
    cur.execute("SELECT stock_quantity FROM product WHERE id = %s", (pid,))
    stock_after_dup = cur.fetchone()[0]
    cur.execute("SELECT count(*) FROM processed_events WHERE event_id = %s", (dup_eid,))
    pe_rows = cur.fetchone()[0]
    conn.commit()
    results["duplicate_event_delivery"] = {
        "deliveries_sent": 3,
        "initial_stock": 20,
        "expected_stock_after_once": 17,
        "actual_stock": stock_after_dup,
        "processed_event_rows": pe_rows,
        "duplicate_side_effects": 0 if (stock_after_dup == 17 and pe_rows == 1) else abs(17 - stock_after_dup),
    }

    # Scenario 3: Out-of-order catalog event delivery (newer occurredAt=T+5000 then stale occurredAt=T+1000)
    cur.execute("SELECT name, brand, category, description FROM product WHERE id = %s", (pid,))
    p_name, p_brand, p_cat, p_desc = cur.fetchone()
    conn.commit()
    now_ms = int(time.time() * 1000)
    newer_evt = {
        "eventId": f"cat_new_{uuid.uuid4().hex[:8]}",
        "eventType": "PRODUCT_UPDATED",
        "schemaVersion": 1,
        "productId": pid,
        "name": p_name,
        "brand": p_brand,
        "category": p_cat,
        "description": p_desc,
        "occurredAt": now_ms + 5000,
    }
    stale_evt = {
        "eventId": f"cat_stale_{uuid.uuid4().hex[:8]}",
        "eventType": "PRODUCT_DELETED",
        "schemaVersion": 1,
        "productId": pid,
        "occurredAt": now_ms + 1000,
    }
    t_sync0 = time.perf_counter()
    run_cmd([
        "docker", "exec", "-i", "ecom-kafka",
        "/opt/kafka/bin/kafka-console-producer.sh",
        "--bootstrap-server", "localhost:9092",
        "--topic", "catalog-events",
        "--property", "parse.key=true",
        "--property", "key.separator=:",
    ], input_text=f"{pid}:{json.dumps(newer_evt)}\n{pid}:{json.dumps(stale_evt)}\n")

    # Wait for both events to be recorded in processed_events
    sync_ms = None
    deadline = time.perf_counter() + 15.0
    while time.perf_counter() < deadline:
        cur.execute(
            "SELECT count(*) FROM processed_events WHERE event_id IN (%s, %s)",
            (newer_evt["eventId"], stale_evt["eventId"]),
        )
        if cur.fetchone()[0] == 2:
            sync_ms = (time.perf_counter() - t_sync0) * 1000.0
            break
        time.sleep(0.1)
        conn.commit()

    cur.execute("SELECT count(*) FROM product_search_projection WHERE product_id = %s", (pid,))
    proj_exists = cur.fetchone()[0] == 1
    conn.commit()
    results["out_of_order_delivery"] = {
        "newer_event_id": newer_evt["eventId"],
        "stale_delete_event_id": stale_evt["eventId"],
        "projection_preserved": proj_exists,
        "cross_db_sync_ms": round(sync_ms, 2) if sync_ms is not None else None,
    }

    # Scenario 4: Failed event processing -> Dead Letter Topic (.DLT)
    poison_key = f"poison_{uuid.uuid4().hex[:8]}"
    run_cmd([
        "docker", "exec", "-i", "ecom-kafka",
        "/opt/kafka/bin/kafka-console-producer.sh",
        "--bootstrap-server", "localhost:9092",
        "--topic", "order-events",
        "--property", "parse.key=true",
        "--property", "key.separator=:",
    ], input_text=f"{poison_key}:{{NOT_VALID_JSON_POISON_PILL}}\n")
    # DefaultErrorHandler has FixedBackOff(1000L, 3) -> ~3-4s before moving to order-events.DLT
    time.sleep(6.0)
    topics_out = run_cmd([
        "docker", "exec", "ecom-kafka",
        "/opt/kafka/bin/kafka-topics.sh",
        "--bootstrap-server", "localhost:9092", "--list"
    ]).stdout
    dlt_exists = "order-events.DLT" in topics_out
    dlt_messages = 0
    if dlt_exists:
        cons = run_cmd([
            "docker", "exec", "ecom-kafka",
            "/opt/kafka/bin/kafka-console-consumer.sh",
            "--bootstrap-server", "localhost:9092",
            "--topic", "order-events.DLT",
            "--from-beginning", "--timeout-ms", "3000"
        ], check=False).stdout
        dlt_messages = len([l for l in cons.splitlines() if l.strip()])
    results["failed_event_dlt"] = {
        "dlt_topic_created": dlt_exists,
        "dlt_message_count": dlt_messages,
    }
    return results


def main():
    conn = get_pg()
    uname, email, tok, pid, orig_stock = setup_user_and_product(conn)
    try:
        res_b = bench_b_async_checkout(conn, email, tok, pid)
        res_e = bench_e_outbox_reliability(conn, email, tok, pid)
        out = {"bench_b": res_b, "bench_e": res_e}
        (RESULTS_DIR / "bench_be_summary.json").write_text(json.dumps(out, indent=2), encoding="utf-8")
        print(json.dumps(out, indent=2))
    finally:
        cur = conn.cursor()
        cur.execute("UPDATE product SET stock_quantity = %s, available = true WHERE id = %s", (orig_stock, pid))
        conn.commit()
        conn.close()


if __name__ == "__main__":
    main()
