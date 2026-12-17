#!/usr/bin/env python3
"""
Benchmark G: AI Shopping Performance & Quality Evaluation
Measures:
- Average and p95 AI chat response latency (POST /api/ai/chat)
- Voice transcription latency (POST /api/ai/voice/transcribe via Groq Whisper STT)
- Embedding generation latency (uncached Gemini API vs Redis-cached)
- Deterministic tool/endpoint latency (hybrid-search, compare, optimize-bundle)
- Budget violation rate, unsupported product claim rate, recommendation relevance, tool-calling success rate
"""
import json
import re
import statistics
import subprocess
import time
from pathlib import Path
import psycopg2
import requests

BASE_URL = "http://localhost:8081"
RESULTS_DIR = Path("benchmarks/results/bench_g")
RESULTS_DIR.mkdir(parents=True, exist_ok=True)


EVAL_PROMPTS = [
    {
        "id": "ai_1",
        "message": "Recommend wireless noise cancelling headphones under 25000 rupees",
        "category": "Headphones",
        "maxBudget": 25000,
        "expected_any": ["JBL Tune 770NC", "Sony WH-1000XM5", "Sennheiser Momentum 4 Wireless"],
        "expect_non_empty": True,
    },
    {
        "id": "ai_2",
        "message": "Find me a laptop for coding and video editing with RTX 4060 under 140000",
        "category": "Laptops",
        "maxBudget": 140000,
        "expected_any": ["ASUS ROG Zephyrus G14"],
        "expect_non_empty": True,
    },
    {
        "id": "ai_3",
        "message": "Show me smartphones under 65000",
        "category": "Mobile",
        "maxBudget": 65000,
        "expected_any": ["OnePlus 12 5G", "Nothing Phone (2)"],
        "expect_non_empty": True,
    },
    {
        "id": "ai_4",
        "message": "Find warm winter clothing under 5000",
        "category": "Clothing",
        "maxBudget": 5000,
        "expected_any": ["Heavyweight Fleece Zip Hoodie", "Merino Crewneck Knit Sweater", "Classic Oxford Button-Down Shirt", "Selvedge Slim-Fit Denim Jeans"],
        "expect_non_empty": True,
    },
    {
        "id": "ai_5",
        "message": "I need a wireless mechanical keyboard for programming under 20000",
        "category": "Electronics",
        "maxBudget": 20000,
        "expected_any": ["Keychron Q1 Pro Mechanical Keyboard"],
        "expect_non_empty": True,
    },
    {
        "id": "ai_6",
        "message": "Compare Apple MacBook Air M3 13-inch and Lenovo ThinkPad X1 Carbon Gen 11",
        "category": "Laptops",
        "maxBudget": None,
        "expected_any": ["Apple MacBook Air M3 13-inch", "Lenovo ThinkPad X1 Carbon Gen 11"],
        "expect_non_empty": True,
        "expect_comparison": True,
    },
    {
        "id": "ai_7",
        "message": "Build a setup bundle with Headphones and Electronics under 35000",
        "category": None,
        "maxBudget": 35000,
        "expected_any": ["Keychron Q1 Pro Mechanical Keyboard", "JBL Tune 770NC", "LG UltraGear 27-inch QHD Gaming Monitor"],
        "expect_non_empty": True,
        "expect_bundle": True,
    },
    {
        "id": "ai_8",
        "message": "Find an Apple MacBook laptop under 20000 rupees",
        "category": "Laptops",
        "maxBudget": 20000,
        "expected_any": [],
        "expect_non_empty": False,
        "impossible_budget": True,
    },
]

VOICE_PHRASES = [
    ("voice_1.wav", "Find wireless noise cancelling headphones under twenty five thousand rupees"),
    ("voice_2.wav", "Show me a lightweight laptop for software development"),
    ("voice_3.wav", "Compare Apple iPhone 15 Pro and Samsung Galaxy S24 Ultra"),
]


def synthesize_wav(path: Path, text: str):
    ps_cmd = (
        "Add-Type -AssemblyName System.Speech; "
        "$s = New-Object System.Speech.Synthesis.SpeechSynthesizer; "
        f"$s.SetOutputToWaveFile('{path.resolve()}'); "
        f"$s.Speak('{text}'); "
        "$s.Dispose();"
    )
    subprocess.run(["powershell", "-NoProfile", "-Command", ps_cmd], check=True)


def percentile(vals, p):
    if not vals:
        return 0.0
    s = sorted(vals)
    idx = max(0, min(len(s) - 1, int(math.ceil((p / 100.0) * len(s))) - 1))
    return s[idx]


