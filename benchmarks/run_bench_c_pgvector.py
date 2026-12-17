#!/usr/bin/env python3
"""
Benchmark C: PostgreSQL FTS vs pgvector Semantic Search vs Hybrid RRF
Measures:
1. External Gemini embedding API latency (uncached) vs DB search latency
2. Retrieval quality (Precision@3, Precision@5, Recall@5, MRR, NDCG@3, NDCG@5) across 10 curated queries
3. Vector search latency & EXPLAIN ANALYZE execution time WITH HNSW vs WITHOUT HNSW across catalog sizes (25, 1k, 10k, 25k)
4. FTS (GIN) execution time across catalog sizes (25, 1k, 10k, 25k)
"""
import json
import math
import os
import random
import re
import statistics
import time
from pathlib import Path

import numpy as np
import psycopg2
import requests

BASE_URL = "http://localhost:8081"
RESULTS_DIR = Path("benchmarks/results/bench_c")
RESULTS_DIR.mkdir(parents=True, exist_ok=True)


def load_env():
    env = {}
    for line in Path(".env").read_text(encoding="utf-8").splitlines():
        s = line.strip()
        if s and not s.startswith("#") and "=" in s:
            k, v = s.split("=", 1)
            env[k.strip()] = v.strip()
    return env


def get_pg_conn():
    return psycopg2.connect(
        host="localhost",
        port=5433,
        dbname="ecom_bench",
        user="ecom_user",
        password="ecom_dev_pass",
    )


def embed_gemini_rest(text: str, api_key: str, model: str = "gemini-embedding-001", dims: int = 768):
    url = f"https://generativelanguage.googleapis.com/v1beta/models/{model}:embedContent?key={api_key}"
    payload = {
        "model": f"models/{model}",
        "content": {"parts": [{"text": text}]},
        "outputDimensionality": dims,
    }
    t0 = time.perf_counter()
    resp = requests.post(url, json=payload, timeout=20)
    elapsed_ms = (time.perf_counter() - t0) * 1000.0
    resp.raise_for_status()
    values = resp.json()["embedding"]["values"]
    return values, elapsed_ms


def vector_literal(vec):
    return "[" + ",".join(f"{float(x):.6f}" for x in vec) + "]"


def parse_explain_exec_ms(plan_rows):
    exec_ms = None
    plan_ms = None
    plan_text = "\n".join(r[0] for r in plan_rows)
    for r in plan_rows:
        line = r[0]
        m1 = re.search(r"Execution Time:\s*([0-9.]+)\s*ms", line)
        if m1:
            exec_ms = float(m1.group(1))
        m2 = re.search(r"Planning Time:\s*([0-9.]+)\s*ms", line)
        if m2:
            plan_ms = float(m2.group(1))
    uses_hnsw = "idx_bench_vec_hnsw" in plan_text or "Index Scan" in plan_text
    uses_seq = "Seq Scan" in plan_text
    return exec_ms, plan_ms, uses_hnsw, uses_seq


def ir_metrics(ranked_ids, relevant_ids, k):
    top_k = ranked_ids[:k]
    rel_set = set(relevant_ids)
    hits = [1 if pid in rel_set else 0 for pid in top_k]
    precision = sum(hits) / k
    recall = sum(hits) / max(1, len(rel_set))
    rr = 0.0
    for idx, pid in enumerate(ranked_ids):
        if pid in rel_set:
            rr = 1.0 / (idx + 1)
            break
    dcg = sum(h / math.log2(i + 2) for i, h in enumerate(hits))
    ideal_hits = [1] * min(k, len(rel_set))
    idcg = sum(h / math.log2(i + 2) for i, h in enumerate(ideal_hits))
    ndcg = dcg / idcg if idcg > 0 else 0.0
    return {"precision": precision, "recall": recall, "rr": rr, "ndcg": ndcg}


