# Redis Integration Guide
### Full-Stack E-Commerce Application - Spring Boot 3.3.2 + Java 21

> **Verified against your actual codebase on 2026-10-16.**
> All class names, packages, method signatures, and configuration properties are taken directly from your project.
> Do not skip sections - each phase builds on the last.

---

## Progress Checklist

```
Phase 0  [ ] Understand your existing architecture
Phase 1  [ ] Understand Redis fundamentals
Phase 2  [ ] Install and verify Redis locally (Windows)
Phase 3  [ ] Add the Maven dependency
Phase 4  [ ] Configure Redis in application.properties
Phase 5  [ ] Create the RedisConfig Java class
Phase 6  [ ] Apply @EnableCaching to EcomProjApplication
Phase 7  [ ] Implement cache-aside in ProductService (reads)
Phase 8  [ ] Implement cache eviction in ProductService (writes)
Phase 9  [ ] Verify ProductSummaryDTO and Product serialization
Phase 10 [ ] Test and verify manually with redis-cli
Phase 11 [ ] Observe graceful degradation when Redis is down
Phase 12 [ ] Performance benchmarking with k6
Phase 13 [ ] Industry-level considerations (review-only)
```

> Labels: **[Required]** | **[Optional]** | **[Advanced]**

---

## Phase 0 - Understanding Your Existing Architecture

### Objective
Map the exact request flow from HTTP request to MySQL so you know precisely where Redis fits.

### Your Actual Project Structure (Verified)

```
backend/src/main/java/com/likhith/ecomproj/
+-- EcomProjApplication.java              <- Main class, has @EnableScheduling
+-- config/
|   +-- CorrelationIdFilter.java          <- Adds X-Correlation-ID to every request
|   +-- GlobalExceptionHandler.java       <- Centralized @RestControllerAdvice
|   +-- JwtFilter.java                    <- Per-request JWT validation
|   +-- KafkaConfig.java
|   +-- KafkaConsumerConfig.java
|   +-- SecurityConfig.java               <- STATELESS JWT sessions, CORS config
+-- controller/
|   +-- ProductController.java            <- REST endpoints for product CRUD
|   +-- CartController.java
|   +-- OrderController.java
|   +-- PaymentController.java
|   +-- WebhookController.java
+-- service/
|   +-- ProductService.java               <- ALL product business logic lives here
|   +-- CartService.java                  <- Transactional cart operations
|   +-- OrderService.java                 <- Checkout, idempotency, outbox pattern
|   +-- InventoryUpdateConsumer.java      <- Kafka consumer: stock decrement
|   +-- OutboxPublisher.java              <- @Scheduled drains outbox to Kafka
|   +-- JwtService.java
+-- model/
|   +-- Product.java                      <- @Entity with @Version for optimistic lock
|   +-- CartItem.java
|   +-- OrderEntity.java
|   +-- OutboxEvent.java
+-- repo/
|   +-- ProductRepo.java                  <- JpaRepository<Product, Integer>
+-- dto/
    +-- ProductSummaryDTO.java            <- Lightweight listing DTO (no imageData BLOB)
```

### Existing Request Flow (Without Redis)

```
Browser / React Frontend (localhost:5173)
       |
       |  GET /api/products
       v
CorrelationIdFilter  ->  assigns X-Correlation-ID to every request
       |
JwtFilter            ->  validates Bearer token, sets SecurityContext
       |
ProductController.getAllProducts()
       |  calls
ProductService.getAllProductSummaries()
       |  calls
ProductRepo.findAllSummary()        <- JPQL query, excludes imageData BLOB
       |  executes
MySQL (ecom_proj database)          <- SELECT executed on EVERY request
       |
ProductSummaryDTO[]                 <- returns list of lightweight DTOs
       |
HTTP 200 JSON Response
```

The key problem Redis solves:
Every call to GET /api/products fires a full SELECT against MySQL.
Product catalogs change rarely - only when an admin adds/edits/deletes a product.
For the remaining 99% of requests the data is identical.
Redis returns the same result in ~0.1ms instead of ~5-50ms from MySQL.

### What Redis Will NOT Touch

| Flow | Why Not |
|---|---|
| OrderService.checkout() | Writes orders atomically; cached state would be stale immediately |
| CartService.addToCart() | Per-user mutable state changes on every request |
| JwtFilter / JwtService | JWT validation is stateless cryptography; caching introduces security risk |
| InventoryUpdateConsumer | Uses @Version optimistic locking; cached stock would bypass version check |
| RazorPayService / WebhookController | Payment verification must always be fresh from Razorpay |
| OutboxPublisher | Scheduled task reading DB; caching breaks the outbox reliability guarantee |

### What We WILL Cache

| Endpoint | Service Method | Cache Use Case |
|---|---|---|
| GET /api/products | getAllProductSummaries() | Cache full list; invalidate on any product write |
| GET /api/product/{id} | getProduct(int id) | Cache individual product by ID |
| GET /api/product/{id}/image | getProduct(int id) (internal) | Reuses the per-ID cache |

The paginated overload getAllProductSummaries(Pageable) is intentionally NOT cached (explained Phase 7).

### What I Learned in Phase 0

- Redis is not a universal cache. Identify which reads are frequent and whose data changes rarely.
- Security (JWT), transactions (orders, payments), and event-driven flows must never be cached without deep analysis.
- The imageData BLOB is already excluded from listings by ProductSummaryDTO. Redis eliminates the query itself.

