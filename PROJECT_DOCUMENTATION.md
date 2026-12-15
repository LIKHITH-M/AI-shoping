# 🛒 Intelligent AI E-Commerce Platform — Comprehensive Project Documentation

---

## 1. Project Overview

### What Is This Project?
The **Intelligent AI E-Commerce Platform** is a full-stack retail system combining a **Traditional Storefront** and a **Conversational Voice + Text AI Shopping Assistant**. Built with **Java 21 + Spring Boot `3.4.5` + Spring AI `1.1.0`** on the backend and **React 18 + Vite 5** on the frontend, it implements **Polyglot Persistence** across **PostgreSQL (`pgvector`)**, **MongoDB Community**, **SeaweedFS (S3)**, and **Redis**, integrated with **Cloud Free-Tier AI APIs** (**Groq** chat & Whisper STT + **Google Gemini** embeddings), **Apache Kafka**, **PySpark**, and **Prometheus + Grafana**.

### Core Engineering Problems Solved
1. **Polyglot Separation Without Schema Sprawl:** PostgreSQL enforces strict ACID guarantees for users, orders, carts, prices, stock, and reservations (`stock_reservations`), while MongoDB stores schema-validated category-specific attributes (`Laptop`, `Clothing`, `Headphones`, etc.) and AI conversations, and SeaweedFS stores validated binary product media via S3 APIs.
2. **Overselling & Checkout Race Conditions:** `StockReservationService` places short-TTL reservations (`15` min default) on payment order creation backed by atomic conditional SQL decrements (`WHERE id = :id AND stock_quantity >= :qty`), preventing concurrent overselling regardless of whether Kafka is enabled.
3. **Grounded, Safe AI Shopping:** `AiShoppingService` + `AiShoppingTools` ground LLM responses strictly in verified PostgreSQL/MongoDB records via `HybridSearchService` (FTS + `pgvector` HNSW + Reciprocal Rank Fusion) and `BudgetOptimizationService`. Tools resolve identity solely from `SecurityContextHolder`, reject unverified price/stock fabrication, guard against prompt injection with explicit delimiters, rate-limit calls per user, and require explicit UI confirmation before mutating `cart_items`.
4. **Reliable Cross-Database Event Synchronization:** Dual outboxes (`OutboxEvent` in PostgreSQL and `MongoOutboxEvent` in MongoDB) publish idempotent events to Kafka with dead-letter recovery (`.DLT`), timestamp out-of-order protection, and on-demand catalog/image reconciliation (`CatalogMigrationService`).
5. **16 GB RAM Efficiency:** Uses Docker Compose profiles (`core`, `polyglot`, `kafka`, `analytics`, `monitoring`) and cloud free-tier AI APIs instead of heavy local LLM weights.

---

## 2. High-Level Architecture

```mermaid
flowchart TB
    Browser["Browser SPA (React 18 + Vite 5)\nTraditional Shop (/), AI Shop (/ai-shop), Voice MediaRecorder, Admin (/admin)"]
    API["Spring Boot 3.4.5 + Spring AI 1.1.0 (Port 8081)\nSecurityConfig, JwtFilter, CorrelationIdFilter, AiRateLimiterService"]

    Browser -->|"HTTPS REST + JWT"| API

    subgraph AI_Services["AI, Search & Speech Services"]
        AIChat["AiShoppingService & AiShoppingTools\n(9 @Tool functions, Prompt Guard)"]
        Voice["VoiceTranscriptionService\n(Temp file cleanup)"]
        Hybrid["HybridSearchService (RRF)\n& BudgetOptimizationService"]
        Emb["EmbeddingService\n(SHA-256 content hash, 768-dim)"]
    end

    API --> AI_Services
    AIChat -->|"OpenAI-compat API"| GroqChat["Groq Cloud LLM\n(openai/gpt-oss-20b + optional :free OpenRouter)"]
    Voice -->|"Multipart Audio"| GroqSTT["Groq Whisper STT\n(whisper-large-v3-turbo)"]
    Emb -->|"Google GenAI SDK"| Gemini["Google Gemini\n(gemini-embedding-001)"]

    subgraph Polyglot["Polyglot Persistence"]
        PG[("PostgreSQL 16 + pgvector\nusers, product, orders, cart_items,\nstock_reservations, outbox_events,\nproduct_search_projection (GIN),\nproduct_embeddings (HNSW),\ncustomer_preference_profiles")]
        Mongo[("MongoDB 7.0\nproduct_catalog ($jsonSchema + attributes.$**),\nmongo_outbox_events, ai_conversations")]
        S3[("SeaweedFS S3 (8333)\nProduct Media Objects")]
        Redis[("Redis 7 (6380)\nproducts, product, trending,\ncustomer_profile, query_emb")]
    end

    API --> PG
    API --> Mongo
    API --> S3
    API --> Redis

    subgraph Async["Async Streaming, Analytics & Monitoring"]
        Kafka["Apache Kafka (KRaft :9092)\norder-events, catalog-events, customer-behavior-events (+ .DLT)"]
        Analytics["analytics/ (Python Baseline & On-Demand PySpark)"]
        Mon["Prometheus (:9090) & Grafana (:3000)"]
    end

    PG -->|"OutboxPublisher"| Kafka
    Mongo -->|"MongoOutboxPublisher"| Kafka
    Kafka --> Analytics
    API -->|"/actuator/prometheus"| Mon
```