def eval_retrieval_quality(conn, env):
    eval_cfg = json.loads(Path("benchmarks/eval_queries_pgvector.json").read_text(encoding="utf-8"))
    queries = eval_cfg["queries"]
    cur = conn.cursor()
    cur.execute("SELECT id, name FROM product")
    name_to_id = {name: pid for pid, name in cur.fetchall()}

    # Pre-embed all queries via Gemini REST (measuring exact external embedding latency)
    gemini_key = env["GEMINI_API_KEY"]
    emb_latencies = []
    query_vecs = {}
    for q in queries:
        vec, ms = embed_gemini_rest(q["query"], gemini_key)
        query_vecs[q["id"]] = vec
        emb_latencies.append(ms)
        time.sleep(0.15)  # gentle on free-tier rate limit

    methods = ("fts_only", "vector_only", "hybrid_rrf", "api_hybrid_warm")
    per_method = {m: [] for m in methods}
    latencies = {m: [] for m in methods}
    explain_times = {"fts_only": [], "vector_only": []}

    # Warm-up query
    requests.get(f"{BASE_URL}/api/products/hybrid-search", params={"query": "laptop", "limit": 5}, timeout=15)

    for q in queries:
        rel_ids = [name_to_id[n] for n in q["relevant_names"] if n in name_to_id]
        qvec_lit = vector_literal(query_vecs[q["id"]])

        # 1. FTS only (3 trials)
        fts_t = []
        fts_ids = []
        for _ in range(3):
            t0 = time.perf_counter()
            cur.execute(
                """
                SELECT product_id FROM product_search_projection
                WHERE search_tsv @@ websearch_to_tsquery('english', %s)
                ORDER BY ts_rank(search_tsv, websearch_to_tsquery('english', %s)) DESC
                LIMIT 10
                """,
                (q["query"], q["query"]),
            )
            fts_ids = [r[0] for r in cur.fetchall()]
            fts_t.append((time.perf_counter() - t0) * 1000.0)
        latencies["fts_only"].append(statistics.mean(fts_t))
        cur.execute(
            "EXPLAIN ANALYZE SELECT product_id FROM product_search_projection WHERE search_tsv @@ websearch_to_tsquery('english', %s) ORDER BY ts_rank(search_tsv, websearch_to_tsquery('english', %s)) DESC LIMIT 10",
            (q["query"], q["query"]),
        )
        ex_ms, _, _, _ = parse_explain_exec_ms(cur.fetchall())
        if ex_ms is not None:
            explain_times["fts_only"].append(ex_ms)

        # 2. Vector only (3 trials)
        vec_t = []
        vec_ids = []
        for _ in range(3):
            t0 = time.perf_counter()
            cur.execute(
                """
                SELECT pe.product_id
                FROM product_embeddings pe
                JOIN product p ON p.id = pe.product_id
                WHERE p.available = true AND p.stock_quantity > 0
                ORDER BY pe.embedding <=> %s::vector
                LIMIT 10
                """,
                (qvec_lit,),
            )
            vec_ids = [r[0] for r in cur.fetchall()]
            vec_t.append((time.perf_counter() - t0) * 1000.0)
        latencies["vector_only"].append(statistics.mean(vec_t))
        cur.execute(
            "EXPLAIN ANALYZE SELECT pe.product_id FROM product_embeddings pe JOIN product p ON p.id = pe.product_id WHERE p.available = true AND p.stock_quantity > 0 ORDER BY pe.embedding <=> %s::vector LIMIT 10",
            (qvec_lit,),
        )
        ex_ms, _, _, _ = parse_explain_exec_ms(cur.fetchall())
        if ex_ms is not None:
            explain_times["vector_only"].append(ex_ms)

        # 3. Hybrid RRF (exact RRF formula from HybridSearchService: k=60)
        t0 = time.perf_counter()
        cur.execute(
            """
            SELECT product_id FROM product_search_projection
            WHERE search_tsv @@ websearch_to_tsquery('english', %s)
            ORDER BY ts_rank(search_tsv, websearch_to_tsquery('english', %s)) DESC
            LIMIT 30
            """,
            (q["query"], q["query"]),
        )
        kw_pool = [r[0] for r in cur.fetchall()]
        cur.execute(
            """
            SELECT pe.product_id
            FROM product_embeddings pe
            JOIN product p ON p.id = pe.product_id
            WHERE p.available = true AND p.stock_quantity > 0
            ORDER BY pe.embedding <=> %s::vector
            LIMIT 30
            """,
            (qvec_lit,),
        )
        vec_pool = [r[0] for r in cur.fetchall()]
        scores = {}
        for idx, pid in enumerate(kw_pool):
            scores[pid] = scores.get(pid, 0.0) + 1.0 / (60.0 + idx + 1)
        for idx, pid in enumerate(vec_pool):
            scores[pid] = scores.get(pid, 0.0) + 1.0 / (60.0 + idx + 1)
        rrf_ids = [pid for pid, _ in sorted(scores.items(), key=lambda x: x[1], reverse=True)][:10]
        latencies["hybrid_rrf"].append((time.perf_counter() - t0) * 1000.0)

        # 4. Live Spring Boot /api/products/hybrid-search (1 cold/embedding call + 3 warm Redis-cached-embedding calls)
        requests.get(f"{BASE_URL}/api/products/hybrid-search", params={"query": q["query"], "limit": 10}, timeout=20)
        api_t = []
        api_ids = []
        for _ in range(3):
            ta = time.perf_counter()
            r_api = requests.get(f"{BASE_URL}/api/products/hybrid-search", params={"query": q["query"], "limit": 10}, timeout=20)
            api_t.append((time.perf_counter() - ta) * 1000.0)
            api_ids = [item["product"]["id"] for item in r_api.json()]
        latencies["api_hybrid_warm"].append(statistics.mean(api_t))

        for m, ids in (("fts_only", fts_ids), ("vector_only", vec_ids), ("hybrid_rrf", rrf_ids), ("api_hybrid_warm", api_ids)):
            m3 = ir_metrics(ids, rel_ids, 3)
            m5 = ir_metrics(ids, rel_ids, 5)
            per_method[m].append({
                "query_id": q["id"],
                "type": q["type"],
                "p3": m3["precision"],
                "p5": m5["precision"],
                "r5": m5["recall"],
                "mrr": m5["rr"],
                "ndcg3": m3["ndcg"],
                "ndcg5": m5["ndcg"],
            })

    summary = {}
    for m, rows in per_method.items():
        summary[m] = {
            "precision_at_3": round(statistics.mean(r["p3"] for r in rows), 4),
            "precision_at_5": round(statistics.mean(r["p5"] for r in rows), 4),
            "recall_at_5": round(statistics.mean(r["r5"] for r in rows), 4),
            "mrr": round(statistics.mean(r["mrr"] for r in rows), 4),
            "ndcg_at_3": round(statistics.mean(r["ndcg3"] for r in rows), 4),
            "ndcg_at_5": round(statistics.mean(r["ndcg5"] for r in rows), 4),
            "avg_latency_ms": round(statistics.mean(latencies[m]), 3),
            "p95_latency_ms": round(sorted(latencies[m])[max(0, int(len(latencies[m]) * 0.95) - 1)], 3),
        }
    return {
        "num_queries": len(queries),
        "gemini_embedding_api_ms": {
            "avg": round(statistics.mean(emb_latencies), 2),
            "min": round(min(emb_latencies), 2),
            "max": round(max(emb_latencies), 2),
            "p95": round(sorted(emb_latencies)[max(0, int(len(emb_latencies) * 0.95) - 1)], 2),
        },
        "explain_exec_avg_ms": {k: round(statistics.mean(v), 3) if v else None for k, v in explain_times.items()},
        "methods": summary,
    }


