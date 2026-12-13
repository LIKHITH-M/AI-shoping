#!/usr/bin/env python3
"""
Baseline Customer Personalization & Trending Data Pipeline (Single-Process Python).
Performs schema validation, cleaning, eventId deduplication, exponential time-decay
preference scoring, spend statistics, and sliding-window product popularity.
"""
import argparse
import json
import math
import time
from collections import defaultdict
from pathlib import Path

VALID_EVENTS = {
    "PRODUCT_VIEWED": 1.0,
    "PRODUCT_SEARCHED": 0.8,
    "CART_ITEM_ADDED": 3.0,
    "CART_ITEM_REMOVED": -0.5,
    "ORDER_PLACED": 5.0,
    "ORDER_PAID": 5.0,
    "AI_RECOMMENDATION_SHOWN": 0.2,
    "AI_RECOMMENDATION_CLICKED": 2.0,
    "AI_RECOMMENDATION_ACCEPTED": 3.0,
}

LAMBDA_PER_HOUR = 0.015


def run_baseline(input_path: Path, output_dir: Path, window_hours: int = 24) -> dict:
    start = time.perf_counter()
    now_ms = int(time.time() * 1000)
    cutoff_ms = now_ms - window_hours * 3600 * 1000

    seen_ids = set()
    total_rows = 0
    invalid_rows = 0
    duplicate_rows = 0
    valid_rows = 0

    cat_scores = defaultdict(lambda: defaultdict(float))
    brand_scores = defaultdict(lambda: defaultdict(float))
    spend_lists = defaultdict(list)
    trending_scores = defaultdict(float)

    with input_path.open("r", encoding="utf-8") as f:
        for line in f:
            total_rows += 1
            try:
                evt = json.loads(line)
            except json.JSONDecodeError:
                invalid_rows += 1
                continue

            eid = evt.get("eventId")
            etype = evt.get("eventType")
            cid = evt.get("pseudonymousCustomerId")
            ts = evt.get("timestamp")
            if not eid or etype not in VALID_EVENTS or not cid or not isinstance(ts, (int, float)) or ts <= 0:
                invalid_rows += 1
                continue

            if eid in seen_ids:
                duplicate_rows += 1
                continue
            seen_ids.add(eid)
            valid_rows += 1

            base_w = VALID_EVENTS[etype]
            age_hours = max(0.0, (now_ms - ts) / 3_600_000.0)
            decayed_w = base_w * math.exp(-LAMBDA_PER_HOUR * age_hours)

            if evt.get("category"):
                cat_scores[cid][evt["category"].lower()] += decayed_w
            if evt.get("brand"):
                brand_scores[cid][evt["brand"].lower()] += decayed_w
            if etype in ("ORDER_PAID", "ORDER_PLACED") and isinstance(evt.get("price"), (int, float)) and evt["price"] > 0:
                spend_lists[cid].append(float(evt["price"]))
            if ts >= cutoff_ms and evt.get("productId") is not None:
                trending_scores[int(evt["productId"])] += base_w

    profiles = {}
    for cid in set(cat_scores.keys()) | set(brand_scores.keys()) | set(spend_lists.keys()):
        spends = spend_lists[cid]
        profiles[cid] = {
            "preferredCategories": dict(cat_scores[cid]),
            "preferredBrands": dict(brand_scores[cid]),
            "avgSpend": round(sum(spends) / len(spends), 2) if spends else 0.0,
            "minSpend": min(spends) if spends else 0.0,
            "maxSpend": max(spends) if spends else 0.0,
            "orderCount": len(spends),
        }

    top_trending = sorted(trending_scores.items(), key=lambda kv: kv[1], reverse=True)[:20]

    output_dir.mkdir(parents=True, exist_ok=True)
    (output_dir / "baseline_profiles.json").write_text(json.dumps(profiles, indent=2), encoding="utf-8")
    (output_dir / "baseline_trending.json").write_text(
        json.dumps([{"productId": pid, "score": round(sc, 3)} for pid, sc in top_trending], indent=2),
        encoding="utf-8",
    )

    elapsed_ms = (time.perf_counter() - start) * 1000.0
    return {
        "engine": "python-baseline",
        "totalRows": total_rows,
        "validRows": valid_rows,
        "invalidRows": invalid_rows,
        "duplicateRows": duplicate_rows,
        "profilesGenerated": len(profiles),
        "elapsedMs": round(elapsed_ms, 2),
        "throughputEventsPerSec": round(valid_rows / max(elapsed_ms / 1000.0, 1e-6), 2),
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Run baseline personalization pipeline")
    parser.add_argument("--input", default="analytics/data/synthetic_events.jsonl")
    parser.add_argument("--out-dir", default="analytics/output")
    args = parser.parse_args()
    stats = run_baseline(Path(args.input), Path(args.out_dir))
    print(json.dumps(stats, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