---

## Phase 1 - Redis Fundamentals

### Objective
Understand Redis concepts deeply enough to explain them in a backend engineering interview.

### Redis vs MySQL

| Dimension | MySQL (your current setup) | Redis |
|---|---|---|
| Storage | Disk (persistent, survives reboots) | RAM (fast, configurable persistence) |
| Access | B-tree index scan + disk I/O | Hash table lookup in memory |
| Latency | 1-50ms per query (local) | 0.1-1ms per operation |
| Data model | Tables, rows, JOINs | Key-Value, Lists, Sets, Hashes |
| Primary use | Source of truth | Cache, session store, counters |
| Durability | Full ACID transactions | Configurable (AOF / RDB snapshots) |

Simple analogy:
MySQL is your bookshelf - organized, reliable, but you have to walk over and search.
Redis is your desk - you keep the books you are actively reading right there.

### How In-Memory Storage Makes Redis Fast

When Java calls repo.findAllSummary():
1. JPA translates to SQL
2. SQL travels over TCP to MySQL
3. MySQL reads from disk (parsing, planning, locking)
4. Data travels back over TCP
5. JPA deserializes rows into Java objects

When Redis serves a cache hit:
1. Spring Cache calls redisTemplate.get("products::all")
2. Redis does an O(1) hash table lookup in RAM
3. Returns pre-serialized JSON bytes
4. Spring deserializes into Java objects

Steps 2-4 in the MySQL path are eliminated entirely on a cache hit.

### Caching Terminology

Cache Key - A unique string identifying what is stored.
Example: "products::all" for the full list, "product::5" for product ID 5.

Cache Value - The serialized form of the Java object.
In Spring, this is JSON (via Jackson) stored as a Redis String.

TTL (Time-To-Live) - How long Redis keeps an entry before deleting it automatically.
Example: TTL = 600 seconds = 10 minutes. After expiry the next request is a cache miss.

Cache Hit - Redis has the key -> return cached value.
Cache Miss - Redis does not have the key -> go to MySQL, store result in Redis, return it.

Cache Invalidation - Explicitly deleting a cache key when the data changes.
Example: Admin calls PUT /api/product/5 -> evict "product::5" and "products::all".

Eviction - Redis auto-deletes entries when it runs low on memory.
Common policy for a cache: allkeys-lru (Least Recently Used first).

### The Cache-Aside Strategy

```
Request comes in for Product ID = 5
         |
         v
Check Redis for key "product::5"
         |
    +----+----+
    |         |
  HIT       MISS
    |         |
    |         v
    |     Query MySQL -> get Product
    |         |
    |         v
    |     Store result in Redis with TTL
    |         |
    +-------->Return Product to caller
```

Why cache-aside and not write-through?
Write-through updates the cache on every write. It is harder to implement correctly,
especially with Pageable results and list keys. Cache-aside is simpler and correct when
read >> write ratio is high (product catalog scenario).

### Spring Cache Abstraction vs Direct RedisTemplate

Spring Cache Abstraction - Uses annotations. Spring intercepts method calls via AOP proxies.

```java
// Spring handles Redis automatically
@Cacheable(value = "products", key = "'all'")
public List<ProductSummaryDTO> getAllProductSummaries() {
    return repo.findAllSummary();
}
```

Direct RedisTemplate - You write every Redis operation explicitly.

```java
List<ProductSummaryDTO> cached = (List<ProductSummaryDTO>) redisTemplate.opsForValue().get("products::all");
if (cached != null) return cached;
List<ProductSummaryDTO> result = repo.findAllSummary();
redisTemplate.opsForValue().set("products::all", result, Duration.ofMinutes(10));
return result;
```

We use the Spring Cache Abstraction - it requires less code and integrates cleanly with your existing ProductService.

### What I Learned in Phase 1

- Redis is fast because it keeps everything in RAM and uses O(1) hash lookups.
- TTL is your safety net - even if you forget to invalidate, data eventually refreshes.
- Cache invalidation is the hardest problem in caching. Every write operation must evict relevant keys.
- Never cache mutable per-user state (cart, orders) or security-critical data without deeply understanding the risks.

---

## Phase 2 - Install and Verify Redis (Windows) [Required]

### Objective
Get a Redis server running locally so Spring Boot can connect to it.

### Prerequisites

```powershell
java -version       # Should show Java 21
mvn -version        # Should show Maven 3.x
docker --version    # Should show Docker Desktop version
docker ps           # Should run without error
```

If docker --version fails, download Docker Desktop from: https://www.docker.com/products/docker-desktop/
After installing, open Docker Desktop and wait for the whale icon to stop animating.

### Option A - Docker (Recommended)

Step 1 - Pull and start Redis:

```powershell
docker run -d --name ecom-redis -p 6379:6379 redis:7.2-alpine
```

| Part | Meaning |
|---|---|
| -d | Run in the background (detached mode) |
| --name ecom-redis | Memorable container name for start/stop commands |
| -p 6379:6379 | Map Windows port 6379 to container port 6379 |
| redis:7.2-alpine | Redis 7.2 on minimal Alpine Linux image (~15 MB) |

Step 2 - Verify:

```powershell
docker ps
docker logs ecom-redis
```

Look for: * Ready to accept connections

Step 3 - Connect and test:

