# 🛒 Intelligent AI E-Commerce Platform

![Build Status](https://github.com/LIKHITH-M/AI-shoping/actions/workflows/ci.yml/badge.svg)
![Java](https://img.shields.io/badge/Java-21-orange?style=flat-square&logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.4.5-6DB33F?style=flat-square&logo=springboot&logoColor=white)
![Spring AI](https://img.shields.io/badge/Spring_AI-1.1.0-6DB33F?style=flat-square)
![React](https://img.shields.io/badge/React-18-61DAFB?style=flat-square&logo=react&logoColor=black)

A full-stack e-commerce web application combining **Traditional Shopping** and **AI-Powered Shopping (Text + Voice)** with **Polyglot Persistence**, **Event-Driven Order Processing**, and **Real-Time Observability**.

---

## 🎯 Project Objective

The objective of this project is to build a production-grade e-commerce platform that solves three real-world engineering challenges:

1. **Make shopping conversational and accurate without LLM hallucinations:** Customers can search, compare products, optimize multi-item budgets, and shop by voice using **Groq LLM + Whisper STT** and **Google Gemini embeddings**, while every price, stock count, and recommendation is strictly grounded against live database records.
2. **Use the right database for each workload (Polyglot Persistence):** Store transactions and vector embeddings in **PostgreSQL + `pgvector`**, dynamic product specifications and chat histories in **MongoDB**, product images in **SeaweedFS (S3)**, and hot catalog reads in **Redis**.
3. **Guarantee reliability under concurrency and failures:** Prevent overselling with atomic stock reservations and optimistic locking, keep services decoupled with the **Transactional Outbox + Apache Kafka**, and degrade gracefully to deterministic hybrid search or DB fallback whenever external AI/cache services are unavailable.

---

## ✨ Key Features

- **Dual Shopping Modes (Shared Cart & JWT Auth):** Switch seamlessly between **Traditional Shop** (`/`) and **AI Shop** (`/ai-shop`) with light/dark mode support.
- **AI & Voice Shopping:** Natural-language product discovery, browser `MediaRecorder` voice queries (Groq Whisper STT), side-by-side product comparisons, deterministic budget bundle optimization, explicit cart confirmation prompts, and automatic cross-model / tool-free RAG failover.
- **Built-In Catalog Seeder:** Automatically seeds 5 categories (`Laptops`, `Mobile`, `Headphones`, `Clothing`, `Electronics`) and 25 products with bundled images and specifications on first startup.
- **Admin Dashboard:** Manage categories, products (with dynamic MongoDB category specs), users, orders, and polyglot catalog migration/reconciliation.
- **Safe Checkout & Notifications:** Server-side price calculation, Razorpay payment signature & webhook verification, dev-only manual checkout isolation, and asynchronous order confirmation emails via **Kafka + Resend**.

---

## 🧰 Tools & Tech Stack

| Layer | Technologies & Tools |
| :--- | :--- |
| **Frontend** | **React 18**, **Vite 5**, **React Router DOM 6**, **Axios**, **Bootstrap 5.3** (Light/Dark theme), **Bootstrap Icons**, Browser **`MediaRecorder` API** |
| **Backend & Security** | **Java 21**, **Spring Boot 3.4.5**, **Spring AI 1.1.0**, **Spring Security**, **JJWT (`0.12.6`)**, **BCrypt**, **Spring Data JPA / MongoDB / Redis**, **Spring Kafka** |
| **Databases & Storage** | **PostgreSQL 16 + `pgvector`** (ACID orders/stock, HNSW vector search, GIN full-text search), **MongoDB 7.0** (catalog specs & AI conversations), **Redis 7** (cache-aside), **SeaweedFS** (S3-compatible media via **AWS S3 SDK v2**), **H2** (in-memory tests) |
| **AI & Voice** | **Groq Cloud** (`openai/gpt-oss-20b`, `openai/gpt-oss-120b`, `qwen/qwen3.8-27b`, `whisper-large-v3-turbo`), **Google Gemini** (`gemini-embedding-001`, 768-dim), optional **OpenRouter** (`:free` fallback) |
| **Payments & Email** | **Razorpay Java SDK (`1.4.8`)** (checkout & webhook verification), **Resend HTTP Email API** (order confirmation emails) |
| **Streaming & Analytics** | **Apache Kafka 3.8.0 (KRaft)** (Transactional Outbox, idempotent consumers, `.DLT` recovery), **Python 3**, **Apache Spark / PySpark 3.5.3** (`analytics/`) |
| **Testing & Load** | **JUnit 5**, **Mockito**, **Playwright** (Chromium E2E), **k6** (`k6-script.js`), **GitHub Actions CI** |
| **Monitoring & Infra** | **Docker & Docker Compose** (profiled services), **Spring Boot Actuator**, **Micrometer Prometheus**, **Grafana** (pre-provisioned observability dashboard) |

---

## 🏗️ Simple Architecture Overview

```text
  Browser (React 18 + Vite + Bootstrap 5.3 + MediaRecorder)
         │
         ▼  REST + JWT
  Spring Boot 3.4.5 + Spring AI 1.1.0 (Java 21)
    ├── AI & Search ──▶ Groq Chat / Whisper STT + Google Gemini Embeddings
    ├── Core & Vector ─▶ PostgreSQL 16 + pgvector (Orders, Stock, FTS, Embeddings)
    ├── Catalog & Chat ─▶ MongoDB 7.0 (Dynamic Specs, AI Sessions)
    ├── Media & Cache ──▶ SeaweedFS S3 (Images) + Redis 7 (Cache-Aside)
    ├── Async Events ───▶ Outbox ──▶ Apache Kafka ──▶ Inventory / Catalog / Resend Email
    └── Monitoring ─────▶ /actuator/prometheus ──▶ Prometheus ──▶ Grafana Dashboard
```

---

## 🚀 Quick Start (Local Development)

### 1. Configure Environment
```powershell
copy .env.example .env
# Add your keys in .env (JWT_SECRET, GROQ_API_KEY, GEMINI_API_KEY, RESEND_API_KEY, etc.)
```

### 2. Start Infrastructure (Docker Compose Profiles)
```powershell
# Core DB + Cache (PostgreSQL + pgvector, Redis) and Polyglot Stores (MongoDB, SeaweedFS)
docker compose --profile core --profile polyglot up -d

# Optional: Kafka event streaming and Prometheus + Grafana monitoring
docker compose --profile kafka --profile monitoring up -d
```

### 3. Run Backend & Frontend
```powershell
# Terminal 1 — Backend (http://localhost:8081)
cd backend
.\mvnw.cmd spring-boot:run

# Terminal 2 — Frontend (http://localhost:5173)
cd frontend
npm install
npm run dev
```

*Optional — Promote a registered user to `ADMIN`:*
```powershell
docker exec -it ecom-postgres psql -U ecom_user -d ecom_proj -c "UPDATE users SET role = 'ADMIN' WHERE username = 'YOUR_USERNAME';"
```

### 4. Monitoring URLs (when `--profile monitoring` is running)
- **App Health & Metrics:** `http://localhost:8081/actuator/health` & `http://localhost:8081/actuator/prometheus`
- **Prometheus:** `http://localhost:9090`
- **Grafana:** `http://localhost:3000` (default: `admin` / `admin`)

---

## 🧪 Tests & Benchmarks

- **Backend Unit & Integration Suite:** `cd backend; .\mvnw.cmd test` — **55/55 tests passing** (concurrency, stock reservations, checkout security, SeaweedFS, hybrid search, AI isolation, Kafka idempotency, catalog seeder).
- **Frontend E2E Suite:** `cd frontend; npx playwright test` — **4/4 Playwright tests passing** ([checkout.spec.js](frontend/e2e/checkout.spec.js)).
- **Analytics Benchmark (`python analytics/benchmark_pipeline.py`):**
  - `1,000` events: `22.15 ms` (`45,143.87 events/sec`)
  - `10,000` events: `88.62 ms` (`112,837.65 events/sec`)
  - `50,000` events: `261.39 ms` (`191,286.59 events/sec`)

---

## ☁️ Cloud Deployment Targets

| Component | Local (Docker / Dev) | Cloud Free-Tier Target |
| :--- | :--- | :--- |
| **Frontend** | Vite Dev Server (`:5173`) | **Vercel** (`frontend/vercel.json`) |
| **Backend** | Spring Boot (`:8081`) | **Render** (`backend/Dockerfile`) |
| **PostgreSQL + Vector** | `ecom-postgres` (`:5433`) | **Neon PostgreSQL** (`pgvector`) |
| **MongoDB** | `ecom-mongodb` (`:27018`) | **MongoDB Atlas** (`M0`) |
| **Object Storage** | `ecom-seaweedfs` (`:8333`) | **Cloudflare R2** / **Supabase S3** |
| **Redis Cache** | `ecom-redis` (`:6380`) | **Upstash Redis** |
| **Kafka** | `ecom-kafka` (`:9092`) | **Aiven for Apache Kafka** |
