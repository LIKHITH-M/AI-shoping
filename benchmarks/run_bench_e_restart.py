#!/usr/bin/env python3
"""
Benchmark E (Scenario: Consumer Restart)
1. Consumers offline -> produce 10 valid OrderPlacedEvents (stockAlreadyDeducted=false, qty=1 each)
2. Verify Kafka lag=10 while consumers are stopped
3. Start Spring Boot backend -> measure recovery time until all 10 events are processed with 0 loss and 0 duplicates
"""
import json
import os
import subprocess
import time
from pathlib import Path
import psycopg2

RESULTS_DIR = Path("benchmarks/results/bench_be")
RESULTS_DIR.mkdir(parents=True, exist_ok=True)


def run_cmd(cmd, input_text=None, check=True):
    return subprocess.run(cmd, input=input_text, capture_output=True, text=True, check=check)


def load_bench_env():
    env = os.environ.copy()
    for line in Path(".env").read_text(encoding="utf-8").splitlines():
        s = line.strip()
        if s and not s.startswith("#") and "=" in s:
            k, v = s.split("=", 1)
            env[k.strip()] = v.strip()
    env.update({
        "SPRING_PROFILES_ACTIVE": "dev",
        "SERVER_PORT": "8081",
        "SPRING_DATASOURCE_URL": "jdbc:postgresql://localhost:5433/ecom_bench",
        "SPRING_DATASOURCE_USERNAME": "ecom_user",
        "SPRING_DATASOURCE_PASSWORD": "ecom_dev_pass",
        "MONGO_DB": "ecom_bench_catalog",
        "MONGODB_URI": "mongodb://ecom_mongo:ecom_mongo_pass@localhost:27018/ecom_bench_catalog?authSource=admin",
        "SEAWEEDFS_BUCKET": "ecom-bench-media",
        "CACHE_TYPE": "redis",
        "REDIS_HOST": "localhost",
        "REDIS_PORT": "6380",
        "SPRING_DATA_REDIS_DATABASE": "1",
        "KAFKA_ENABLED": "true",
        "AI_SHOPPING_ENABLED": "true",
        "CATALOG_SEED_ENABLED": "false",
        "MANUAL_CHECKOUT_ENABLED": "true",
    })
    return env


def main():
    conn = psycopg2.connect(host="localhost", port=5433, dbname="ecom_bench", user="ecom_user", password="ecom_dev_pass")
    cur = conn.cursor()
    cur.execute("SELECT id, stock_quantity, name FROM product ORDER BY id LIMIT 1")
    pid, orig_stock, pname = cur.fetchone()
    cur.execute("UPDATE product SET stock_quantity = 30, available = true WHERE id = %s", (pid,))
    conn.commit()

    tag = f"RESTART_{int(time.time()*1000)}"
    lines = []
    for i in range(10):
        eid = f"evt_{tag}_{i}"
        oid = f"ord_{tag}_{i}"
        evt = {
            "eventId": eid,
            "orderId": oid,
            "username": "restart_tester",
            "email": "",
            "paymentId": f"PAY_{oid}",
            "totalAmount": 1000.0,
            "stockAlreadyDeducted": False,
            "items": [{"productId": pid, "productName": pname, "quantity": 1, "price": 1000.0}],
        }
        lines.append(f"__TypeId__:com.likhith.ecomproj.model.OrderPlacedEvent\t{oid}:{json.dumps(evt)}")

    run_cmd([
        "docker", "exec", "-i", "ecom-kafka",
        "/opt/kafka/bin/kafka-console-producer.sh",
        "--bootstrap-server", "localhost:9092",
        "--topic", "order-events",
        "--property", "parse.headers=true",
        "--property", "headers.delimiter=\t",
        "--property", "parse.key=true",
        "--property", "key.separator=:",
    ], input_text="\n".join(lines) + "\n")

    lag_before = run_cmd([
        "docker", "exec", "ecom-kafka",
        "/opt/kafka/bin/kafka-consumer-groups.sh",
        "--bootstrap-server", "localhost:9092",
        "--describe", "--group", "inventory-group"
    ], check=False).stdout.strip()

    # Start backend consumer process
    env = load_bench_env()
    t0 = time.perf_counter()
    proc = subprocess.Popen(
        ["java", "-Xmx1024m", "-jar", "backend/target/ecom-proj-0.0.1-SNAPSHOT.jar"],
        env=env,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    try:
        consumed = 0
        deadline = time.perf_counter() + 45.0
        while time.perf_counter() < deadline:
            cur.execute("SELECT count(*) FROM processed_events WHERE event_id LIKE %s", (f"evt_{tag}_%",))
            consumed = cur.fetchone()[0]
            conn.commit()
            if consumed >= 10:
                break
            time.sleep(0.2)
        recovery_ms = (time.perf_counter() - t0) * 1000.0

        cur.execute("SELECT stock_quantity FROM product WHERE id = %s", (pid,))
        final_stock = cur.fetchone()[0]
        conn.commit()

        lag_after = run_cmd([
            "docker", "exec", "ecom-kafka",
            "/opt/kafka/bin/kafka-consumer-groups.sh",
            "--bootstrap-server", "localhost:9092",
            "--describe", "--group", "inventory-group"
        ], check=False).stdout.strip()

        out = {
            "events_queued_while_offline": 10,
            "events_recovered_after_restart": consumed,
            "lost_events": 10 - consumed,
            "initial_stock": 30,
            "expected_stock": 20,
            "actual_stock": final_stock,
            "duplicate_side_effects": abs(20 - final_stock),
            "consumer_restart_recovery_ms": round(recovery_ms, 2),
            "lag_before_restart": lag_before,
            "lag_after_restart": lag_after,
        }
        (RESULTS_DIR / "consumer_restart.json").write_text(json.dumps(out, indent=2), encoding="utf-8")
        print(json.dumps(out, indent=2))
    finally:
        proc.terminate()
        proc.wait(timeout=10)
        cur.execute("UPDATE product SET stock_quantity = %s, available = true WHERE id = %s", (orig_stock, pid))
        conn.commit()
        conn.close()


if __name__ == "__main__":
    main()