---

## 3. Complete User & Admin Journeys

1. **Authentication (`/login`):** Users register (`POST /api/auth/register`, always assigned role `USER`, hashed via `BCryptPasswordEncoder(12)`) or sign in (`POST /api/auth/login`) to obtain a signed HMAC-SHA256 JWT.
2. **Traditional Shopping (`/`, `/product/:id`, `/cart`):**
   - Browses lightweight `ProductSummaryDTO` cards (backed by Redis cache-aside) with category filters and keyword search.
   - Product details (`GET /api/product/{id}`) combine authoritative PostgreSQL price/stock with MongoDB descriptions, dynamic category `attributes`, and SeaweedFS media URLs.
   - Records anonymized view/search/cart events via `POST /api/events/behavior` (unless opted out in `/api/privacy/personalization`).
   - Adds to DB-persisted `cart_items`, creates server-priced Razorpay order (`POST /api/payments/create-order`, reserving stock atomically for `15` minutes), and completes verified checkout (`POST /api/orders/checkout`). (`PAY_MANUAL_*` is strictly blocked in `prod`.)
3. **AI Shopping & Voice Discovery (`/ai-shop`):**
   - Preserves the exact same JWT session and shopping cart as Traditional Mode.
   - Users type natural language queries (budget constraints, spec filters, comparisons, desk bundles) or click the **Microphone** button to record audio (`MediaRecorder` → `POST /api/ai/voice/transcribe` → user reviews/edits transcript → submits to `POST /api/ai/chat`).
   - Backend runs tool calls (`searchProducts`, `compareProducts`, `optimizeShoppingCart`, `getUserPreferences`, `addToCart`, etc.), attaches verified product cards/comparison matrix/bundle plan, and prompts the user to explicitly confirm cart additions (`POST /api/ai/cart/confirm`).
4. **Admin Operations (`/admin/*`, `/add_product`, `/product/update/:id`):**
   - Create/edit/delete categories and products with dynamic specs (`CategoryAttributesEditor.jsx`) and validated images uploaded to SeaweedFS.
   - Inspect users and orders, migrate legacy SQL data/images (`POST /api/admin/catalog/migrate`), reconcile cross-DB parity (`POST /api/admin/catalog/reconcile`), and rebuild `pgvector` embeddings (`POST /api/admin/embeddings/reindex`).

---

## 4. Page & Frontend Component Breakdown

| Route | Component | Access | Purpose |
|---|---|---|---|
| `/login` | `Login.jsx` | Public | User & Admin login / User registration |
| `/` | `Home.jsx` | `USER` | Product catalog grid, category filter, live keyword search |
| `/product/:id` | `Product.jsx` | `USER` | Product details with MongoDB category attributes, availability, Add to Cart |
| `/cart` | `Cart.jsx` & `CheckoutPopup.jsx` | `USER` | Persistent DB cart, quantity edits, Razorpay / non-prod manual checkout |
| `/ai-shop` | `AiShop.jsx` | `USER` | Conversational AI chat, voice recording/review, comparison table, bundle plan, cart confirm |
| `/admin` | `AdminDashboard.jsx` | `ADMIN` | Shell routing to `AdminCategories`, `AdminProducts`, `AdminUsers`, `AdminOrders` |
| `/add_product` | `AddProduct.jsx` + `CategoryAttributesEditor.jsx` | `ADMIN` | Add product with dynamic JSON specs & image upload |
| `/product/update/:id` | `UpdateProduct.jsx` + `CategoryAttributesEditor.jsx` | `ADMIN` | Edit product fields, dynamic specs & SeaweedFS image replacement |

