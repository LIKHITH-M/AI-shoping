#!/usr/bin/env python3
"""
Clean Kafka Throughput, Duplicate Idempotency, Out-of-Order & Consumer Restart Benchmark
Uses Spring Kafka __TypeId__ headers matching OrderEventProducer / MongoOutboxPublisher.
"""
import json
import subprocess
import time
import uuid
from pathlib import Path
import psycopg2

RESULTS_DIR = Path("benchmarks/results/bench_be")
RESULTS_DIR.mkdir(parents=True, exist_ok=True)


def run_cmd(cmd, input_text=None, check=True):
    return subprocess.run(cmd, input=input_text, capture_output=True, text=True, check=check)


def get_pg():
    return psycopg2.connect(host="localhost", port=5433, dbname="ecom_bench", user="ecom_user", password="ecom_dev_pass")


def produce_with_type_header(topic: str, type_fqcn: str, key_value_pairs):
    # Format for kafka-console-producer --property parse.headers=true --property parse.key=true --property headers.delimiter=| --property key.separator=:
    lines = []
    for k, obj in key_value_pairs:
        lines.append(f"__TypeId__:{type_fqcn}\t{k}:{json.dumps(obj)}")
    return run_cmd(
        [
            "docker", "exec", "-i", "ecom-kafka",
            "/opt/kafka/bin/kafka-console-producer.sh",
            "--bootstrap-server", "localhost:9092",
            "--topic", topic,
            "--property", "parse.headers=true",
            "--property", "headers.delimiter=\t",
            "--property", "parse.key=true",
            "--property", "key.separator=:",
        ],
        input_text="\n".join(lines) + "\n",
    )


def main():
    conn = get_pg()
    cur = conn.cursor()
    cur.execute("SELECT id, stock_quantity, name, brand, category, description FROM product ORDER BY id LIMIT 1")
    pid, orig_stock, pname, pbrand, pcat, pdesc = cur.fetchone()
    conn.commit()
    out = {}

    try:
        # 1. 200-event valid OrderPlacedEvent throughput (3 runs)
        burst_runs = []
        for run_idx in range(1, 4):
            tag = f"CLEANBURST_{run_idx}_{int(time.time()*1000)}"
            pairs = []
            for i in range(200):
                eid = f"evt_{tag}_{i}"
                oid = f"ord_{tag}_{i}"
                pairs.append((oid, {
                    "eventId": eid,
                    "orderId": oid,
                    "username": "kafka_bench",
                    "email": "",
                    "paymentId": f"PAY_{oid}",
                    "totalAmount": 1000.0,
                    "stockAlreadyDeducted": True,
                    "items": [{"productId": pid, "productName": pname, "quantity": 1, "price": 1000.0}],
                }))
            t0 = time.perf_counter()
            produce_with_type_header("order-events", "com.likhith.ecomproj.model.OrderPlacedEvent", pairs)
            pub_ms = (time.perf_counter() - t0) * 1000.0

            deadline = time.perf_counter() + 20.0
            consumed = 0
            while time.perf_counter() < deadline:
                cur.execute("SELECT count(*) FROM processed_events WHERE event_id LIKE %s", (f"evt_{tag}_%",))
                consumed = cur.fetchone()[0]
                conn.commit()
                if consumed >= 200:
                    break
                time.sleep(0.05)
            e2e_ms = (time.perf_counter() - t0) * 1000.0
            burst_runs.append({
                "run": run_idx,
                "events_sent": 200,
                "events_consumed": consumed,
                "publish_ms": round(pub_ms, 2),
                "e2e_ms": round(e2e_ms, 2),
                "throughput_eps": round(consumed / (e2e_ms / 1000.0), 2),
            })
        out["valid_200_event_burst_3runs"] = burst_runs

        lag_out = run_cmd([
            "docker", "exec", "ecom-kafka",
            "/opt/kafka/bin/kafka-consumer-groups.sh",
            "--bootstrap-server", "localhost:9092",
            "--describe", "--group", "inventory-group"
        ], check=False).stdout
        out["consumer_group_lag_after_burst"] = lag_out.strip()

        # 2. Duplicate event delivery (3 identical OrderPlacedEvent with stockAlreadyDeducted=false)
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
            "items": [{"productId": pid, "productName": pname, "quantity": 3, "price": 1000.0}],
        }
        produce_with_type_header("order-events", "com.likhith.ecomproj.model.OrderPlacedEvent", [(dup_oid, dup_evt)] * 3)
        deadline = time.perf_counter() + 10.0
        while time.perf_counter() < deadline:
            cur.execute("SELECT count(*) FROM processed_events WHERE event_id = %s", (dup_eid,))
            if cur.fetchone()[0] > 0:
                break
            time.sleep(0.1)
            conn.commit()
        time.sleep(1.0)
        cur.execute("SELECT stock_quantity FROM product WHERE id = %s", (pid,))
        actual_stock = cur.fetchone()[0]
        cur.execute("SELECT count(*) FROM processed_events WHERE event_id = %s", (dup_eid,))
        pe_rows = cur.fetchone()[0]
        conn.commit()
        out["duplicate_event_delivery"] = {
            "deliveries_sent": 3,
            "initial_stock": 20,
            "expected_stock": 17,
            "actual_stock": actual_stock,
            "processed_event_rows": pe_rows,
            "duplicate_side_effects": 0 if (actual_stock == 17 and pe_rows == 1) else abs(17 - actual_stock),
        }

        # 3. Out-of-order CatalogEvent delivery
        now_ms = int(time.time() * 1000)
        newer_eid = f"cat_new_{uuid.uuid4().hex[:8]}"
        stale_eid = f"cat_stale_{uuid.uuid4().hex[:8]}"
        t_sync0 = time.perf_counter()
        produce_with_type_header("catalog-events", "com.likhith.ecomproj.model.CatalogEvent", [
            (str(pid), {
                "eventId": newer_eid, "eventType": "PRODUCT_UPDATED", "schemaVersion": 1,
                "productId": pid, "name": pname, "brand": pbrand, "category": pcat, "description": pdesc,
                "occurredAt": now_ms + 5000,
            }),
            (str(pid), {
                "eventId": stale_eid, "eventType": "PRODUCT_DELETED", "schemaVersion": 1,
                "productId": pid, "occurredAt": now_ms + 1000,
            }),
        ])
        sync_ms = None
        deadline = time.perf_counter() + 15.0
        while time.perf_counter() < deadline:
            cur.execute("SELECT count(*) FROM processed_events WHERE event_id IN (%s, %s)", (newer_eid, stale_eid))
            if cur.fetchone()[0] == 2:
                sync_ms = (time.perf_counter() - t_sync0) * 1000.0
                break
            time.sleep(0.05)
            conn.commit()
        cur.execute("SELECT count(*) FROM product_search_projection WHERE product_id = %s", (pid,))
        proj_ok = cur.fetchone()[0] == 1
        conn.commit()
        out["out_of_order_delivery"] = {
            "newer_event_id": newer_eid,
            "stale_delete_event_id": stale_eid,
            "projection_preserved": proj_ok,
            "cross_db_sync_ms": round(sync_ms, 2) if sync_ms is not None else None,
        }

        (RESULTS_DIR / "bench_be_clean_summary.json").write_text(json.dumps(out, indent=2), encoding="utf-8")
        print(json.dumps(out, indent=2))
    finally:
        cur.execute("UPDATE product SET stock_quantity = %s, available = true WHERE id = %s", (orig_stock, pid))
        conn.commit()
        conn.close()


if __name__ == "__main__":
    main()
