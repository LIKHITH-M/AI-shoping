# 🚀 Complete Production & Cloud Deployment Guide

This guide explains how to deploy the **Intelligent AI E-Commerce Platform** (Polyglot Persistence + Spring AI + Hybrid Search + Event-Driven Outbox) to **free-tier cloud infrastructure**:

- **Frontend:** Vercel (`frontend/` React 18 + Vite 5)
- **Backend REST API:** Render (Docker Web Service via `backend/Dockerfile`, Java 21 + Spring Boot `3.4.5` + Spring AI `1.1.0`)
- **Transactional + Vector DB:** Neon PostgreSQL (`pgvector` enabled)
- **Document Store:** MongoDB Atlas `M0` Free Tier (`product_catalog`, `mongo_outbox_events`, `ai_conversations`)
- **Object Storage:** Cloudflare R2 (Free `10 GB`, S3-compatible) or Supabase Storage (S3 API) — replaces local Docker SeaweedFS with zero Java code changes
- **Cache (Optional):** Upstash Redis / Redis Cloud (`30 MB` free) or `CACHE_TYPE=simple` in-memory fallback
- **AI Inference & Embeddings:** Groq Cloud (`openai/gpt-oss-20b` chat + `whisper-large-v3-turbo` STT) + Google Gemini (`gemini-embedding-001`)
- **Event Streaming (Optional):** Aiven Apache Kafka (`SASL_SSL`) or `KAFKA_ENABLED=false` initially
- **Observability:** Grafana Cloud + Prometheus scraping `/actuator/prometheus`

---

## 🌐 Production Architecture

```
                  ┌────────────────────────┐
                  │      User Browser      │
                  │  (Text + Voice Audio)  │
                  └───────────┬────────────┘
                              │ HTTPS + JWT
                              ▼
                  ┌────────────────────────┐
                  │   Vercel (Frontend)    │
                  │    React 18 + Vite 5   │
                  └───────────┬────────────┘
                              │ REST API (/api/*)
                              ▼
                  ┌────────────────────────┐      Groq API (Chat + Whisper STT)
                  │   Render (Backend)     ├───────────────────────────────────▶ Groq Cloud
                  │  Spring Boot + AI 1.1  ├───────────────────────────────────▶ Google Gemini API
                  └─┬───┬─────┬─────┬────┬─┘      Gemini Embeddings (768d)
                    │   │     │     │    │
       ┌────────────┘   │     │     │    └──────────────────┐
       │ JDBC+pgvector  │     │     │ AWS S3 SDK v2         │ SASL_SSL (Optional)
       ▼                ▼     ▼     ▼                       ▼
┌─────────────┐  ┌──────────┐ ┌───────────┐         ┌──────────────┐
│    Neon     │  │ MongoDB  │ │Cloudflare │         │ Aiven Kafka  │
│ PostgreSQL  │  │ Atlas M0 │ │ R2 / S3   │         │(or disabled) │
│ + pgvector  │  └──────────┘ └───────────┘         └──────────────┘
└─────────────┘                     ▲
       │ Upstash / Redis            │ Metrics Scrape
       ▼ (or CACHE_TYPE=simple)     ▼
┌─────────────┐             ┌───────────────┐
│   Redis     │             │ Grafana Cloud │
└─────────────┘             └───────────────┘
```

---

## ⚠️ Important Cloud Compatibility Notes (Before Deploying)

1. **Dynamic `PORT` on Render:** [application.properties](backend/src/main/resources/application.properties) currently binds `server.port=${SERVER_PORT:8081}`. In Render, explicitly set `SERVER_PORT=8081` (or set `PORT` and `SERVER_PORT` to match your Render Web Service port).
2. **Free-Tier `512 MB` RAM on Render:** Set `JAVA_TOOL_OPTIONS=-XX:+UseSerialGC -Xss512k -Xmx320m` in Render environment variables so the JVM stays comfortably under Render's `512 MB` container limit.
3. **Production Profile Security (`SPRING_PROFILES_ACTIVE=prod`):** Always set `SPRING_PROFILES_ACTIVE=prod` (and `MANUAL_CHECKOUT_ENABLED=false`) in production so `PAY_MANUAL_*` test checkouts are blocked (`403 Forbidden`) and real Razorpay signature verification is enforced.
4. **Cloud Redis Auth / TLS:** [application.properties](backend/src/main/resources/application.properties) currently maps `REDIS_HOST` and `REDIS_PORT`. If your managed Redis requires TLS/password (`rediss://...`), either set `CACHE_TYPE=simple` initially or extend `application.properties` with `spring.data.redis.url=${REDIS_URL:}`.

---

## 📋 Step-by-Step Deployment

### Phase 1 — Neon PostgreSQL + `pgvector`