Supporting modules: `frontend/src/Context/Context.jsx` (shared auth & cart state) and `frontend/src/axios.jsx` (JWT `Authorization` header injection & `401` redirect handling).

---

## 5. Backend Package Architecture

### `com.likhith.ecomproj.config`
- `AiProperties`: Binds `app.ai.*` (`enabled`, `groq.*`, `gemini.*`, `openrouter.*`, `rate-limit.*`).
- `SpringAiConfig`: Conditionally wires `groqChatModel` (`@Primary`), `groqChatClient`, `googleGenAiEmbeddingModel`, optional `openRouterFallbackChatModel` (`:free`-only enforcement), and `groqRestClient`. Keeps Traditional Shopping running cleanly when API keys are omitted.
- `MongoCatalogConfig`: Creates `$jsonSchema` validation and indexes (`productId` unique, `category`, `brand`, `WildcardIndex("attributes")` → `attributes.$**`) on `product_catalog`.
- `PostgresPolyglotInitializer`: Runs [schema.sql](backend/src/main/resources/db/postgres/schema.sql) when connected to PostgreSQL (cleanly stripping `--` SQL comments; skips cleanly on H2).
- `SeaweedFsProperties`: Binds `app.storage.seaweedfs.*` (`endpoint`, `access-key`, `secret-key`, `bucket`, `region`, `max-file-size-bytes`).
- `RedisConfig`: Configures isolated Jackson `ObjectMapper` caching, TTLs (`products`: 10m, `product`: 30m), `RedisTemplate`, and `CachingConfigurer` error fallback.
- `SecurityConfig` & `JwtFilter`: Stateless JWT auth, RBAC (`USER` / `ADMIN`), CORS origin allowlist, `BCryptPasswordEncoder(12)`.
- `KafkaConfig` & `KafkaConsumerConfig`: Producer/consumer setup with retry + `.DLT` dead-letter topics.
- `ObservabilityMetricsBinder`: Exposes `outbox.pending.count`, `outbox.failed.count`, and `stock.reservations.active` gauges on `/actuator/prometheus`.
- `CorrelationIdFilter` & `GlobalExceptionHandler`: `X-Correlation-ID` MDC logging and structured `ApiErrorResponse`.

### `com.likhith.ecomproj.controller`
- `AuthController` (`/api/auth`)
- `ProductController` (`/api/products`, `/api/product`)
- `SearchController` (`/api/products/hybrid-search`, `/api/products/trending`)
- `AiShoppingController` (`/api/ai/*`)
- `BehaviorEventController` (`/api/events/behavior`, `/api/privacy/personalization`, `/api/preferences/me`)
- `CartController` (`/api/cart`)
- `PaymentController` (`/api/payments`) & `WebhookController` (`/api/payments/webhook`)
- `OrderController` (`/api/orders`)
- `AdminCatalogController` (`/api/admin/catalog/*`, `/api/admin/embeddings/*`)
- `AdminCategoryController` (`/api/admin/categories`), `CategoryController` (`/api/categories`)
- `AdminUserController` (`/api/admin/users`)
- `TestEmailController` (`/api/test`, `ADMIN` diagnostic email)

*(Full endpoint signatures and parameters are documented in [docs/API_REFERENCE.md](docs/API_REFERENCE.md).)*

### `com.likhith.ecomproj.service`
- **AI & Search:** `AiShoppingService`, `AiShoppingTools`, `AiConversationService`, `AiRateLimiterService`, `VoiceTranscriptionService`, `EmbeddingService`, `HybridSearchService`, `ProductSearchProjectionService`, `BudgetOptimizationService`.
- **Polyglot Catalog & Sync:** `ProductService`, `CatalogDocumentService`, `SeaweedFsStorageService` (`MediaStorageService`), `CatalogMigrationService`, `CatalogSyncConsumer`, `MongoOutboxPublisher`, `OutboxPublisher`.
- **Personalization & Events:** `CustomerProfileService`, `TrendingService`.
- **Transactions, Auth & Notifications:** `OrderService`, `StockReservationService`, `CartService`, `RazorPayService`, `UserService`, `JwtService`, `MyUserDetailsService`, `CategoryService`, `ResendEmailService`, `OrderEventProducer`, `EmailNotificationConsumer`, `InventoryUpdateConsumer`.