```powershell
docker exec -it ecom-redis redis-cli
```

At the 127.0.0.1:6379> prompt:

```
PING
```
Expected: PONG

```
SET test "hello"
GET test
EXPIRE test 10
TTL test
KEYS *
DEL test
EXIT
```

Step 4 - Daily use:

```powershell
docker start ecom-redis     # Start after machine reboot
docker stop ecom-redis      # Stop
docker restart ecom-redis   # Restart
```

### Option B - WSL 2 (Alternative)

```bash
sudo apt update && sudo apt install redis-server -y
sudo service redis-server start
redis-cli PING   # Expected: PONG
```

### Common Errors

| Error | Cause | Fix |
|---|---|---|
| Cannot connect to the Docker daemon | Docker Desktop not running | Open Docker Desktop and wait |
| Bind: address already in use (6379) | Something else on port 6379 | Use -p 6380:6379 and set REDIS_PORT=6380 |
| docker: command not found | Docker not installed | Install from docker.com |

### Key redis-cli Commands

- PING -> PONG: confirms Redis is responsive
- TTL key: seconds remaining (-1 = no expiry, -2 = key does not exist)
- KEYS *: lists all keys (dev only; use SCAN in production)
- FLUSHALL: deletes all keys (for clean test state)
- GET key: returns the cached JSON value

### Verification Checklist - Phase 2

- [ ] docker ps shows ecom-redis with status Up.
- [ ] redis-cli PING returns PONG.
- [ ] SET / GET round-trip works.
- [ ] EXPIRE and TTL countdown work.
- [ ] You know how to start and stop Redis.

---

## Phase 3 - Add the Maven Dependency [Required]

### Objective
Add spring-boot-starter-data-redis to your pom.xml.

### Files Involved
- backend/pom.xml

### Current State
Your pom.xml has spring-boot-starter-parent version 3.3.2.
There is currently NO Redis dependency in the file.

### Change to Make

Open backend/pom.xml. Inside the <dependencies> block, add this (after the actuator dependency, around line 114):

```xml
<!-- Redis Cache -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-redis</artifactId>
</dependency>
```

### Why No Version Number?

Your parent POM is spring-boot-starter-parent:3.3.2.
Spring Boot's BOM manages versions for all spring-boot-starter-* artifacts.
For Spring Boot 3.3.2, this resolves to Lettuce 6.3.x as the Redis client.

### What This Brings In

| Transitive Dependency | Purpose |
|---|---|
| spring-data-redis | Spring's Redis abstraction (RedisTemplate, CacheManager) |
| lettuce-core | The actual Java Redis client (async, non-blocking, thread-safe) |

Why Lettuce and not Jedis?
Lettuce is the Spring Boot 3.x default. It is non-blocking and thread-safe, sharing a single
connection across threads. Jedis creates a connection per thread which is less efficient under load.

### Verification

```powershell
cd "c:\Desktop\Projects\Full Stack E-commerce Application\backend"
mvn dependency:tree -Dincludes=org.springframework.boot:spring-boot-starter-data-redis
```

Expected:
```
[INFO] \- org.springframework.boot:spring-boot-starter-data-redis:jar:3.3.x
[INFO]    +- io.lettuce:lettuce-core:jar:6.3.x
[INFO]    \- org.springframework.data:spring-data-redis:jar:3.3.x
```

### Verification Checklist - Phase 3

- [ ] spring-boot-starter-data-redis added inside <dependencies> in pom.xml.
- [ ] No version number specified.
- [ ] mvn dependency:tree shows lettuce-core and spring-data-redis.
- [ ] mvn compile succeeds.

---

## Phase 4 - Configure Redis in application.properties [Required]

### Objective
Tell Spring Boot where Redis is running and how to connect to it.

### Files Involved
- backend/src/main/resources/application.properties

### Change to Make

Add at the END of application.properties:

```properties
# =============================================
# Redis Cache Configuration
# =============================================
spring.data.redis.host=${REDIS_HOST:localhost}
spring.data.redis.port=${REDIS_PORT:6379}
spring.data.redis.timeout=2000ms
spring.data.redis.lettuce.pool.max-active=8
spring.data.redis.lettuce.pool.max-idle=8
spring.data.redis.lettuce.pool.min-idle=2
spring.data.redis.lettuce.pool.max-wait=1000ms

# Default cache TTL in milliseconds (10 minutes)
spring.cache.redis.time-to-live=600000
spring.cache.type=redis
```

### Line-by-Line Explanation

| Property | Value | Explanation |
|---|---|---|
| spring.data.redis.host | ${REDIS_HOST:localhost} | Redis hostname. Defaults to localhost (Docker). Override with REDIS_HOST env var in production. |
| spring.data.redis.port | ${REDIS_PORT:6379} | Redis port. Override with REDIS_PORT if using a different host port. |
| spring.data.redis.timeout | 2000ms | How long Spring waits for Redis. Consider 500ms in production to fail fast. |
| spring.data.redis.lettuce.pool.* | Various | Connection pool. Keeps 2 idle connections, allows up to 8 concurrent. |
| spring.cache.redis.time-to-live | 600000 | Default TTL in MILLISECONDS = 10 minutes. Fallback for caches not in RedisConfig.java. |
| spring.cache.type | redis | Tells Spring Cache to use Redis. Without this, @Cacheable uses in-memory ConcurrentHashMap. |

