import json
import tempfile
import time
import unittest
from pathlib import Path

from analytics.baseline_pipeline import run_baseline
from analytics.duckdb_analytics import query_parquet_summary, run_duckdb_batch, run_sql_query


class DuckDbAnalyticsTest(unittest.TestCase):
    def test_duckdb_matches_baseline_dedup_and_exports_parquet(self):
        now_ms = int(time.time() * 1000)
        events = [
            {
                "eventId": "e1",
                "eventType": "ORDER_PAID",
                "schemaVersion": 1,
                "pseudonymousCustomerId": "cust_a",
                "productId": 10,
                "category": "Laptops",
                "brand": "Dell",
                "price": 1000.0,
                "timestamp": now_ms - 60_000,
            },
            # Duplicate eventId must be deduplicated cleanly
            {
                "eventId": "e1",
                "eventType": "ORDER_PAID",
                "schemaVersion": 1,
                "pseudonymousCustomerId": "cust_a",
                "productId": 10,
                "category": "Laptops",
                "brand": "Dell",
                "price": 1000.0,
                "timestamp": now_ms - 60_000,
            },
            {
                "eventId": "e2",
                "eventType": "CART_ITEM_ADDED",
                "schemaVersion": 1,
                "pseudonymousCustomerId": "cust_a",
                "productId": 20,
                "category": "Accessories",
                "brand": "Logitech",
                "price": 150.0,
                "timestamp": now_ms - 30_000,
            },
            # Invalid eventType must be filtered out
            {
                "eventId": "e_bad",
                "eventType": "INVALID_EVENT",
                "schemaVersion": 1,
                "pseudonymousCustomerId": "cust_a",
                "productId": 10,
                "category": "Laptops",
                "brand": "Dell",
                "price": 100.0,
                "timestamp": now_ms - 10_000,
            },
        ]

        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            jsonl = tmp_path / "events.jsonl"
            jsonl.write_text("\n".join(json.dumps(e) for e in events) + "\n", encoding="utf-8")

            py_out = tmp_path / "py"
            dk_out = tmp_path / "dk"
            base = run_baseline(jsonl, py_out)
            dk = run_duckdb_batch(str(jsonl), str(dk_out), write_parquet=True)

            self.assertEqual(base["validRows"], 2)
            self.assertEqual(dk["validRows"], 2)
            self.assertEqual(dk["pairCount"], 2)  # (10->20) and (20->10)
            self.assertEqual(dk["categoryCount"], 2)
            self.assertTrue((dk_out / "ecom_analytics.duckdb").exists())
            self.assertTrue((dk_out / "duckdb_product_pairs.parquet").exists())

            rows = run_sql_query(
                "SELECT product_id, recommended_product_id, source FROM product_pairs ORDER BY product_id",
                str(dk_out / "ecom_analytics.duckdb"),
            )
            self.assertEqual(len(rows), 2)
            self.assertEqual(rows[0]["source"], "duckdb_co_occurrence")

    def test_query_existing_spark_parquet_if_present(self):
        spark_dir = Path("analytics/output/bench_d_spark_1000")
        if not spark_dir.exists():
            self.skipTest("bench_d_spark_1000 not present on disk")
        res = query_parquet_summary(str(spark_dir))
        self.assertIn("trending.parquet", res["datasets"])
        self.assertGreater(res["datasets"]["trending.parquet"]["rows"], 0)


if __name__ == "__main__":
    unittest.main()