---

## 6. Polyglot Database Schemas & Storage Layout

### A. PostgreSQL + `pgvector` (`ecom-postgres`)
- **JPA Entities:** `users` (`User`), `categories` (`Category`), `product` (`Product` with `@Version` optimistic lock and legacy `@Lob image_data`), `cart_items` (`CartItem`), `orders` (`OrderEntity` + order items), `stock_reservations` (`StockReservation` with `ACTIVE`/`CONFIRMED`/`RELEASED`/`EXPIRED`), `outbox_events` (`OutboxEvent`), `processed_events` (`ProcessedEvent`).
- **Polyglot SQL Tables ([schema.sql](backend/src/main/resources/db/postgres/schema.sql)):**
  - `product_search_projection`: Derived FTS table (`product_id`, `name`, `brand`, `category`, `description`, `attributes_text`, `price`, `available`, `stock_quantity`, `search_tsv tsvector`) indexed with `GIN (search_tsv)` and `(category, available, price)`.
  - `product_embeddings`: Derived vectors (`product_id`, `embedding_model`, `model_version`, `content_hash`, `embedding vector(768)`) indexed with `HNSW (embedding vector_cosine_ops)` (`m = 16`, `ef_construction = 64`).
  - `customer_preference_profiles`: Stores `username`, `pseudonymous_id`, `preferred_categories` (`JSONB`), `preferred_brands` (`JSONB`), spend min/avg/max, `recent_interests` (`JSONB`), `spec_preferences` (`JSONB`), `order_count`, `personalization_enabled`.

### B. MongoDB Community (`ecom-mongodb`)
- `product_catalog` (`ProductCatalogDocument`): `productId`, `name`, `brand`, `category`, `description`, dynamic `attributes` map, `metadata`, `media` (`SeaweedFS` object metadata), `schemaVersion`, validated by `$jsonSchema` and indexed by `productId` (unique), `category`, `brand`, and `attributes.$**`.
- `mongo_outbox_events` (`MongoOutboxEvent`): Durable MongoDB-side outbox for catalog mutations.
- `ai_conversations` (`AiConversationDocument`): Per-user isolated chat history & assistant responses.

### C. SeaweedFS S3 (`ecom-seaweedfs`)
- Bucket: `ecom-product-media` (configured via `infra/seaweedfs/s3.json`).
- Object keys: `products/{productId}/{uuid}.{ext}` with upload MIME allowlisting, payload checks, size cap (`5 MB` default), SHA-256 metadata, and orphan cleanup on product update/delete/reconciliation.

### D. Redis (`ecom-redis`)
- Cache keys: `products::all` (10m), `product::<id>` (30m), `trending::products` (5m), `customer_profile::<username>` (15m), `query_emb::<modelVersion>::<hash>` (30m).

---

## 7. Security, Reliability & Runtime Rules

- **Timezone Normalization:** [EcomProjApplication.java](backend/src/main/java/com/likhith/ecomproj/EcomProjApplication.java) remaps Windows JVM default `Asia/Calcutta` → `Asia/Kolkata` before boot so PostgreSQL 16 accepts JDBC connections.
- **OkHttp Alignment:** [pom.xml](backend/pom.xml) imports `com.squareup.okhttp3:okhttp-bom:4.12.0` so `razorpay-java:1.4.8` does not downgrade OkHttp to `3.10.0` and break `google-genai:1.17.0`.
- **Checkout Security:** Server recalculates cart totals from PostgreSQL; Razorpay HMAC-SHA256 signatures verified on checkout & webhooks; `PAY_MANUAL_*` rejected with `403 Forbidden` when `SPRING_PROFILES_ACTIVE=prod`.
- **AI Guardrails:** Tools bind strictly to `SecurityContextHolder`; user prompts & product attributes passed through delimiter blocks; PII never sent to embeddings or analytics; temporary voice files deleted immediately after Groq Whisper transcription.