IMPORTANT: time-to-live is in MILLISECONDS here, but redis-cli TTL command outputs SECONDS.
So 600000ms = 600 seconds = 10 minutes.

Your local Docker setup has no password. If you add password protection later:
spring.data.redis.password=${REDIS_PASSWORD:}

### Verification Checklist - Phase 4

- [ ] Redis configuration block added at end of application.properties.
- [ ] Properties use ${ENV_VAR:default} format.
- [ ] spring.cache.type=redis is present.
- [ ] You understand that time-to-live is in milliseconds.

---

## Phase 5 - Create RedisConfig.java [Required]

### Objective
Create a Spring @Configuration class defining JSON serialization and per-cache TTLs.

### Files Involved
- NEW FILE: backend/src/main/java/com/likhith/ecomproj/config/RedisConfig.java

### Why This Class Is Needed

By default, Spring uses Java binary serialization for Redis values. This is:
- Unreadable in redis-cli
- Brittle (breaks when class names change)

We replace it with JSON serialization via Jackson.

### Complete Code

```java
package com.likhith.ecomproj.config;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.jsontype.impl.LaissezFaireSubTypeValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.cache.interceptor.SimpleCacheErrorHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Redis configuration for the e-commerce application.
 *
 * 1. JSON (Jackson) serialization - replaces Java binary serialization.
 * 2. CacheManager with per-cache TTL overrides.
 * 3. RedisTemplate bean for direct Redis operations.
 * 4. CachingConfigurer error handler - falls back to MySQL when Redis is unavailable.
 */
@Configuration
@Slf4j
public class RedisConfig implements CachingConfigurer {

    /**
     * Separate ObjectMapper for Redis (not Spring MVC's main one).
     * We enable polymorphic type info here - this adds "@class" to JSON so Redis
     * knows which Java class to deserialize into. We cannot do this on the main
     * ObjectMapper because it would add "@class" to all REST API responses.
     */
    private ObjectMapper redisObjectMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.findAndRegisterModules();
        mapper.activateDefaultTyping(
                LaissezFaireSubTypeValidator.instance,
                ObjectMapper.DefaultTyping.NON_FINAL,
                JsonTypeInfo.As.PROPERTY
        );
        return mapper;
    }

    /**
     * CacheManager - entry point for @Cacheable / @CacheEvict annotations.
     * Per-cache TTL:
     * - "products"  : 10 minutes - full product listing
     * - "product"   : 30 minutes - individual product detail
     */
    @Bean
    public CacheManager cacheManager(RedisConnectionFactory redisConnectionFactory) {
        GenericJackson2JsonRedisSerializer jsonSerializer =
                new GenericJackson2JsonRedisSerializer(redisObjectMapper());

        RedisCacheConfiguration defaultConfig = RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(Duration.ofMinutes(10))
                .serializeKeysWith(
                        RedisSerializationContext.SerializationPair.fromSerializer(new StringRedisSerializer()))
                .serializeValuesWith(
                        RedisSerializationContext.SerializationPair.fromSerializer(jsonSerializer))
                .disableCachingNullValues();

        Map<String, RedisCacheConfiguration> perCacheTtls = new HashMap<>();
        perCacheTtls.put("products", defaultConfig.entryTtl(Duration.ofMinutes(10)));
        perCacheTtls.put("product",  defaultConfig.entryTtl(Duration.ofMinutes(30)));

        return RedisCacheManager.builder(redisConnectionFactory)
                .cacheDefaults(defaultConfig)
                .withInitialCacheConfigurations(perCacheTtls)
                .build();
    }

    /**
     * RedisTemplate for direct Redis operations (not used by @Cacheable).
     */
    @Bean
    public RedisTemplate<String, Object> redisTemplate(RedisConnectionFactory redisConnectionFactory) {
        RedisTemplate<String, Object> template = new RedisTemplate<>();
        template.setConnectionFactory(redisConnectionFactory);
        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new GenericJackson2JsonRedisSerializer(redisObjectMapper()));
        template.setHashKeySerializer(new StringRedisSerializer());
        template.setHashValueSerializer(new GenericJackson2JsonRedisSerializer(redisObjectMapper()));
        return template;
    }

    /**
     * Graceful degradation: log Redis errors but do not propagate them.
     * If Redis is down, the application falls through to MySQL silently.
     * Without this, a Redis outage causes 500 errors on all cached endpoints.
     */
    @Override
    public CacheErrorHandler errorHandler() {
        return new SimpleCacheErrorHandler() {
            @Override
            public void handleCacheGetError(RuntimeException exception, Cache cache, Object key) {
                log.warn("Redis GET error on cache '{}', key '{}': {}. Falling back to database.",
                        cache.getName(), key, exception.getMessage());
            }

            @Override
            public void handleCachePutError(RuntimeException exception, Cache cache, Object key, Object value) {
                log.warn("Redis PUT error on cache '{}', key '{}': {}. Result not cached.",
                        cache.getName(), key, exception.getMessage());
            }

            @Override
            public void handleCacheEvictError(RuntimeException exception, Cache cache, Object key) {
                log.warn("Redis EVICT error on cache '{}', key '{}': {}.",
                        cache.getName(), key, exception.getMessage());
            }
        };
    }
}
```

### Key Decisions Explained