1. Create a free project on [neon.tech](https://neon.tech) (PostgreSQL 16+).
2. Copy the JDBC connection details:
   - `SPRING_DATASOURCE_URL`: `jdbc:postgresql://<your-neon-host>/<db>?sslmode=require`
   - `SPRING_DATASOURCE_USERNAME`: *(your Neon role)*
   - `SPRING_DATASOURCE_PASSWORD`: *(your Neon password)*
3. Neon supports `pgvector` natively. On backend startup, [PostgresPolyglotInitializer.java](backend/src/main/java/com/likhith/ecomproj/config/PostgresPolyglotInitializer.java) executes [schema.sql](backend/src/main/resources/db/postgres/schema.sql) automatically (`CREATE EXTENSION IF NOT EXISTS vector`, `product_search_projection` + GIN FTS index, `product_embeddings` + HNSW index, and `customer_preference_profiles`).

---

### Phase 2 — MongoDB Atlas (`M0` Free Tier)

1. Create a free `M0` cluster on [mongodb.com/atlas](https://www.mongodb.com/atlas).
2. Create a database user (`ecom_mongo` + strong password) and allow Render egress IPs (or `0.0.0.0/0` in Network Access if using dynamic Render IPs, secured by Atlas TLS + SCRAM auth).
3. Copy the SRV URI:
   `MONGODB_URI=mongodb+srv://<user>:<password>@<cluster>.mongodb.net/ecom_catalog?retryWrites=true&w=majority`
4. On boot, [MongoCatalogConfig.java](backend/src/main/java/com/likhith/ecomproj/config/MongoCatalogConfig.java) creates schema validation (`$jsonSchema`) and the `attributes.$**` wildcard index on `product_catalog`.

---

### Phase 3 — S3-Compatible Object Storage (Cloudflare R2 or Supabase S3)

`SeaweedFsStorageService` uses AWS S3 SDK v2 with path-style addressing (`SEAWEEDFS_S3_ENDPOINT`, `SEAWEEDFS_ACCESS_KEY`, `SEAWEEDFS_SECRET_KEY`, `SEAWEEDFS_BUCKET`, `SEAWEEDFS_REGION`), so any S3-compatible provider works without code changes:

1. Create a bucket named `ecom-product-media` in **Cloudflare R2** (10 GB free) or **Supabase Storage (S3 compatibility)**.
2. Create an S3 API access key pair and set:
   - `SEAWEEDFS_ENABLED=true`
   - `SEAWEEDFS_S3_ENDPOINT=https://<account-id>.r2.cloudflarestorage.com` *(or Supabase S3 endpoint)*
   - `SEAWEEDFS_REGION=auto` *(or your bucket region)*
   - `SEAWEEDFS_BUCKET=ecom-product-media`
   - `SEAWEEDFS_ACCESS_KEY` / `SEAWEEDFS_SECRET_KEY`

---

### Phase 4 — AI API Keys (Groq + Google Gemini)

1. **Groq Console ([console.groq.com](https://console.groq.com)):** Generate a free-tier API key (`GROQ_API_KEY`). Used for Spring AI chat tool calling (`openai/gpt-oss-20b`) and voice transcription (`whisper-large-v3-turbo`).
2. **Google AI Studio ([aistudio.google.com](https://aistudio.google.com)):** Generate a Gemini API key (`GEMINI_API_KEY`). Used for `gemini-embedding-001` (`768` dimensions).
3. *(Optional)* **OpenRouter:** Set `OPENROUTER_ENABLED=true`, `OPENROUTER_API_KEY`, and a `:free` model suffix only. Paid non-`:free` OpenRouter models are rejected by [SpringAiConfig.java](backend/src/main/java/com/likhith/ecomproj/config/SpringAiConfig.java).

---

### Phase 5 — Optional Managed Kafka (Aiven Kafka Free Tier)

If you want asynchronous Kafka order emails and catalog/behavior streaming in cloud:

1. Create a free Apache Kafka service on [aiven.io](https://aiven.io) (`SASL_SSL`, `SCRAM-SHA-256`).
2. Create topics: `order-events`, `catalog-events`, `customer-behavior-events` (plus `.DLT` counterparts if auto-create is off).
3. Note [backend/Dockerfile](backend/Dockerfile) already bundles `backend/aiven-ca.pem` into `/app/truststore.jks` so SSL handshakes succeed with Aiven.
4. *(Or start simpler with `KAFKA_ENABLED=false` — checkout stock decrement remains atomic via PostgreSQL `StockReservationService` and `OrderService`.)*

---

### Phase 6 — Backend Deployment (Render Docker Web Service)

1. Sign in to [dashboard.render.com](https://dashboard.render.com) → **New +** → **Web Service** → select repository `LIKHITH-M/AI-shoping`.
2. Configure:
   - **Runtime:** `Docker`
   - **Root Directory:** `backend`
   - **Instance Type:** `Free`
3. Set Environment Variables (never commit these to Git):

| Variable | Example / Description |
|---|---|
| `SPRING_PROFILES_ACTIVE` | `prod` |
| `SERVER_PORT` | `8081` |
| `JAVA_TOOL_OPTIONS` | `-XX:+UseSerialGC -Xss512k -Xmx320m` |
| `FRONTEND_URL` | `https://<your-vercel-domain>.vercel.app,http://localhost:5173` |
| `JWT_SECRET` | Strong random Base64 secret (`>= 256` bits) |
| `MANUAL_CHECKOUT_ENABLED` | `false` |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://ep-xxxx.neon.tech/neondb?sslmode=require` |
| `SPRING_DATASOURCE_USERNAME` | *(Neon username)* |
| `SPRING_DATASOURCE_PASSWORD` | *(Neon password)* |
| `SPRING_DATASOURCE_DRIVER` | `org.postgresql.Driver` |
| `SPRING_JPA_HIBERNATE_DDL_AUTO` | `update` |
| `MONGODB_ENABLED` | `true` |
| `MONGODB_URI` | `mongodb+srv://...` |
| `SEAWEEDFS_ENABLED` | `true` |
| `SEAWEEDFS_S3_ENDPOINT` | `https://<your-r2-or-s3-endpoint>` |
| `SEAWEEDFS_ACCESS_KEY` / `SEAWEEDFS_SECRET_KEY` | *(S3 credentials)* |
| `SEAWEEDFS_BUCKET` / `SEAWEEDFS_REGION` | `ecom-product-media` / `auto` or `us-east-1` |
| `CACHE_TYPE` | `simple` *(or `redis` with `REDIS_HOST` / `REDIS_PORT`)* |
| `KAFKA_ENABLED` | `false` *(or `true` with `KAFKA_BOOTSTRAP_SERVERS`, `KAFKA_SECURITY_PROTOCOL=SASL_SSL`, `KAFKA_SASL_MECHANISM=SCRAM-SHA-256`, `KAFKA_SASL_JAAS_CONFIG`)* |
| `AI_SHOPPING_ENABLED` | `true` |
| `GROQ_API_KEY` | *(Groq API key)* |
| `GEMINI_API_KEY` | *(Gemini API key)* |
| `RAZORPAY_API_KEY` / `RAZORPAY_API_SECRET` / `RAZORPAY_WEBHOOK_SECRET` | *(Razorpay keys)* |
| `RESEND_API_KEY` / `RESEND_FROM_EMAIL` / `RESEND_TEST_RECIPIENT` | *(Resend email config)* |

4. Deploy and verify:
   `GET https://<your-render-service>.onrender.com/actuator/health` → `{"status":"UP"}`

---

### Phase 7 — Frontend Deployment (Vercel)

1. Import `LIKHITH-M/AI-shoping` on [vercel.com](https://vercel.com).
2. Configure:
   - **Framework Preset:** `Vite`
   - **Root Directory:** `frontend`
   - **Build Command:** `npm run build`
   - **Output Directory:** `dist`
3. Set Environment Variable:
   - `VITE_API_URL` = `https://<your-render-service>.onrender.com/api`
4. [frontend/vercel.json](frontend/vercel.json) handles client-side SPA routing (`/` , `/ai-shop`, `/cart`, `/admin/*`).
5. Copy the deployed Vercel URL into Render's `FRONTEND_URL` so CORS allows browser requests.

---

### Phase 8 — Seed Admin Account & Build Initial Embeddings

1. Register a user in the deployed frontend `/login`.
2. In Neon's SQL Editor, promote that user:
   ```sql
   UPDATE users SET role = 'ADMIN' WHERE username = 'YOUR_USERNAME';
   ```
3. Log out and log back in to access `/admin`, add/migrate products, and run:
   ```bash
   POST https://<your-render-service>.onrender.com/api/admin/embeddings/reindex?force=false
   ```

---

### Phase 9 — Cloud Monitoring (Grafana Cloud + Prometheus)

1. Connect Grafana Cloud Prometheus scraper to `https://<your-render-service>.onrender.com/actuator/prometheus`.
2. Import dashboards: community Spring Boot (`11378`) plus your custom metrics (`outbox.pending.count`, `outbox.failed.count`, `stock.reservations.active`, `ai.chat.latency`, `ai.voice.transcription.latency`) defined in [infra/monitoring/grafana/dashboards/ecom-ai-observability.json](infra/monitoring/grafana/dashboards/ecom-ai-observability.json).

---

## 🔒 Production Security Checklist

- ✅ `.env` is gitignored and never pushed to GitHub.
- ✅ `SPRING_PROFILES_ACTIVE=prod` disables manual checkout (`PAY_MANUAL_*` rejected with `403`).
- ✅ Tool arguments and `SecurityContextHolder` identities are validated server-side; prompts/retrieved descriptions are delimiter-isolated against prompt injection.
- ✅ Voice audio temp files are deleted right after transcription (`VoiceTranscriptionService`).