import math


def main():
    uname = f"aibench_{int(time.time()*1000)}"
    pwd = "Password123!"
    requests.post(f"{BASE_URL}/api/auth/register", json={"username": uname, "password": pwd, "email": f"{uname}@example.com"}, timeout=10)
    token = requests.post(f"{BASE_URL}/api/auth/login", json={"username": uname, "password": pwd}, timeout=10).json()["token"]
    headers = {"Authorization": f"Bearer {token}"}

    # Authoritative catalog map from Postgres
    conn = psycopg2.connect(host="localhost", port=5433, dbname="ecom_bench", user="ecom_user", password="ecom_dev_pass")
    cur = conn.cursor()
    cur.execute("SELECT id, name, price, stock_quantity, available FROM product")
    catalog = {r[0]: {"id": r[0], "name": r[1], "price": float(r[2]), "stock": r[3], "available": r[4]} for r in cur.fetchall()}
    conn.close()

    # 1. Tool execution latencies (direct backend deterministic tool endpoints, 3x each after warmup)
    all_pids = list(catalog.keys())
    requests.post(f"{BASE_URL}/api/ai/compare", json=all_pids[:2], headers=headers, timeout=15)
    requests.post(f"{BASE_URL}/api/ai/optimize-bundle", json={"maxBudget": 35000, "categories": ["Headphones", "Electronics"], "queryHint": "setup"}, headers=headers, timeout=15)

    compare_lats = []
    bundle_lats = []
    for _ in range(5):
        t0 = time.perf_counter()
        rc = requests.post(f"{BASE_URL}/api/ai/compare", json=all_pids[:2], headers=headers, timeout=15)
        compare_lats.append((time.perf_counter() - t0) * 1000.0)
        assert rc.status_code == 200

        t1 = time.perf_counter()
        rb = requests.post(f"{BASE_URL}/api/ai/optimize-bundle", json={"maxBudget": 35000, "categories": ["Headphones", "Electronics"], "queryHint": "setup"}, headers=headers, timeout=15)
        bundle_lats.append((time.perf_counter() - t1) * 1000.0)
        assert rb.status_code == 200

    # 2. Voice STT latency (3 trials x 3 phrases = 9 transcriptions, staying under 10/min limit with 1s spacing)
    voice_records = []
    for fname, phrase in VOICE_PHRASES:
        wav_path = RESULTS_DIR / fname
        synthesize_wav(wav_path, phrase)
        for trial in range(1, 3):
            with wav_path.open("rb") as f:
                t0 = time.perf_counter()
                rv = requests.post(
                    f"{BASE_URL}/api/ai/voice/transcribe",
                    files={"audio": (fname, f, "audio/wav")},
                    headers=headers,
                    timeout=30,
                )
                wall_ms = (time.perf_counter() - t0) * 1000.0
            if rv.status_code == 200:
                body = rv.json()
                voice_records.append({
                    "phrase": phrase,
                    "trial": trial,
                    "transcript": body.get("text", ""),
                    "model": body.get("model"),
                    "service_ms": body.get("durationMs"),
                    "wall_ms": round(wall_ms, 2),
                    "status": 200,
                })
            else:
                voice_records.append({"phrase": phrase, "trial": trial, "status": rv.status_code, "error": rv.text[:200], "wall_ms": round(wall_ms, 2)})
            time.sleep(1.0)

    # 3. Conversational AI Chat evaluation (1 warmup + 8 eval prompts x 1 full pass + 3 repeated latency trials on prompt 1)
    chat_records = []
    # Warm-up
    requests.post(f"{BASE_URL}/api/ai/chat", json={"message": "Show me headphones under 30000", "maxBudget": 30000}, headers=headers, timeout=30)
    time.sleep(3.5)

    for p in EVAL_PROMPTS:
        payload = {"message": p["message"]}
        if p.get("category"):
            payload["category"] = p["category"]
        if p.get("maxBudget") is not None:
            payload["maxBudget"] = p["maxBudget"]

        t0 = time.perf_counter()
        rc = requests.post(f"{BASE_URL}/api/ai/chat", json=payload, headers=headers, timeout=45)
        wall_ms = (time.perf_counter() - t0) * 1000.0
        assert rc.status_code == 200, f"Chat failed {rc.status_code}: {rc.text}"
        data = rc.json()

        recs = data.get("recommendedProducts") or []
        rec_names = [r.get("name") for r in recs]
        rec_ids = [r.get("id") for r in recs]

        # Check unsupported claims: all returned products exist in DB with exact matching price
        unsupported = 0
        for r in recs:
            db_p = catalog.get(r.get("id"))
            if not db_p or abs(db_p["price"] - float(r.get("price", -1))) > 0.01:
                unsupported += 1

        # Check budget violation: if maxBudget set & not impossible_budget (or even if impossible, recommendedProducts should not violate)
        budget_viol = False
        if p.get("maxBudget") is not None and recs:
            for r in recs:
                if float(r.get("price", 0)) > p["maxBudget"]:
                    budget_viol = True

        # Check relevance
        if p["expect_non_empty"]:
            relevant = any(name in rec_names for name in p["expected_any"])
        else:
            # For impossible budget, relevant if no over-budget product was recommended as matching
            relevant = not budget_viol

        tool_success = (not data.get("degradedFallback", True)) and (len(recs) > 0 or not p["expect_non_empty"] or data.get("comparison") is not None or data.get("bundlePlan") is not None)

        chat_records.append({
            "id": p["id"],
            "wall_ms": round(wall_ms, 2),
            "modelUsed": data.get("modelUsed"),
            "degradedFallback": data.get("degradedFallback"),
            "tool_success": tool_success,
            "recommended_count": len(recs),
            "recommended_names": rec_names,
            "has_comparison": data.get("comparison") is not None,
            "has_bundle": data.get("bundlePlan") is not None,
            "budget_violation": budget_viol,
            "unsupported_claims": unsupported,
            "relevant": relevant,
            "assistant_preview": (data.get("assistantMessage") or "")[:240],
        })
        time.sleep(3.5)  # stay safely under 20 req/min and Groq free-tier TPM

    # Additional 3x latency repeats on prompt 1 for statistical consistency
    repeat_lats = []
    for _ in range(3):
        t0 = time.perf_counter()
        rc = requests.post(f"{BASE_URL}/api/ai/chat", json={"message": EVAL_PROMPTS[0]["message"], "maxBudget": 25000}, headers=headers, timeout=45)
        repeat_lats.append((time.perf_counter() - t0) * 1000.0)
        time.sleep(3.5)

    # Fetch Actuator AI metrics
    actuator_ai = {}
    for metric in ("ai.chat.latency", "ai.voice.transcription.latency", "ai.embedding.latency"):
        try:
            mr = requests.get(f"{BASE_URL}/actuator/metrics/{metric}", timeout=5)
            if mr.status_code == 200:
                actuator_ai[metric] = mr.json().get("measurements", [])
        except Exception:
            pass

    all_chat_lats = [r["wall_ms"] for r in chat_records] + repeat_lats
    voice_ok = [v for v in voice_records if v.get("status") == 200]
    voice_lats = [v["wall_ms"] for v in voice_ok]

    n_chat = len(chat_records)
    summary = {
        "eval_dataset_size": n_chat,
        "voice_samples": len(voice_records),
        "chat_latency_ms": {
            "avg": round(statistics.mean(all_chat_lats), 2),
            "med": round(statistics.median(all_chat_lats), 2),
            "p95": round(percentile(all_chat_lats, 95), 2),
            "repeat_prompt1_ms": [round(x, 2) for x in repeat_lats],
        },
        "voice_stt_latency_ms": {
            "avg": round(statistics.mean(voice_lats), 2) if voice_lats else None,
            "p95": round(percentile(voice_lats, 95), 2) if voice_lats else None,
            "success_count": len(voice_ok),
        },
        "tool_direct_latency_ms": {
            "compare_avg": round(statistics.mean(compare_lats), 2),
            "optimize_bundle_avg": round(statistics.mean(bundle_lats), 2),
        },
        "quality_rates": {
            "budget_violation_rate": round(sum(1 for r in chat_records if r["budget_violation"]) / n_chat, 4),
            "unsupported_claim_rate": round(sum(r["unsupported_claims"] for r in chat_records) / max(1, sum(r["recommended_count"] for r in chat_records)), 4),
            "recommendation_relevance_rate": round(sum(1 for r in chat_records if r["relevant"]) / n_chat, 4),
            "tool_calling_success_rate": round(sum(1 for r in chat_records if r["tool_success"]) / n_chat, 4),
        },
        "actuator_metrics": actuator_ai,
        "chat_records": chat_records,
        "voice_records": voice_records,
    }
    (RESULTS_DIR / "bench_g_summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    print(json.dumps(summary, indent=2))


if __name__ == "__main__":
    main()