activateDefaultTyping(...) - Adds "@class" field to JSON. Required so Redis can reconstruct the exact Java class on deserialization.

disableCachingNullValues() - If getProduct(999) returns null, we do NOT cache that null. Without this, a later product 999 creation would be invisible to cached reads for 30 minutes.

Two separate cache names - "products" for the list, "product" for individual entries. Lets us evict product::5 without touching the entire product list cache.

CachingConfigurer.errorHandler() - Redis GET/PUT/EVICT errors are logged but not thrown. Falls back to MySQL.

### Verification Checklist - Phase 5

- [ ] RedisConfig.java created in com.likhith.ecomproj.config.
- [ ] CacheManager bean defined with products (10 min) and product (30 min) TTLs.
- [ ] disableCachingNullValues() present.
- [ ] Separate redisObjectMapper() used (not the main Spring ObjectMapper).
- [ ] errorHandler() overridden for graceful degradation.
- [ ] mvn compile passes.

---

## Phase 6 - Enable Caching on EcomProjApplication [Required]

### Files Involved
- backend/src/main/java/com/likhith/ecomproj/EcomProjApplication.java

### Current State

```java
package com.likhith.ecomproj;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class EcomProjApplication {
    public static void main(String[] args) {
        SpringApplication.run(EcomProjApplication.class, args);
    }
}
```

### Change to Make

```java
package com.likhith.ecomproj;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cache.annotation.EnableCaching;      // ADD
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableCaching                                                    // ADD
public class EcomProjApplication {
    public static void main(String[] args) {
        SpringApplication.run(EcomProjApplication.class, args);
    }
}
```

@EnableCaching activates Spring's caching proxy infrastructure. Without it, @Cacheable annotations on your methods are silently ignored. It must appear on exactly ONE class.

Note: RedisConfig.java in Phase 5 does NOT have @EnableCaching. We handle it here instead.

### Verification Checklist - Phase 6

- [ ] @EnableCaching added to EcomProjApplication.java.
- [ ] Import added.
- [ ] @EnableCaching is on exactly ONE class.
- [ ] mvn compile passes.

---

## Phase 7 - Implement Cache-Aside in ProductService (Reads) [Required]

### Files Involved
- backend/src/main/java/com/likhith/ecomproj/service/ProductService.java

### New Imports to Add

```java
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;
```

### Changes to Read Methods

getAllProductSummaries() - ADD @Cacheable:

```java
// Cache behaviour:
// - First call: queries MySQL, stores at Redis key "products::all" (TTL: 10 min).
// - Subsequent calls within TTL: returns cached list - NO SQL executed.
// - After TTL or eviction: re-queries MySQL and re-populates cache.
@Cacheable(value = "products", key = "'all'")    // ADD THIS LINE
public List<ProductSummaryDTO> getAllProductSummaries() {
    return repo.findAllSummary();
}
```

SpEL key syntax:
- key = "'all'" -> string literal -> Redis key: products::all
- key = "#id"   -> method param  -> Redis key: product::1, product::5, etc.

getAllProductSummaries(Pageable) - intentionally NOT cached:

```java
// NOT cached.
// Reason: Page<T> requires extra serialization config and is used by admin workflows,
// not the high-traffic browse path. The non-paginated overload above is the hot path.
public Page<ProductSummaryDTO> getAllProductSummaries(Pageable pageable) {
    return repo.findAllSummary(pageable); // Intentionally NOT cached
}
```

getProduct(int id) - ADD @Cacheable:

```java
// Redis key: "product::1", "product::42", etc.
// TTL: 30 minutes (configured in RedisConfig.java).
// null (product not found) is NOT cached (disableCachingNullValues in RedisConfig).
@Cacheable(value = "product", key = "#id")       // ADD THIS LINE
public Product getProduct(int id) {
    return repo.findById(id).orElse(null);
}
```

getAllProducts() - intentionally NOT cached:

```java
// NOT cached - caching large binary byte arrays wastes Redis memory.
public List<Product> getAllProducts() {
    return repo.findAll();
}
```

searchProducts(keyword) - intentionally NOT cached:

```java
// NOT cached - unbounded key space (every unique keyword = a new Redis key).
// Caching would fill Redis with rarely-reused entries.
public List<Product> searchProducts(String keyword) {
    return repo.searchProducts(keyword);
}
```

### How Spring Cache AOP Proxy Works

When ProductController calls productService.getAllProductSummaries():

1. Spring's AOP proxy INTERCEPTS the call before the real method executes.
2. The proxy computes the cache key: products::all.
3. Asks CacheManager: "Do you have products::all?"
4. Cache hit: Return the deserialized Java object. Method body NEVER executed.
5. Cache miss: Execute method body, store result in Redis, return it.

CRITICAL AOP LIMITATION:
Proxies only intercept calls from OUTSIDE the class.
If updateProduct() internally calls getProduct(id) inside ProductService,
the @Cacheable on getProduct will NOT trigger.
In this codebase, getProduct is only called from ProductController externally, so this is not a problem.

### Verification Checklist - Phase 7

- [ ] @Cacheable(value = "products", key = "'all'") on getAllProductSummaries() (non-pageable).
- [ ] @Cacheable(value = "product", key = "#id") on getProduct(int id).
- [ ] Pageable overload NOT cached (with comment).
- [ ] searchProducts() NOT cached (with comment).
- [ ] getAllProducts() (with BLOB) NOT cached.
- [ ] decrementStockWithOptimisticLocking() has NO caching annotation.
- [ ] Three new imports added.