def benchmark_scale_hnsw_and_fts(conn):
    cur = conn.cursor()
    sizes = [25, 1000, 10000, 25000]
    rng = np.random.default_rng(42)
    sample_words = [
        "laptop", "gaming", "ultrabook", "oled", "wireless", "noise", "cancelling",
        "headphones", "smartphone", "camera", "keyboard", "mechanical", "monitor",
        "cotton", "shirt", "sweater", "blazer", "battery", "processor", "portable"
    ]
    py_rng = random.Random(42)

    # Generate 20 normalized query vectors once
    q_vecs = rng.normal(size=(20, 768)).astype(np.float32)
    q_vecs /= np.linalg.norm(q_vecs, axis=1, keepdims=True)
    q_lits = [vector_literal(v) for v in q_vecs]
    q_words = ["laptop gaming oled", "wireless noise headphones", "mechanical keyboard", "cotton shirt", "camera battery"]

    scale_results = []
    for n in sizes:
        cur.execute("DROP TABLE IF EXISTS bench_vec_scale;")
        cur.execute("DROP TABLE IF EXISTS bench_fts_scale;")
        cur.execute("CREATE TABLE bench_vec_scale (id INT PRIMARY KEY, embedding vector(768) NOT NULL);")
        cur.execute("CREATE TABLE bench_fts_scale (id INT PRIMARY KEY, search_tsv tsvector NOT NULL);")
        conn.commit()

        # Batch insert N synthetic vectors + tsvector rows
        batch_size = 1000
        for start_id in range(1, n + 1, batch_size):
            end_id = min(n, start_id + batch_size - 1)
            cnt = end_id - start_id + 1
            vecs = rng.normal(size=(cnt, 768)).astype(np.float32)
            vecs /= np.linalg.norm(vecs, axis=1, keepdims=True)
            vec_args = [(start_id + idx, vector_literal(vecs[idx])) for idx in range(cnt)]
            cur.executemany("INSERT INTO bench_vec_scale (id, embedding) VALUES (%s, %s::vector)", vec_args)

            fts_args = []
            for idx in range(cnt):
                txt = " ".join(py_rng.choices(sample_words, k=8))
                fts_args.append((start_id + idx, txt))
            cur.executemany("INSERT INTO bench_fts_scale (id, search_tsv) VALUES (%s, to_tsvector('english', %s))", fts_args)
        conn.commit()

        # 1. Vector WITHOUT HNSW (pure sequential scan) - 3 runs x 20 queries + warmup
        for ql in q_lits[:5]:
            cur.execute("SELECT id FROM bench_vec_scale ORDER BY embedding <=> %s::vector LIMIT 10", (ql,))
            cur.fetchall()

        no_idx_runs = []
        no_idx_explain_ms = []
        for _ in range(3):
            t_list = []
            for ql in q_lits:
                t0 = time.perf_counter()
                cur.execute("SELECT id FROM bench_vec_scale ORDER BY embedding <=> %s::vector LIMIT 10", (ql,))
                cur.fetchall()
                t_list.append((time.perf_counter() - t0) * 1000.0)
            no_idx_runs.append(statistics.mean(t_list))
        cur.execute("EXPLAIN ANALYZE SELECT id FROM bench_vec_scale ORDER BY embedding <=> %s::vector LIMIT 10", (q_lits[0],))
        ex_no_idx, _, _, seq_flag = parse_explain_exec_ms(cur.fetchall())
        no_idx_explain_ms.append(ex_no_idx)

        # 2. Build HNSW index (m=16, ef_construction=64) matching schema.sql
        t_idx0 = time.perf_counter()
        cur.execute("CREATE INDEX idx_bench_vec_hnsw ON bench_vec_scale USING hnsw (embedding vector_cosine_ops) WITH (m = 16, ef_construction = 64);")
        cur.execute("CREATE INDEX idx_bench_fts_gin ON bench_fts_scale USING GIN (search_tsv);")
        cur.execute("ANALYZE bench_vec_scale;")
        cur.execute("ANALYZE bench_fts_scale;")
        conn.commit()
        index_build_ms = (time.perf_counter() - t_idx0) * 1000.0

        # Force planner to test HNSW even at small sizes if needed; also check natural planner
        cur.execute("SET LOCAL enable_seqscan = off;")
        for ql in q_lits[:5]:
            cur.execute("SELECT id FROM bench_vec_scale ORDER BY embedding <=> %s::vector LIMIT 10", (ql,))
            cur.fetchall()

        hnsw_runs = []
        for _ in range(3):
            t_list = []
            for ql in q_lits:
                t0 = time.perf_counter()
                cur.execute("SELECT id FROM bench_vec_scale ORDER BY embedding <=> %s::vector LIMIT 10", (ql,))
                cur.fetchall()
                t_list.append((time.perf_counter() - t0) * 1000.0)
            hnsw_runs.append(statistics.mean(t_list))
        cur.execute("EXPLAIN ANALYZE SELECT id FROM bench_vec_scale ORDER BY embedding <=> %s::vector LIMIT 10", (q_lits[0],))
        ex_hnsw, _, hnsw_flag, _ = parse_explain_exec_ms(cur.fetchall())
        conn.commit()  # resets SET LOCAL

        # 3. FTS GIN search across 3 runs x 15 queries
        fts_runs = []
        for _ in range(3):
            t_list = []
            for _r in range(3):
                for qw in q_words:
                    t0 = time.perf_counter()
                    cur.execute(
                        "SELECT id FROM bench_fts_scale WHERE search_tsv @@ websearch_to_tsquery('english', %s) ORDER BY ts_rank(search_tsv, websearch_to_tsquery('english', %s)) DESC LIMIT 10",
                        (qw, qw),
                    )
                    cur.fetchall()
                    t_list.append((time.perf_counter() - t0) * 1000.0)
            fts_runs.append(statistics.mean(t_list))
        cur.execute(
            "EXPLAIN ANALYZE SELECT id FROM bench_fts_scale WHERE search_tsv @@ websearch_to_tsquery('english', %s) ORDER BY ts_rank(search_tsv, websearch_to_tsquery('english', %s)) DESC LIMIT 10",
            (q_words[0], q_words[0]),
        )
        ex_fts, _, _, _ = parse_explain_exec_ms(cur.fetchall())

        no_hnsw_avg = statistics.mean(no_idx_runs)
        hnsw_avg = statistics.mean(hnsw_runs)
        speedup_pct = ((no_hnsw_avg - hnsw_avg) / no_hnsw_avg) * 100.0 if no_hnsw_avg > 0 else 0.0

        scale_results.append({
            "catalog_size": n,
            "index_build_ms": round(index_build_ms, 2),
            "vector_no_hnsw_avg_ms": round(no_hnsw_avg, 3),
            "vector_no_hnsw_runs_ms": [round(x, 3) for x in no_idx_runs],
            "vector_no_hnsw_explain_ms": ex_no_idx,
            "vector_no_hnsw_seq_scan": seq_flag,
            "vector_hnsw_avg_ms": round(hnsw_avg, 3),
            "vector_hnsw_runs_ms": [round(x, 3) for x in hnsw_runs],
            "vector_hnsw_explain_ms": ex_hnsw,
            "vector_hnsw_index_scan": hnsw_flag,
            "hnsw_latency_reduction_pct": round(speedup_pct, 2),
            "fts_gin_avg_ms": round(statistics.mean(fts_runs), 3),
            "fts_gin_explain_ms": ex_fts,
        })

    # Clean up temporary benchmark tables
    cur.execute("DROP TABLE IF EXISTS bench_vec_scale;")
    cur.execute("DROP TABLE IF EXISTS bench_fts_scale;")
    conn.commit()
    return scale_results


def main():
    env = load_env()
    conn = get_pg_conn()
    try:
        quality = eval_retrieval_quality(conn, env)
        scale = benchmark_scale_hnsw_and_fts(conn)
        out = {"retrieval_quality": quality, "catalog_scale_hnsw_vs_seq": scale}
        (RESULTS_DIR / "bench_c_summary.json").write_text(json.dumps(out, indent=2), encoding="utf-8")
        print(json.dumps(out, indent=2))
    finally:
        conn.close()


if __name__ == "__main__":
    main()