---

## 8. Configuration Reference (`.env` / `application.properties`)

Root `.env` is imported automatically by `spring.config.import=optional:file:.env[.properties],optional:file:../.env[.properties]`:

| Category | Key Variables | Dev Default |
|---|---|---|
| **Server / Profile** | `SPRING_PROFILES_ACTIVE`, `SERVER_PORT`, `FRONTEND_URL`, `MANUAL_CHECKOUT_ENABLED` | `dev`, `8081`, `http://localhost:5173`, `true` |
| **PostgreSQL** | `POSTGRES_DB`, `POSTGRES_PORT`, `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | `ecom_proj`, `5433`, `ecom_user` |
| **MongoDB** | `MONGODB_ENABLED`, `MONGO_PORT`, `MONGODB_URI`, `MONGO_DB` | `true`, `27018`, `ecom_catalog` |
| **SeaweedFS S3** | `SEAWEEDFS_ENABLED`, `SEAWEEDFS_S3_ENDPOINT`, `SEAWEEDFS_ACCESS_KEY`, `SEAWEEDFS_SECRET_KEY`, `SEAWEEDFS_BUCKET` | `true`, `http://localhost:8333`, `ecom-product-media` |
| **Redis** | `REDIS_HOST`, `REDIS_PORT`, `CACHE_TYPE` | `localhost`, `6380`, `redis` |
| **Kafka** | `KAFKA_ENABLED`, `KAFKA_BOOTSTRAP_SERVERS` | `false`, `localhost:9092` |
| **AI Providers** | `AI_SHOPPING_ENABLED`, `GROQ_API_KEY`, `GROQ_CHAT_MODEL`, `GROQ_STT_MODEL`, `GEMINI_API_KEY`, `GEMINI_EMBEDDING_MODEL`, `GEMINI_EMBEDDING_DIMENSIONS`, `OPENROUTER_ENABLED`, `OPENROUTER_API_KEY`, `OPENROUTER_MODEL` | `openai/gpt-oss-20b`, `whisper-large-v3-turbo`, `gemini-embedding-001` (`768`) |
| **Security & Payments** | `JWT_SECRET`, `RAZORPAY_API_KEY`, `RAZORPAY_API_SECRET`, `RAZORPAY_WEBHOOK_SECRET` | Externalized in `.env` |
| **Frontend** | `VITE_API_URL` | `http://localhost:8081/api` |

---

## 9. Testing, Benchmarks & CI/CD

- **Backend (`cd backend; .\mvnw.cmd test`):** **54 tests across 15 suites** (`EcomProjApplicationTests`, `AiShoppingAndHybridSearchTest`, `CartServiceConcurrencyTest`, `CatalogSyncAndPersonalizationTest`, `CheckoutConcurrencyAndSecurityTest`, `EvaluationAndQualityMetricsTest`, `KafkaIdempotentConsumerTest`, `OrderEventProducerTest`, `OrderServiceIntegrationTest`, `PaymentSecurityAndVerificationTest`, `PolyglotCatalogAndMediaTest`, `ProductPerformanceTest`, `ProductServiceTest`, `ProductStockOptimisticLockingTest`, `UserServiceSecurityTest`).
- **Retrieval & AI Evaluation (`EvaluationAndQualityMetricsTest`):** Measured `Precision=1.00`, `NDCG@3=1.000`, `BudgetViolationRate=0.00`, `UnsupportedClaimRate=0.00`.
- **Frontend E2E (`cd frontend; npx playwright test`):** **4 specs** in [frontend/e2e/checkout.spec.js](frontend/e2e/checkout.spec.js).
- **Analytics Benchmark (`analytics/benchmark_pipeline.py`):**
  - `1,000` events: `25.82 ms` (`38,723.82 events/sec`)
  - `10,000` events: `110.18 ms` (`90,759.59 events/sec`)
  - `50,000` events: `364.15 ms` (`137,305.19 events/sec`)
  - PySpark (`analytics/spark_pipeline.py`) runs via `--profile analytics` for large distributed replays, Kafka Structured Streaming windowing, and FP-Growth mining.
- **Load & CI:** `benchmark.js`, `k6-script.js`, and GitHub Actions [.github/workflows/ci.yml](.github/workflows/ci.yml).