---

## Phase 8 - Implement Cache Eviction in ProductService (Writes) [Required]

### Files Involved
- backend/src/main/java/com/likhith/ecomproj/service/ProductService.java

### Cache Invalidation Strategy

| Write Operation | Keys to Evict | Why |
|---|---|---|
| addProduct() | products::all | New product -> list is stale |
| updateProduct(id, ...) | products::all + product::{id} | Both list and individual entry are stale |
| deleteProduct(id) | products::all + product::{id} | Both list and individual entry are stale |

### The Annotations

@CacheEvict removes cache entries after the method executes successfully.

@Caching groups multiple cache annotations (you cannot stack two @CacheEvict on the same method directly).

### Changes to Write Methods

addProduct - evict the full list:

```java
@CacheEvict(value = "products", key = "'all'")     // ADD THIS LINE
public Product addProduct(Product product, MultipartFile imageFile) throws IOException {
    product.setImageName(imageFile.getOriginalFilename());
    product.setImageType(imageFile.getContentType());
    product.setImageData(imageFile.getBytes());
    product.setAvailable(product.getStockQuantity() > 0);
    return repo.save(product);
}
```

updateProduct - evict both list and individual entry:

```java
@org.springframework.transaction.annotation.Transactional
@Caching(evict = {                                   // ADD THIS ANNOTATION BLOCK
    @CacheEvict(value = "products", key = "'all'"),
    @CacheEvict(value = "product", key = "#id")
})
public Product updateProduct(int id, Product product, MultipartFile imageFile) throws IOException {
    // ... existing body unchanged ...
}
```

deleteProduct - evict both list and individual entry:

```java
@Caching(evict = {                                   // ADD THIS ANNOTATION BLOCK
    @CacheEvict(value = "products", key = "'all'"),
    @CacheEvict(value = "product", key = "#id")
})
public void deleteProduct(int id) {
    repo.deleteById(id);
}
```

### Decision Required: decrementStockWithOptimisticLocking

When InventoryUpdateConsumer (Kafka) decrements stock, the cached Product entity becomes stale.

Option A - Accept stale stock for up to 30 minutes (simpler):
Do nothing. TTL will eventually expire the stale entry.
Users may see outdated stock count on product detail pages for a limited time.

Option B - Evict immediately on stock change (more accurate):
Add to decrementStockWithOptimisticLocking:

```java
@CacheEvict(value = "product", key = "#productId")
@org.springframework.transaction.annotation.Transactional
public Product decrementStockWithOptimisticLocking(int productId, int quantity) {
    // ... existing body unchanged ...
}
```

YOU MUST DECIDE: Is showing slightly stale stock counts acceptable?
For typical browse experience: Option A is fine.
For a flash sale with low inventory: choose Option B.

### Eviction Timing

By default, @CacheEvict runs AFTER the method executes successfully.
If updateProduct throws an exception, the cache is NOT evicted - correct, because the DB was not changed.

### Verification Checklist - Phase 8

- [ ] @CacheEvict on addProduct().
- [ ] @Caching with both products::all and product::{id} on updateProduct().
- [ ] @Caching with both products::all and product::{id} on deleteProduct().
- [ ] You have made a decision about decrementStockWithOptimisticLocking eviction.
- [ ] mvn compile passes.

---

## Phase 9 - Verify ProductSummaryDTO and Product Serialization [Required]

### Files Involved
- backend/src/main/java/com/likhith/ecomproj/dto/ProductSummaryDTO.java
- backend/src/main/java/com/likhith/ecomproj/model/Product.java

### Why Both Classes Already Work

Both have Lombok @Data, @NoArgsConstructor, @AllArgsConstructor:
- @Data generates getters (Jackson serializes) and setters (Jackson deserializes)
- @NoArgsConstructor generates no-arg constructor (Jackson needs to instantiate)

NO changes are needed to either class.

### The byte[] imageData Trade-off

Product.java has @Lob private byte[] imageData.
Jackson serializes this as Base64. On deserialization, Jackson decodes back correctly.
Each cached Product entry can be hundreds of kilobytes.
Acceptable for a small catalog. Create ProductDetailDTO without imageData if memory is a concern.

### Verification After Phases 5-8 Complete

Start app and Redis, call GET /api/product/1. In redis-cli:

```
KEYS *
GET product::1
```

Expected:
```json
["com.likhith.ecomproj.model.Product",{
  "@class":"com.likhith.ecomproj.model.Product",
  "id":1,
  "name":"Sample Product",
  "available":true,
  "stockQuantity":50
}]
```

The @class field is added by activateDefaultTyping - it enables correct deserialization.

### Verification Checklist - Phase 9

- [ ] ProductSummaryDTO has @NoArgsConstructor (Lombok).
- [ ] Product has @NoArgsConstructor (Lombok).
- [ ] You have decided whether byte[] imageData memory trade-off is acceptable.
- [ ] KEYS * in redis-cli shows cache entries after hitting endpoints.
- [ ] GET product::1 shows readable JSON with @class field.

---

## Phase 10 - Manual Testing and Verification [Required]

### Objective
Systematically prove caching works: cache miss -> DB hit, cache hit -> no DB hit, eviction on write.

### Prerequisites

