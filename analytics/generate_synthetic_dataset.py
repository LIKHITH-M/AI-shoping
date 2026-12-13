#!/usr/bin/env python3
"""
Synthetic Shopping Behavior Dataset Generator.
Strictly tagged with `is_synthetic=True` so synthetic benchmark records are never mixed
with real customer activity.
"""
import argparse
import json
import math
import random
import time
import uuid
from pathlib import Path

CATEGORIES = {
    "Laptop": ["Lenovo", "HP", "Dell", "Apple", "Asus"],
    "Headphone": ["Sony", "Bose", "JBL", "Sennheiser"],
    "Keyboards": ["Keychron", "Logitech", "Razer"],
    "Mouse": ["Logitech", "Razer", "Corsair"],
    "Clothing": ["FabIndia", "Levis", "Nike"],
}

EVENT_TYPES = [
    ("PRODUCT_VIEWED", 0.50),
    ("PRODUCT_SEARCHED", 0.15),
    ("CART_ITEM_ADDED", 0.15),
    ("AI_RECOMMENDATION_SHOWN", 0.08),
    ("AI_RECOMMENDATION_CLICKED", 0.05),
    ("ORDER_PAID", 0.07),
]


def choose_weighted(rng: random.Random, options):
    r = rng.random()
    acc = 0.0
    for val, prob in options:
        acc += prob
        if r <= acc:
            return val
    return options[-1][0]


def generate_events(num_events: int, num_users: int, seed: int = 42, duplicate_rate: float = 0.03):
    rng = random.Random(seed)
    now_ms = int(time.time() * 1000)
    events = []

    products = []
    pid = 1
    for cat, brands in CATEGORIES.items():
        for brand in brands:
            base_price = 55000 if cat == "Laptop" else (8000 if cat == "Headphone" else (4000 if cat in ("Keyboards", "Mouse") else 1800))
            products.append({
                "productId": pid,
                "category": cat,
                "brand": brand,
                "price": base_price + rng.randint(-500, 3500),
            })
            pid += 1

    for i in range(num_events):
        user_idx = rng.randint(1, num_users)
        prod = rng.choice(products)
        etype = choose_weighted(rng, EVENT_TYPES)
        # Skew timestamps over past 14 days + occasional late event
        age_hours = rng.expovariate(1.0 / 48.0)
        ts = now_ms - int(age_hours * 3600 * 1000)

        evt = {
            "eventId": str(uuid.uuid4()),
            "eventType": etype,
            "schemaVersion": 1,
            "pseudonymousCustomerId": f"syn_cust_{user_idx:05d}",
            "productId": prod["productId"],
            "category": prod["category"],
            "brand": prod["brand"],
            "price": prod["price"] if etype == "ORDER_PAID" else None,
            "timestamp": ts,
            "is_synthetic": True,
        }
        events.append(evt)
        if rng.random() < duplicate_rate:
            events.append(dict(evt))  # Intentional duplicate for dedup validation

    # Inject a few invalid records to test schema validation & cleaning
    events.append({"eventId": None, "eventType": "PRODUCT_VIEWED", "timestamp": now_ms, "is_synthetic": True})
    events.append({"eventId": str(uuid.uuid4()), "eventType": "UNKNOWN", "timestamp": -1, "is_synthetic": True})
    return events


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate synthetic e-commerce behavior events")
    parser.add_argument("--count", type=int, default=10000)
    parser.add_argument("--users", type=int, default=500)
    parser.add_argument("--out", default="analytics/data/synthetic_events.jsonl")
    args = parser.parse_args()

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    events = generate_events(args.count, args.users)
    with out_path.open("w", encoding="utf-8") as f:
        for e in events:
            f.write(json.dumps(e) + "\n")
    print(f"Generated {len(events)} synthetic events (including duplicates/dirty rows) -> {out_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
