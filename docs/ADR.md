# Architectural Decision Records (ADRs)

## ADR-001: Cloud Free-Tier AI APIs (Groq + Google Gemini) Instead of Local Models
- **Decision:** Use **Groq** (`openai/gpt-oss-20b` default, `openai/gpt-oss-120b` & `qwen/qwen3.8-27b` configurable, `whisper-large-v3-turbo` STT) via Spring AI OpenAI-compatible client and Spring `RestClient`, and **Google Gemini** (`gemini-embedding-001`) via `spring-ai-starter-model-google-genai-embedding`, with optional `:free` OpenRouter fallback. Zero local AI containers (no Ollama, no local Faster Whisper).
- **Rationale:** On a 16 GB RAM development machine running PostgreSQL+pgvector, MongoDB, Redis, Kafka, and SeaweedFS via Docker profiles, local 4B+ LLM + Whisper weights exhaust system RAM and degrade developer experience. Cloud free-tier APIs eliminate local GPU/RAM bottlenecks while preserving provider abstraction through Spring AI `ChatClient` and `EmbeddingModel`.
- **Trade-offs & Mitigations:** External rate limits (HTTP 429) and network latency are mitigated via per-user rate limiting (`AiRateLimiterService`), Redis query-embedding caching, content-hash change detection (skipping re-embeddings on price/stock edits), bounded retries with exponential backoff, and deterministic `HybridSearchService` fallback so Traditional Shopping stays 100% available.

## ADR-002: Polyglot Persistence Split (PostgreSQL + pgvector, MongoDB, SeaweedFS, Redis)
- **Decision:** Keep PostgreSQL as the sole authoritative transactional source (`users`, `orders`, `cart_items`, `stock_reservations`, `product` prices/stock, `outbox_events`, `processed_events`, `customer_preference_profiles`) plus `pgvector` embeddings and `tsvector` FTS projections. Use MongoDB Community for authoritative descriptive product documents, category-specific attributes, `mongo_outbox_events`, and `ai_conversations`. Use S3-compatible SeaweedFS for binary product images. Use Redis strictly as an evictable read-through cache.
- **Rationale:** Avoids relational schema sprawl across heterogeneous product categories (Laptop vs Clothing vs Headphones), removes heavy `@Lob` binary blobs from transactional SQL rows, and isolates vector storage as rebuildable derived data.

## ADR-003: Dual-Outbox Event Synchronization vs Distributed 2PC / Debezium
- **Decision:** Do not use cross-database 2PC or introduce Debezium/Kafka Connect. Use PostgreSQL `OutboxEvent` (`outbox_events`) + MongoDB `MongoOutboxEvent` (`mongo_outbox_events`) drained to Kafka `catalog-events` with idempotent consumers (`processed_events`), timestamp ordering, `.DLT` dead-letter topics, and scheduled/on-demand reconciliation (`CatalogMigrationService`).
- **Rationale:** Preserves the existing lightweight outbox architecture without adding Kafka Connect operational overhead on 16 GB RAM.

## ADR-004: Atomic Stock Reservation & Conditional Decrement in Checkout
- **Decision:** Replaced async-only stock deduction with (1) short-TTL `stock_reservations` on Razorpay `create-order` backed by atomic conditional `UPDATE product SET stock_quantity = stock_quantity - :qty WHERE id = :id AND stock_quantity >= :qty`, (2) atomic decrement inside `OrderService.checkout()` when no prior reservation exists, and (3) `PAY_MANUAL_*` gated behind `app.checkout.manual-enabled` (`false` in `prod`).
- **Rationale:** Eliminates concurrent checkout overselling and works identically whether `KAFKA_ENABLED=true` or `false`.

## ADR-005: Single-Process Baseline vs PySpark Distributed Processing
- **Decision:** Keep an incremental Java/SQL baseline (`CustomerProfileService`) and a single-process Python baseline (`analytics/baseline_pipeline.py`) for online and small/medium batches (`<= 50k` events ran in `364.15 ms` / `137,305 events/sec` locally), and isolate PySpark (`analytics/spark_pipeline.py`) under the on-demand Docker `analytics` profile for large historical replays, Kafka Structured Streaming windowing, and distributed FP-Growth mining.
- **Rationale:** Spark driver startup overhead is unnecessary for small datasets (<100k events), whereas Spark provides horizontal scalability and watermarked late-event streaming when interaction volume grows.

## ADR-006: Runtime, Dependency & Local Port Compatibility Fixes
- **Decision:**
  1. Normalize legacy Windows JVM timezone `Asia/Calcutta` → `Asia/Kolkata` in `EcomProjApplication.main` so PostgreSQL 16 containers accept JDBC startup handshakes.
  2. Import `com.squareup.okhttp3:okhttp-bom:4.12.0` in `backend/pom.xml` `<dependencyManagement>` to prevent `razorpay-java:1.4.8` from pulling `okhttp:3.10.0` ahead of `google-genai:1.17.0` (`connectTimeout(Duration)`).
  3. Use Spring Data `new WildcardIndex("attributes")` (which automatically appends `.$**`) in `MongoCatalogConfig` and strip `--` comment headers per `;`-delimited statement in `PostgresPolyglotInitializer`.
  4. Map default dev containers in `docker-compose.yml` and `.env` to `5433` (Postgres), `6380` (Redis), and `27018` (MongoDB) to avoid collisions with local host database instances on `5432`/`6379`/`27017`.
- **Rationale:** Ensures `spring-boot:run`, `pgvector` HNSW/FTS DDL, and MongoDB wildcard indexing succeed reliably out of the box on Windows development workstations.