- Redis running: docker start ecom-redis
- Backend running: mvn spring-boot:run
- spring.jpa.show-sql=true in application.properties (MUST be true to see SQL)

### Step 1 - Flush Redis to Start Clean

```
docker exec -it ecom-redis redis-cli
FLUSHALL
KEYS *
EXIT
```
Expected: (empty array)

### Step 2 - First Request (Cache Miss)

```powershell
curl http://localhost:8081/api/products
```

In Spring Boot console:
```
Hibernate: select p.id, p.name, ... from product p
```
This confirms MySQL was hit.

In redis-cli:
```
KEYS *
TTL products::all
```
Expected: 1) "products::all" and a TTL close to 600.

### Step 3 - Second Request (Cache Hit)

```powershell
curl http://localhost:8081/api/products
```

In Spring Boot console: NO Hibernate SQL should appear. Redis served the response.

### Step 4 - Individual Product Cache

```powershell
curl http://localhost:8081/api/product/1
```

First call: Hibernate SQL appears. product::1 created in Redis.
Second call: No SQL.

```
KEYS *
```

Expected:
```
1) "products::all"
2) "product::1"
```

### Step 5 - Cache Eviction on Write

Use React admin UI or Postman to call PUT /api/product/1 (requires admin JWT).
After the update call succeeds, in redis-cli:

```
KEYS *
```

Expected: products::all and product::1 are GONE from Redis.
The next GET /api/products will be a cache miss, re-query MySQL, and repopulate products::all.

### Step 6 - TTL Expiry

In redis-cli:
```
EXPIRE products::all 10
```
Wait 10 seconds, then:
```
EXISTS products::all
```
Expected: (integer) 0 - key deleted by TTL.
Next GET /api/products shows Hibernate SQL again.

### Step 7 - Enable Cache Operation Logging [Optional]

Add to application.properties temporarily:
```properties
logging.level.org.springframework.cache=TRACE
```

You will see:
```
TRACE ... Cache 'products' - 'products::all': cache hit
TRACE ... Cache 'products' - 'products::all': cache miss
TRACE ... Cache 'products' - evicting 'products::all'
```

Remove this after testing. TRACE logging is extremely verbose.

### Verification Checklist - Phase 10

- [ ] KEYS * shows products::all after first GET /api/products.
- [ ] No Hibernate SQL on second GET /api/products.
- [ ] product::1 appears after GET /api/product/1.
- [ ] After admin update, products::all and product::1 are gone from Redis.
- [ ] After next GET, products::all reappears and Hibernate SQL is logged.
- [ ] TTL expiry observed manually.

---

## Phase 11 - Graceful Degradation When Redis Is Down [Optional]

### Objective
Confirm the application falls back to MySQL gracefully when Redis is unavailable.

Note: This is already implemented via errorHandler() in RedisConfig.java (Phase 5).
This phase is for testing and understanding it.

### Test

1. docker stop ecom-redis
2. curl http://localhost:8081/api/products
3. Expected: 200 OK with data from MySQL. No 500 error.
4. In Spring Boot console: WARN Redis GET error on cache 'products'... Falling back to database.
5. docker start ecom-redis
6. Next GET /api/products repopulates the cache.

### What I Learned in Phase 11

- In production, Redis is an auxiliary component.
- CachingConfigurer.errorHandler() is the Spring-idiomatic way to achieve graceful degradation.
- Monitor Redis separately via GET /actuator/health (enable management.health.redis.enabled=true).

---

## Phase 12 - Performance Benchmarking [Required to Understand, Optional to Execute]

### What to Measure

| Metric | What It Tells You |
|---|---|
| p50 latency | Typical user experience |
| p95 latency | What 1 in 20 users experiences |
| Throughput (req/sec) | How many users can be served per second |
| MySQL query count | Does Redis actually reduce DB load? |

### Tool: k6

Your project has benchmark.js in the root already. Inspect it first.
If it targets GET /api/products, use it directly.
Otherwise, create benchmark-products.js in the project root:

```javascript
import http from 'k6/http';
import { sleep, check } from 'k6';

export const options = {
  stages: [
    { duration: '10s', target: 20 },
    { duration: '30s', target: 20 },
    { duration: '10s', target: 0 },
  ],
  thresholds: {
    http_req_duration: ['p(95)<200'],
    http_req_failed: ['rate<0.01'],
  },
};

export default function () {
  const res = http.get('http://localhost:8081/api/products');
  check(res, { 'status 200': (r) => r.status === 200 });
  sleep(1);
}
```

### Installing k6 on Windows

```powershell
winget install k6 --source winget
```

Or download MSI from: https://dl.k6.io/msi/k6-latest-amd64.msi

Verify: k6 version

### Running the Benchmark

Baseline (WITHOUT Redis):
1. docker stop ecom-redis
2. k6 run benchmark-products.js
3. Record http_req_duration p50, p95, and requests/sec.

With Redis (after warm-up):
1. docker start ecom-redis
2. curl http://localhost:8081/api/products  (warm up the cache)
3. k6 run benchmark-products.js
4. Record results.

| Metric | Without Redis | With Redis |
|---|---|---|
| p50 latency | (record yours) | (record yours) |
| p95 latency | (record yours) | (record yours) |
| Requests/sec | (record yours) | (record yours) |

Do NOT fabricate numbers. Run this yourself on your hardware.

### Observing MySQL Query Count

