# Complete Steps to Run & Verify the AI E-Commerce Platform

This guide covers running the upgraded **Polyglot Persistence + Spring AI** platform locally on Windows (optimized for **16 GB RAM** using Docker Compose profiles) and verifying all tests and benchmarks.

---

## Prerequisites

| Tool | Check Command | Required For |
|---|---|---|
| **Java 21 JDK** | `java -version` | Spring Boot backend (`3.4.5`) + Spring AI (`1.1.0`) |
| **Maven Wrapper** | `.\mvnw.cmd -v` (in `backend/`) | Backend build & 54 JUnit/Mockito tests |
| **Node.js 20+ & npm** | `node -v`, `npm -v` | React frontend + Playwright E2E tests |
| **Docker Desktop** | `docker --version` | PostgreSQL+pgvector, MongoDB, Redis, SeaweedFS, optional Kafka/Spark/Grafana |
| **Python 3.10+** | `python --version` | Catalog migration script (`scripts/migrate_catalog_polyglot.py`) & `analytics/` |

---

## Step 1: Configure `.env`

Copy the template and fill in your API keys (`GROQ_API_KEY`, `GEMINI_API_KEY`, optional Razorpay/Resend keys):

```powershell
copy .env.example .env
```

Default dedicated Docker host ports in `.env` and `docker-compose.yml` (chosen to avoid collisions with local `5432`/`6379`/`27017` services):

| Service | Host Port | Credentials / DB |
|---|---|---|
| **PostgreSQL + `pgvector`** (`ecom-postgres`) | `5433` | DB `ecom_proj`, user `ecom_user`, pass `ecom_dev_pass` |
| **Redis 7** (`ecom-redis`) | `6380` | No auth in local dev |
| **MongoDB 7.0** (`ecom-mongodb`) | `27018` | DB `ecom_catalog`, user `ecom_mongo`, pass `ecom_mongo_pass` (`authSource=admin`) |
| **SeaweedFS S3** (`ecom-seaweedfs`) | `8333` (S3), `8888`, `9333` | Bucket `ecom-product-media` |

---

## Step 2: Start Infrastructure (Resource-Aware Docker Profiles)

### Lightweight Polyglot Mode (Recommended Default — without Kafka/Spark)

```powershell
docker compose --profile core --profile polyglot up -d
```

Verify containers are healthy:

```powershell
docker ps --filter "name=ecom-" --format "table {{.Names}}\t{{.Status}}\t{{.Ports}}"
```

### Full Event-Driven Mode (Add Kafka KRaft + Monitoring)

```powershell
docker compose --profile core --profile polyglot --profile kafka --profile monitoring up -d
```

And set `KAFKA_ENABLED=true` in `.env` (or `$env:KAFKA_ENABLED="true"` before running the backend).

---

## Step 3: Run Backend Tests (Isolated H2 Profile)

All 54 automated backend tests run offline in isolation without requiring live Docker containers:

```powershell
cd backend
.\mvnw.cmd test
cd ..
```

Expected: `Tests run: 54, Failures: 0, Errors: 0, Skipped: 0` (`BUILD SUCCESS`).

---

## Step 4: Start the Spring Boot Backend

```powershell
cd backend
.\mvnw.cmd spring-boot:run
```

On startup:
- [EcomProjApplication.java](backend/src/main/java/com/likhith/ecomproj/EcomProjApplication.java) normalizes Windows legacy timezone `Asia/Calcutta` → `Asia/Kolkata` so PostgreSQL 16 accepts JDBC connections.
- [PostgresPolyglotInitializer.java](backend/src/main/java/com/likhith/ecomproj/config/PostgresPolyglotInitializer.java) creates `pgvector` extension, `product_search_projection` (GIN FTS), `product_embeddings` (HNSW `vector(768)`), and `customer_preference_profiles`.
- [MongoCatalogConfig.java](backend/src/main/java/com/likhith/ecomproj/config/MongoCatalogConfig.java) configures `$jsonSchema` validation and wildcard index `attributes.$**` on `product_catalog`.

Verify health:
- `GET http://localhost:8081/actuator/health` → `{"status":"UP"}`
- `GET http://localhost:8081/actuator/prometheus` → Micrometer + custom AI/outbox/reservation metrics
- `GET http://localhost:8081/api/products` → JSON product summaries

---

## Step 5: Start the React Frontend

```powershell
cd frontend
npm install   # first time only
npm run dev
```

Open `http://localhost:5173`.

---

## Step 6: Promote an Admin User & Seed Catalog

1. Register a normal account at `http://localhost:5173/login`.
2. Grant `ADMIN` access in `ecom-postgres` (keep `'ADMIN'`, not `'ROLE_ADMIN'`, because [MyUserDetailsService.java](backend/src/main/java/com/likhith/ecomproj/service/MyUserDetailsService.java) prepends `ROLE_`):
   ```powershell
   docker exec -it ecom-postgres psql -U ecom_user -d ecom_proj -c "UPDATE users SET role = 'ADMIN' WHERE username = 'YOUR_USERNAME';"
   ```
3. Log out and log back in, then open `/admin` to add products with category-specific specs and images.
4. *(If migrating legacy SQL products/images to MongoDB + SeaweedFS)*:
   ```powershell
   python scripts/migrate_catalog_polyglot.py --api-base http://localhost:8081/api --admin-user YOUR_ADMIN --admin-password YOUR_PASS
   ```
5. Build/update semantic embeddings (Admin API):
   `POST http://localhost:8081/api/admin/embeddings/reindex?force=false`

---

## Step 7: Verify AI Shopping, Voice & Hybrid Search

1. Navigate to **`/ai-shop`** in the Navbar (your JWT session & shopping cart stay synced with Traditional Mode `/`).
2. Try natural-language prompts:
   - `"Find me a laptop under 60000 for coding"`
   - `"Build a programming desk setup under 10000"`
   - `"Compare products 1 and 2"`
3. Click the **Microphone** button to test `MediaRecorder` → Groq `whisper-large-v3-turbo` transcription review → AI query.
4. Confirm any AI-proposed cart item explicitly in the UI before it modifies `cart_items`.

---

## Step 8: Run Frontend Playwright E2E, Analytics Benchmarks & Load Tests

### Playwright E2E Tests

```powershell
cd frontend
npx playwright install --with-deps   # first time only
npx playwright test --reporter=list
cd ..
```

Expected: `4 passed` (`frontend/e2e/checkout.spec.js`).

### Data Processing & PySpark Benchmark (`analytics/`)

```powershell
python analytics/benchmark_pipeline.py
```

Recorded local baseline (`analytics/output/benchmark_results.json`):
- `1,000` events: `25.82 ms` (`38,723.82 events/sec`)
- `10,000` events: `110.18 ms` (`90,759.59 events/sec`)
- `50,000` events: `364.15 ms` (`137,305.19 events/sec`)

To run distributed Spark batch/streaming jobs on demand:

```powershell
docker compose --profile analytics up -d
```

### Load Testing & Monitoring

- **Node checkout latency check:** `node benchmark.js`
- **k6 concurrency test:** `k6 run k6-script.js`
- **Grafana (`http://localhost:3000`, `admin`/`admin`) & Prometheus (`http://localhost:9090`):** started automatically via `--profile monitoring` (provisioned dashboard at `infra/monitoring/grafana/dashboards/ecom-ai-observability.json`).
