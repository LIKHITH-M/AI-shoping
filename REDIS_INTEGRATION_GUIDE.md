# Redis Integration Guide
### Intelligent AI E-Commerce Platform — Spring Boot 3.4.5 + Polyglot Persistence

This guide documents how Redis is integrated as a **cache-aside and derived-serving layer** across products, trending scores, customer preference profiles, and Gemini query embeddings—while keeping PostgreSQL and MongoDB as the sole authoritative stores.

---

## Architecture & Responsibilities

| Layer | Technology | Role |
|---|---|---|
| **Authoritative Transactional DB** | PostgreSQL (`ecom-postgres`, port `5433`) | Users, orders, carts, prices, inventory stock, reservations, outbox |
| **Authoritative Catalog & Chat DB** | MongoDB (`ecom-mongodb`, port `27018`) | Descriptions, dynamic category attributes, media refs, AI conversations |
| **Cache-Aside Layer** | Redis 7 (`ecom-redis`, port `6380`, `192mb` `allkeys-lru`) | Hot reads, derived preferences, trending list, query embedding vectors |

> **Core Principle:** Redis is strictly **ephemeral and evictable**. If Redis stops or evicts keys under memory pressure, `RedisConfig` and every service fall back cleanly to PostgreSQL/MongoDB/Gemini with zero downtime.

---

## Active Redis Cache Spaces & Keys

### 1. Spring Cache Annotations (`ProductService.java`)
Managed via `CacheManager` in [RedisConfig.java](backend/src/main/java/com/likhith/ecomproj/config/RedisConfig.java) using `GenericJackson2JsonRedisSerializer` backed by an isolated Jackson `ObjectMapper` (with `@class` default typing only for Redis, never REST JSON responses):

| Cache Name | Key Pattern | TTL | Read Method | Evicted On |
|---|---|---|---|---|
| `products` | `products::all` | `10 minutes` | `ProductService.getAllProducts()` | Product add, update, delete, migration blob purge, stock update |
| `product` | `product::<id>` | `30 minutes` | `ProductService.getProductById(int id)` | Product update, delete, stock update |

### 2. Direct `RedisTemplate<String, Object>` Caches

| Service | Key Pattern | TTL | Purpose | Invalidation |
|---|---|---|---|---|
| `TrendingService` | `trending::products` | `5 minutes` | Sliding-window trending product scores | `TrendingService.evictTrendingCache()` |
| `CustomerProfileService` | `customer_profile::<username>` | `15 minutes` | Processed preference profile for personalized ranking & AI tools | Evicted on profile rebuild or `/api/privacy/personalization` opt-out |
| `EmbeddingService` | `query_emb::<modelVersion>::<sha256>` | `30 minutes` | Cached `768`-dim Gemini query embedding vector | Expires by TTL / changes automatically when `modelVersion` or query text changes |

---

## What Is Intentionally NOT Cached in Redis

- **`cart_items` & `orders`:** Mutated transactionally per user; stale carts/orders would break checkout accuracy.
- **`stock_reservations` & live checkout pricing:** `OrderService` and `StockReservationService` always verify live prices and execute atomic conditional stock SQL directly against PostgreSQL.
- **`imageData` blobs:** Product images live in SeaweedFS (`S3`) and stream via `/api/product/{id}/image`.

---

## Implementation Highlights

### 1. `RedisConfig.java`
Located at [backend/src/main/java/com/likhith/ecomproj/config/RedisConfig.java](backend/src/main/java/com/likhith/ecomproj/config/RedisConfig.java):
- **Isolated `ObjectMapper`:** Preserves Java 8 date/time (`WRITE_DATES_AS_TIMESTAMPS` disabled) and `@class` type metadata strictly inside Redis serialization.
- **`RedisCacheManager`:** Applies default `10m` TTL and overrides `product` cache to `30m`, disabling null-value caching.
- **`RedisTemplate<String, Object>`:** String keys + JSON values for `TrendingService`, `CustomerProfileService`, and `EmbeddingService`.
- **`CachingConfigurer.errorHandler()`:** Logs Redis GET/PUT/EVICT/CLEAR failures as warnings and falls back directly to SQL/database execution instead of throwing HTTP `500`.

### 2. Application & Docker Configuration
- **Docker Compose ([docker-compose.yml](docker-compose.yml)):**
  - Container: `ecom-redis` (`redis:7-alpine`, profile `core`)
  - Command: `redis-server --maxmemory 192mb --maxmemory-policy allkeys-lru`
  - Host port: `${REDIS_PORT:-6380}:6379` (chosen to avoid conflicting with local host Redis on `6379`).
- **Spring Boot Configuration ([application.properties](backend/src/main/resources/application.properties) & [application-dev.properties](backend/src/main/resources/application-dev.properties)):**
  - `spring.data.redis.host=${REDIS_HOST:localhost}`
  - `spring.data.redis.port=${REDIS_PORT:6379}` (`6380` in `dev` / `.env`)
  - `spring.cache.type=${CACHE_TYPE:redis}` (switchable to `simple` in environments without Redis)
  - Lettuce pool: `max-active=8`, `max-idle=8`, `min-idle=2`, timeout `2000ms`.

---

## Verification & Inspection Commands

### Inspect Live Redis Keys in Docker

```powershell
# Open interactive Redis CLI on ecom-redis
docker exec -it ecom-redis redis-cli

# Inside redis-cli:
PING
KEYS *
TTL "products::all"
TTL "trending::products"
```

### Verify Graceful Degradation (Redis Down)

```powershell
# Stop Redis while backend is running
docker stop ecom-redis

# Requests to GET /api/products, /api/products/trending, /api/products/hybrid-search still return 200 OK
# Restart Redis afterward
docker start ecom-redis
```

### Load Benchmark (`k6`)

```powershell
k6 run k6-script.js
```

---

## Production & Cloud Notes

- On managed cloud tiers without free Redis (or if using TLS-only `rediss://` URLs before adding `REDIS_URL`), set `CACHE_TYPE=simple` in environment variables so Spring Cache uses in-memory maps cleanly while `TrendingService`, `CustomerProfileService`, and `EmbeddingService` safely bypass Redis errors.