With spring.jpa.show-sql=true, count SELECT statements during the k6 run:
- Without Redis: Hundreds of SELECT statements.
- With Redis: ~1 SELECT (initial cache miss), then zero for the rest of the test run.

### What I Learned in Phase 12

- Always benchmark before and after a change.
- The most meaningful benefit here is reduced MySQL query count, not just raw latency.
- Always warm up the cache before benchmarking the cached path.

---

## Phase 13 - Industry-Level Considerations [Advanced - Read and Review]

### Memory Limits and Eviction Policies

```powershell
docker run -d --name ecom-redis -p 6379:6379 redis:7.2-alpine --maxmemory 128mb --maxmemory-policy allkeys-lru
```

| Policy | Behaviour | Use When |
|---|---|---|
| allkeys-lru | Evict least recently used keys first | Cache (all keys are expendable) |
| volatile-lru | Only evict keys with TTL set | Mixed cache + persistent data |
| noeviction | Refuse writes when full | Primary data store |

### Authentication and Network Security

For production:
1. Set requirepass your-strong-password in Redis
2. Add: spring.data.redis.password=${REDIS_PASSWORD:}
3. Never commit the password to Git. Use env vars or AWS Secrets Manager.
4. Use TLS (port 6380 is the Redis TLS convention).

### Enabling Redis Health in Actuator

```properties
management.health.redis.enabled=true
```

GET /actuator/health will show Redis status alongside db status.

### Cache Stampede (Thundering Herd)

Problem: If 1000 users simultaneously request GET /api/products when the cache has just expired,
all 1000 miss and fire 1000 MySQL queries simultaneously.

For this project: Low to moderate traffic makes this not an immediate concern.
If it becomes one, use probabilistic early expiry or a Redis distributed lock.

### Local Development vs Production

| Setting | Local Dev | Production |
|---|---|---|
| Redis host | localhost | Managed Redis endpoint |
| Redis password | None | Required |
| TLS | No | Yes |
| maxmemory | Unlimited | Set explicitly |
| spring.jpa.show-sql | true | false |
| TRACE cache logging | For debugging only | Never |

### Managed Redis vs Self-Hosted

| | Self-hosted (Docker) | Managed (AWS ElastiCache, Upstash, Redis Cloud) |
|---|---|---|
| Cost | Free | Pay per GB/month |
| Maintenance | You patch and backup | Provider handles it |
| High Availability | Manual (Redis Sentinel) | Built-in, automatic failover |
| Appropriate for | Local dev | Production |

### Transaction Boundaries

Spring's @CacheEvict runs AFTER the method returns (after @Transactional commits).
If updateProduct rolls back, the cache is NOT evicted - consistent with the database state.
Do not change to beforeInvocation = true without a specific reason.

### What NOT to Cache - Reinforced

- JWT tokens (revocation becomes impossible if cached)
- User passwords
- Razorpay signatures and webhook payloads
- Order totals used in server-side payment verification
- Any data where staleness could cause financial or security consequences

---

## Final Summary

### What You Built

| Phase | What Was Changed | File |
|---|---|---|
| 3 | Added spring-boot-starter-data-redis | pom.xml |
| 4 | Added Redis connection properties | application.properties |
| 5 | Created RedisConfig.java | NEW FILE: config/RedisConfig.java |
| 6 | Added @EnableCaching | EcomProjApplication.java |
| 7 | Added @Cacheable to read methods | service/ProductService.java |
| 8 | Added @CacheEvict to write methods | service/ProductService.java |
| 9 | Verified serialization compatibility | dto/ProductSummaryDTO.java, model/Product.java |

### What Was NOT Changed (Intentionally)

- OrderService.java - payment and transactional flows
- CartService.java - per-user mutable state
- InventoryUpdateConsumer.java - Kafka consumer with optimistic locking
- OutboxPublisher.java - scheduled Kafka event drain
- SecurityConfig.java / JwtFilter.java - security infrastructure
- RazorPayService.java - payment gateway integration
- All controller files

### Redis Keys After Integration

| Redis Key | Populated By | Evicted By | TTL |
|---|---|---|---|
| products::all | First GET /api/products | addProduct, updateProduct, deleteProduct | 10 minutes |
| product::{id} | First GET /api/product/{id} | updateProduct(id), deleteProduct(id) | 30 minutes |

### Interview Talking Points

1. Why Redis? Product catalog is read-heavy and rarely mutated. Caching eliminates repeated MySQL queries.
2. Why cache-aside? Simple, correct for high read:write ratio, works with existing service layer.
3. Why Spring Cache abstraction? Keeps business logic clean; no Redis code in ProductService.
4. How is consistency maintained? @CacheEvict on all write paths + TTL as safety net.
5. What did you NOT cache and why? Orders, payments, cart, JWT, Kafka consumers - excluded for correctness, security, and transactional integrity.
6. What about Redis going down? CachingConfigurer.errorHandler() logs warnings and falls back to MySQL.
7. What about cache stampedes? Low traffic makes it a non-issue now; acknowledged as advanced consideration.
8. How did you measure improvement? k6 load test comparing p95 latency and MySQL query count before and after.

---

*Guide written based on codebase inspection on 2026-10-16.*
*Spring Boot: 3.3.2 | Java: 21 | Database: MySQL | Redis Client: Lettuce (via Spring Boot BOM)*
