# 🛒 Intelligent AI E-Commerce Platform (Polyglot Persistence + Spring AI + Kafka + Spark)

![Build Status](https://github.com/LIKHITH-M/AI-shoping/actions/workflows/ci.yml/badge.svg)
![Java](https://img.shields.io/badge/Java-21-orange?style=flat-square&logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.4.5-6DB33F?style=flat-square&logo=springboot&logoColor=white)
![Spring AI](https://img.shields.io/badge/Spring_AI-1.1.0-6DB33F?style=flat-square)
![React](https://img.shields.io/badge/React-18-61DAFB?style=flat-square&logo=react&logoColor=black)

An upgraded full-stack e-commerce platform supporting **Traditional Shopping** and **AI Shopping** (text + voice), **Polyglot Persistence** (PostgreSQL + `pgvector`, MongoDB Community, Redis, SeaweedFS), **Cloud Free-Tier AI APIs** (Groq `openai/gpt-oss-20b` / `openai/gpt-oss-120b` / `qwen/qwen3.8-27b`, Groq `whisper-large-v3-turbo`, Google Gemini `gemini-embedding-001`), **Kafka Event-Driven Synchronization**, and **PySpark Personalization Analytics**.

---

## ✨ Key Capabilities
- **Dual Shopping Modes (Shared Cart & JWT Session):** Seamless switcher between Traditional Shop (`/`) and AI Shop (`/ai-shop`) with voice input (`MediaRecorder` → Groq Whisper STT), verified product cards, side-by-side comparison, explicit cart confirmation, and deterministic budget bundle optimization.
- **Polyglot Persistence:**
  - **PostgreSQL + `pgvector`:** Authoritative users, orders, carts, pricing, stock + TTL `stock_reservations`, transactional outbox, FTS `tsvector` projections, `768`-dim `product_embeddings` (HNSW cosine index), and customer preference profiles.
  - **MongoDB Community:** Authoritative product descriptions, schema-validated dynamic category attributes (`Laptop`, `Clothing`, `Headphones`, etc.), SeaweedFS media references, `mongo_outbox_events`, and isolated `ai_conversations`.
  - **SeaweedFS (S3 API):** Validated product image storage (MIME & payload safety checks, orphan cleanup) preserving `/api/product/{id}/image`.
  - **Redis:** Cache-aside product, query embedding, preference profile, and trending caches with graceful DB fallback.
- **Reliability & Security:** Atomic conditional stock reservation/decrement preventing concurrent overselling, non-prod `PAY_MANUAL_*` isolation (`403` in `prod`), server-side Razorpay verification, prompt-injection delimiters, tool identity binding via `SecurityContextHolder`, per-user AI/Voice rate limiting, and PII stripping.
- **Documentation:** See [DEPLOYMENT_GUIDE.md](DEPLOYMENT_GUIDE.md), [RUN_STEPS.md](RUN_STEPS.md), [PROJECT_DOCUMENTATION.md](PROJECT_DOCUMENTATION.md), [REDIS_INTEGRATION_GUIDE.md](REDIS_INTEGRATION_GUIDE.md), [EMAIL_SETUP.md](EMAIL_SETUP.md), [docs/ADR.md](docs/ADR.md), [docs/API_REFERENCE.md](docs/API_REFERENCE.md), and [docs/RUNBOOK_MIGRATION_ROLLBACK.md](docs/RUNBOOK_MIGRATION_ROLLBACK.md).

---

## 🚀 Resource-Aware Local Setup (16 GB RAM)

Start only the Docker Compose profiles you need (zero local AI model containers):

```powershell
# 1. Copy environment template and set your keys (GROQ_API_KEY, GEMINI_API_KEY, JWT_SECRET, etc.)
copy .env.example .env

# 2. Core transactional DB (PostgreSQL + pgvector) and Redis
docker compose --profile core up -d

# 3. Add MongoDB Community and SeaweedFS object storage
docker compose --profile core --profile polyglot up -d

# 4. Optional: Apache Kafka (KRaft) and Prometheus/Grafana monitoring
docker compose --profile kafka --profile monitoring up -d

# 5. Start Spring Boot backend & React frontend
cd backend; .\mvnw.cmd spring-boot:run
cd frontend; npm install; npm run dev
```

---

## 📊 Verified Evaluation & Benchmark Results
- **Backend Automated Test Suite:** **54 tests** across 15 test suites (`.\mvnw.cmd test`) covering concurrency/overselling, stock reservation expiry, manual checkout isolation, SeaweedFS validation & migration, hybrid search, budget optimization, AI cross-user isolation, out-of-order Kafka sync, personalization privacy opt-out, and retrieval quality (`Precision=1.00`, `NDCG@3=1.000`, `BudgetViolationRate=0.00`, `UnsupportedClaimRate=0.00`).
- **Frontend E2E Suite:** **4 tests** passing in Playwright (`frontend/e2e/checkout.spec.js`).
- **Baseline Data Pipeline Benchmark (`analytics/benchmark_pipeline.py`):**
  - 1,000 events: `25.82 ms` (`38,723.82 events/sec`)
  - 10,000 events: `110.18 ms` (`90,759.59 events/sec`)
  - 50,000 events: `364.15 ms` (`137,305.19 events/sec`)
  - PySpark (`analytics/spark_pipeline.py`) is isolated under the on-demand `analytics` Docker profile for distributed historical replays, Structured Streaming windowing, and FP-Growth mining.

---

## 🌐 Cloud Deployment Target Architecture

Full free-tier cloud deployment steps (including Render JVM tuning, Neon `pgvector`, MongoDB Atlas `M0`, Cloudflare R2 / Supabase S3, and Vercel) are documented in [DEPLOYMENT_GUIDE.md](DEPLOYMENT_GUIDE.md).

| Component | Local Dev (Docker Profile / Tool) | Cloud Free-Tier Option |
|:---|:---|:---|
| **Frontend Web App** | React 18 + Vite 5 (`http://localhost:5173`) | **Vercel** ([frontend/vercel.json](frontend/vercel.json)) |
| **Backend REST + AI API** | Java 21 + Spring Boot `3.4.5` + Spring AI `1.1.0` (`:8081`) | **Render** Docker Web Service ([backend/Dockerfile](backend/Dockerfile)) |
| **Transactional & Vector DB** | `ecom-postgres` (`pgvector/pgvector:pg16`, port `5433`) | **Neon PostgreSQL** (`pgvector` native) |
| **Document Catalog & Chat Store** | `ecom-mongodb` (`mongo:7.0`, port `27018`) | **MongoDB Atlas** `M0` Free Cluster |
| **Object Storage (Images)** | `ecom-seaweedfs` (S3 API, port `8333`) | **Cloudflare R2** / **Supabase Storage S3** |
| **Cache-Aside Store** | `ecom-redis` (`redis:7-alpine`, port `6380`) | **Upstash Redis** or `CACHE_TYPE=simple` fallback |
| **LLM & Speech-to-Text** | **Groq Cloud** (`openai/gpt-oss-20b`, `whisper-large-v3-turbo`) | **Groq Cloud** (+ optional `:free` OpenRouter fallback) |
| **Vector Embeddings** | **Google Gemini** (`gemini-embedding-001`, 768 dims) | **Google Gemini API** |
| **Event Streaming & Analytics** | `ecom-kafka` (`:9092`), `ecom-spark` (on-demand), Prometheus/Grafana | **Aiven Kafka** (`SASL_SSL`) / **Grafana Cloud** |

---

## 🏗️ Architecture Overview

```
┌─────────────────────────────────────────────────────────────────────────────────────────┐
│                                   CLIENT (Browser)                                      │
│                          React 18 + Vite 5 + Bootstrap 5                                │
│                                                                                         │
│   Traditional Shop (/) │ Product (/product/:id) │ Cart (/cart) │ AI Shop (/ai-shop)    │
│   Admin Panel (/admin/*) with CategoryAttributesEditor         │ MediaRecorder Voice   │
└──────────────────────────────────────────┬──────────────────────────────────────────────┘
                                           │ HTTPS REST + JWT (Axios Interceptor)
┌──────────────────────────────────────────▼──────────────────────────────────────────────┐
│                     SPRING BOOT 3.4.5 + SPRING AI 1.1.0 (Java 21)                       │
│                                                                                         │
│  SecurityConfig + JwtFilter + CorrelationIdFilter + AiRateLimiterService               │
│  Controllers: Auth, Product, Search, AiShopping, BehaviorEvent, Cart, Payment,         │
│               Webhook, Order, AdminCatalog, AdminCategory, AdminUser                    │
│  Services:                                                                              │
│   ├─ AiShoppingService + AiShoppingTools (9 verified @Tool methods)                    │
│   ├─ VoiceTranscriptionService ───────────────────────────▶ Groq Whisper STT API       │
│   ├─ AiShoppingService (ChatClient + Prompt Injection Guard) ▶ Groq Chat / OpenRouter  │
│   ├─ EmbeddingService (768-dim, SHA-256 content hash) ────▶ Google Gemini Embedding    │
│   ├─ HybridSearchService (FTS + pgvector HNSW + RRF + BudgetOptimizationService)       │
│   ├─ CatalogDocumentService + CatalogMigrationService + SeaweedFsStorageService        │
│   └─ OrderService + StockReservationService + OutboxPublisher + MongoOutboxPublisher   │
└───────┬──────────────────────────┬─────────────────────┬──────────────────────┬─────────┘
        │                          │                     │                      │
┌───────▼───────────┐     ┌────────▼────────┐   ┌────────▼────────┐    ┌────────▼────────┐
│ PostgreSQL +      │     │ MongoDB 7.0     │   │ SeaweedFS S3    │    │ Apache Kafka    │
│ pgvector (HNSW)   │     │ Community       │   │ Object Storage  │    │ (KRaft, Optional│
│ • users, orders   │     │ • product_      │   │ • Product media │    │  + .DLT topics) │
│ • product (price, │     │   catalog       │   │   buckets       │    │ • order-events  │
│   stock, FTS)     │     │   ($jsonSchema  │   └─────────────────┘    │ • catalog-events│
│ • product_        │     │   + attributes  │                          │ • customer-     │
│   embeddings      │     │   wildcard idx) │   ┌─────────────────┐    │   behavior-     │
│ • stock_          │     │ • mongo_outbox_ │   │ Redis 7         │    │   events        │
│   reservations    │     │   events        │   │ Cache-Aside     │    └────────┬────────┘
│ • outbox_events   │     │ • ai_           │   │ (Graceful DB    │             │
│ • processed_events│     │   conversations │   │  fallback)      │    ┌────────▼────────┐
│ • customer_       │     └─────────────────┘   └─────────────────┘    │ PySpark / Python│
│   preference_     │                                                  │ Analytics +     │
│   profiles        │                                                  │ Prometheus/     │
└───────────────────┘                                                  │ Grafana         │
                                                                       └─────────────────┘
```

---

## ⚙️ Tech Stack

### Backend
- **Java 21** & **Spring Boot 3.4.5** (`EcomProjApplication` with Windows `Asia/Calcutta` → `Asia/Kolkata` JDBC normalization)
- **Spring AI 1.1.0** (`spring-ai-starter-model-openai` for Groq/OpenRouter chat, `spring-ai-starter-model-google-genai-embedding` for Gemini embeddings, `okhttp-bom:4.12.0` aligned cleanly with Razorpay SDK)
- **Spring Security + JJWT (`0.12.6`) + BCrypt (`12`)**
- **PostgreSQL 16 + `pgvector` (`HNSW` + GIN Full-Text Search `tsvector`)**
- **Spring Data MongoDB (`product_catalog`, `mongo_outbox_events`, `ai_conversations`)**
- **AWS S3 SDK v2 (`2.29.52`)** for SeaweedFS / Cloudflare R2 / Supabase S3 media
- **Spring Data Redis** (cache-aside product lists, details, query embeddings, preference profiles, and trending products)
- **Spring Kafka** (Transactional Outbox + idempotent `processed_events` + `.DLT` dead-letter recovery)
- **Spring Boot Actuator + Micrometer Prometheus** (`/actuator/health`, `/actuator/prometheus`)
- **Razorpay Java SDK (`1.4.8`)** & **Resend HTTP Email API**

### Frontend
- **React 18** + **Vite 5** + **React Router DOM 6** + **Axios** (JWT interceptor) + **Bootstrap 5**
- Browser **`MediaRecorder` API** (`AiShop.jsx`) for voice recording sent to Groq Whisper STT
- **Playwright** E2E test suite (`frontend/e2e/checkout.spec.js`)

### Analytics & Benchmarks (`analytics/`)
- Single-process Python baseline (`analytics/baseline_pipeline.py`) & benchmarking harness (`analytics/benchmark_pipeline.py`)
- Distributed Apache Spark + PySpark batch & Structured Streaming pipeline (`analytics/spark_pipeline.py`)

---

## 📁 Project Structure

```text
AI Shoping/
├── backend/                                        # Spring Boot 3.4.5 + Spring AI 1.1.0 API
│   ├── src/main/java/com/likhith/ecomproj/
│   │   ├── config/                                 # AiProperties, SpringAiConfig, MongoCatalogConfig,
│   │   │                                           # PostgresPolyglotInitializer, RedisConfig,
│   │   │                                           # KafkaConfig, SecurityConfig, ObservabilityMetricsBinder
│   │   ├── controller/                             # Auth, Product, Search, AiShopping, BehaviorEvent,
│   │   │                                           # Cart, Payment, Webhook, Order, Admin* controllers
│   │   ├── dto/                                    # AiChatRequest, AiShoppingResponse, HybridSearch*, etc.
│   │   ├── model/ & model/mongo/                   # JPA entities + MongoDB documents
│   │   ├── repo/ & repo/mongo/                     # PostgreSQL JPA & MongoDB repositories
│   │   └── service/                                # AI, Voice, Embeddings, HybridSearch, Polyglot sync,
│   │                                               # Reservations, Outbox, Order, RazorPay, Resend
│   ├── src/main/resources/
│   │   ├── application.properties                  # Core config (imports optional root .env)
│   │   ├── application-dev.properties              # Dev profile defaults (5433/6380/27018/8333)
│   │   ├── application-prod.properties             # Strict prod security (manual checkout off)
│   │   └── db/postgres/schema.sql                  # pgvector extension, FTS, HNSW, preference tables
│   ├── src/test/java/                              # 54 JUnit 5 + Mockito tests across 15 suites
│   ├── Dockerfile & aiven-ca.pem
│   └── pom.xml
├── frontend/                                       # React 18 + Vite 5 SPA
│   ├── src/components/                             # Home, Product, Cart, AiShop, CategoryAttributesEditor,
│   │                                               # AddProduct, UpdateProduct, admin/*
│   ├── e2e/checkout.spec.js                        # Playwright E2E suite (4 specs)
│   └── vercel.json
├── analytics/                                      # Synthetic dataset, baseline Python & PySpark pipelines
├── infra/                                          # pgvector init SQL, SeaweedFS s3.json, Grafana provisioning
├── docs/                                           # ADR.md, API_REFERENCE.md, RUNBOOK_MIGRATION_ROLLBACK.md
├── scripts/migrate_catalog_polyglot.py             # Legacy SQL catalog & image migration CLI
├── docker-compose.yml                              # Profiled dev stack (core, polyglot, kafka, analytics, monitoring)
├── docker-compose.monitoring.yml                   # Standalone monitoring stack
├── .env.example                                    # Safe environment variable template
├── DEPLOYMENT_GUIDE.md                             # Cloud deployment guide (Vercel/Render/Neon/Atlas/R2)
├── RUN_STEPS.md                                    # Step-by-step local run & verification guide
├── EMAIL_SETUP.md                                  # Resend & diagnostic SMTP configuration
├── PROJECT_DOCUMENTATION.md                        # Deep architectural & API reference manual
└── REDIS_INTEGRATION_GUIDE.md                      # Complete Redis polyglot caching guide
```

---

## 🔌 API & Frontend Quick Reference

* Full REST endpoint reference (Auth, Privacy, Polyglot Catalog, Hybrid Search, AI Chat/Voice/Bundle, Behavior Events, Cart, Checkout, Admin Migration/Reindex): see [docs/API_REFERENCE.md](docs/API_REFERENCE.md).
* Frontend routes: `/login` (public), `/` (`Home`), `/product/:id` (`Product`), `/cart` (`Cart`), `/ai-shop` (`AiShop`), `/admin/*` (`AdminDashboard` + `categories`/`products`/`users`/`orders`), `/add_product`, `/product/update/:id`.

---

## 🛠️ Quick Setup Commands

```powershell
# 1. Configure secrets/env (uses ports 5433, 6380, 27018, 8333)
copy .env.example .env

# 2. Start PostgreSQL+pgvector, Redis, MongoDB, SeaweedFS
docker compose --profile core --profile polyglot up -d

# 3. Run backend tests (54 tests) & start API (:8081)
cd backend; .\mvnw.cmd test; .\mvnw.cmd spring-boot:run

# 4. Start frontend (:5173)
cd frontend; npm install; npm run dev

# 5. Promote a registered user to ADMIN in Docker PostgreSQL
docker exec -it ecom-postgres psql -U ecom_user -d ecom_proj -c "UPDATE users SET role = 'ADMIN' WHERE username = 'YOUR_USERNAME';"
```

For full walkthroughs (Kafka mode, catalog migration, PySpark analytics, Playwright, k6), see [RUN_STEPS.md](RUN_STEPS.md) and [docs/RUNBOOK_MIGRATION_ROLLBACK.md](docs/RUNBOOK_MIGRATION_ROLLBACK.md).

---

## 📄 License

This project is licensed under the MIT License — see the [LICENSE](LICENSE) file for details.
