# 🛒 Intelligent AI E-Commerce Platform (Polyglot Persistence + Spring AI + Kafka + Spark)

![Build Status](https://github.com/LIKHITH-M/Full-Stack-E-Commerce-Application/actions/workflows/ci.yml/badge.svg)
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
  - **MongoDB Community:** Authoritative product descriptions, schema-validated dynamic category attributes (Laptop, Clothing, Headphones, etc.), SeaweedFS media references, `mongo_outbox_events`, and isolated `ai_conversations`.
  - **SeaweedFS (S3 API):** Validated product image storage (MIME & payload safety checks, orphan cleanup) preserving `/api/product/{id}/image`.
  - **Redis:** Cache-aside product, query embedding, profile, and trending caches with graceful DB fallback.
- **Reliability & Security:** Atomic conditional stock reservation/decrement preventing concurrent overselling, non-prod `PAY_MANUAL_*` isolation, server-side Razorpay verification, prompt-injection delimiters, tool identity binding via `SecurityContextHolder`, per-user AI/Voice rate limiting, and PII stripping.
- **Documentation:** See [docs/ADR.md](docs/ADR.md), [docs/API_REFERENCE.md](docs/API_REFERENCE.md), and [docs/RUNBOOK_MIGRATION_ROLLBACK.md](docs/RUNBOOK_MIGRATION_ROLLBACK.md).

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
cd backend && .\mvnw.cmd spring-boot:run
cd frontend && npm install && npm run dev
```

---

## 📊 Verified Evaluation & Benchmark Results
- **Backend Automated Test Suite:** **54 tests** across 15 test suites (`mvn test`) covering concurrency/overselling, stock reservation expiry, manual checkout isolation, SeaweedFS validation & migration, hybrid search, budget optimization, AI cross-user isolation, out-of-order Kafka sync, personalization privacy opt-out, and retrieval quality (`Precision=1.00`, `NDCG@3=1.000`, `BudgetViolationRate=0.00`, `UnsupportedClaimRate=0.00`).
- **Baseline Data Pipeline Benchmark (`analytics/benchmark_pipeline.py`):**
  - 1,000 events: `25.82 ms` (`38,723.82 events/sec`)
  - 10,000 events: `110.18 ms` (`90,759.59 events/sec`)
  - 50,000 events: `364.15 ms` (`137,305.19 events/sec`)
  - PySpark (`analytics/spark_pipeline.py`) is isolated under the on-demand `analytics` Docker profile for distributed historical replays, Structured Streaming windowing, and FP-Growth mining.

---

## 🌐 Legacy Production Deployment Notes

| Service | Infrastructure | Live URL / Endpoint | Status |
|:---|:---|:---|:---:|
| **Frontend Web App** | **Vercel** (Edge CDN) | [https://full-stack-e-commerce-application-orm5djw09-parzival2.vercel.app](https://full-stack-e-commerce-application-orm5djw09-parzival2.vercel.app) | 🟢 Live |
| **Backend REST API** | **Render** (Docker / Java 21) | `https://ecom-backend-nk37.onrender.com` | 🟢 Live |
| **Actuator Health** | **Spring Boot Actuator** | `https://ecom-backend-nk37.onrender.com/actuator/health` | 🟢 Live |
| **Prometheus Metrics** | **Micrometer / Grafana** | `https://ecom-backend-nk37.onrender.com/actuator/prometheus` | 🟢 Live |
| **Database** | **Neon PostgreSQL** | `ep-floral-bonus-axg58q7m.c-4.us-east-2.aws.neon.tech` | 🟢 Connected |
| **Kafka Broker** | **Aiven Kafka** (SASL_SSL) | `ecom-kafka-xxxx.aivencloud.com:28045` | 🟢 Connected |
| **Deployment Guide** | **Markdown Doc** | [DEPLOYMENT_GUIDE.md](file:///c:/Desktop/Projects/Full%20Stack%20E-commerce%20Application/DEPLOYMENT_GUIDE.md) | 📖 Documented |

---

## 🏗️ Architecture Overview

```
┌──────────────────────────────────────────────────────────────────────────────────┐
│                              CLIENT (Browser)                                    │
│                         React 18 + Vite + Bootstrap 5                            │
│                                                                                  │
│   ┌──────────┐  ┌──────────┐  ┌──────────┐  ┌──────────┐  ┌──────────────────┐  │
│   │  Login /  │  │   Home   │  │   Cart   │  │ Product  │  │  Admin Dashboard │  │
│   │ Register │  │  Browse  │  │ Checkout │  │  Detail  │  │  (CRUD Panels)   │  │
│   └────┬─────┘  └────┬─────┘  └────┬─────┘  └────┬─────┘  └────────┬─────────┘  │
│        └──────────────┴──────────────┴──────────────┴───────────────┘             │
│                                     │  Axios + JWT Interceptor                   │
└─────────────────────────────────────┼────────────────────────────────────────────┘
                                      │ REST API (HTTP/JSON)
┌─────────────────────────────────────┼────────────────────────────────────────────┐
│                          SPRING BOOT 3 (Java 21)                                 │
│                                     │                                            │
│   ┌──────────────────────────────── │ ───────────────────────────────────────┐   │
│   │                      Spring Security (JWT Filter)                        │   │
│   │                   BCrypt Password Hashing + Role-Based Access            │   │
│   └──────────────────────────────── │ ───────────────────────────────────────┘   │
│                                     │                                            │
│   ┌──────────────┐  ┌──────────────┐  ┌──────────────┐  ┌──────────────────┐    │
│   │    Auth      │  │   Product    │  │   Payment    │  │   Order          │    │
│   │  Controller  │  │  Controller  │  │  Controller  │  │  Controller      │    │
│   └──────┬───────┘  └──────┬───────┘  └──────┬───────┘  └──────┬───────────┘    │
│          │                 │                 │                 │                  │
│   ┌──────┴───────┐  ┌──────┴───────┐  ┌──────┴───────┐  ┌──────┴───────────┐    │
│   │  UserService │  │ProductService│  │RazorPayService│  │OrderService+Outbox│   │
│   │  JwtService  │  │Category/Redis│  │  CartService │  │OutboxPublisher   │    │
│   └──────┬───────┘  └──────┬───────┘  └──────┬───────┘  └──────┬───────────┘    │
│          │                 │                 │                 │                  │
│   ┌──────┴─────────────────┴─────────────────┴─────────┐       │                 │
│   │                Spring Data JPA                      │       │                 │
│   │          (UserRepo, ProductRepo, OrderRepo,         │       │                 │
│   │           CategoryRepo)                             │       │                 │
│   └──────────────────────┬──────────────────────────────┘       │                 │
│                          │                                      │                 │
└──────────────────────────┼──────────────────────────────────────┼─────────────────┘
                           │                                      │
              ┌────────────▼────────────┐            ┌────────────▼────────────────┐
              │     MySQL / PostgreSQL  │            │     Apache Kafka (KRaft)    │
              │     + Redis Cache-Aside │            │  Topic: order-events (.DLT) │
              │  ┌───────┐ ┌──────────┐ │            │                             │
              │  │ users │ │ product  │ │            │  ┌───────────────────────┐  │
              │  └───────┘ └──────────┘ │            │  │ EmailNotification     │  │
              │  ┌────────┐ ┌────────┐  │            │  │ Consumer              │──┼──▶ Resend API
              │  │ orders │ │cart/outbox│            │  └───────────────────────┘  │
              │                         │            │  ┌───────────────────────┐  │
              └─────────────────────────┘            │  │ InventoryUpdate       │  │
                                                     │  │ Consumer              │──┼──▶ Stock Update
                                                     │  └───────────────────────┘  │
                                                     └────────────────────────────┘
```

---

## ⚙️ Tech Stack

### Backend

| Technology | Purpose |
|:---|:---|
| **Java 21** | Core language with modern features (records, pattern matching, virtual threads) |
| **Spring Boot 3.3** | Application framework with auto-configuration and embedded Tomcat |
| **Spring Security** | Authentication & authorization with JWT-based stateless sessions |
| **Spring Data JPA** | ORM layer with Hibernate for database operations (`users`, `product`, `categories`, `cart_items`, `orders`, `outbox_events`, `processed_events`) |
| **Spring Data Redis** | Cache-aside product caching (`products::all`, `product::<id>`) with graceful DB fallback |
| **Spring Kafka** | Kafka producer/consumer integration with Dead Letter Topic (`.DLT`) recovery |
| **Spring Boot Actuator & Micrometer** | Exposes `/actuator/health` and `/actuator/prometheus` observability endpoints |
| **Resend HTTP API** | HTTPS-based transactional email delivery (bypasses Render outbound SMTP port blocking) |
| **JJWT (0.12.6)** | JWT token generation, signing, and validation |
| **Razorpay Java SDK** | Server-side payment order creation and verification |
| **Lombok** | Boilerplate reduction — `@Data`, `@NoArgsConstructor`, `@AllArgsConstructor` |
| **PostgreSQL Driver** | JDBC driver for Neon Cloud PostgreSQL database connectivity |
| **Maven** | Build tool and dependency management |

### Frontend

| Technology | Purpose |
|:---|:---|
| **React 18** | Component-based UI library with hooks and Context API |
| **Vite 5** | Lightning-fast dev server with HMR and optimized builds |
| **React Router DOM 6** | Client-side routing with protected route guards |
| **Axios** | HTTP client with JWT interceptor for automatic token injection |
| **Bootstrap 5** | Responsive UI framework with grid system and components |
| **React Bootstrap** | Bootstrap components as React elements |
| **Bootstrap Icons** | Icon library for UI elements |

### Infrastructure & Services

| Technology | Purpose |
|:---|:---|
| **Apache Kafka (KRaft)** | Event streaming platform — Aiven Cloud Kafka (SASL_SSL) with custom JVM truststore |
| **Redis** | In-memory cache-aside store for product catalog queries |
| **Neon PostgreSQL** | Cloud PostgreSQL primary relational database |
| **Razorpay** | Payment gateway for Indian Rupee transactions |
| **Resend Email API** | Transactional email delivery over HTTPS (Port 443) |

---

## 🌟 Key Features

### 🛍️ User Shopping Experience

- **JWT Authentication** — Stateless, secure register/login with BCrypt password hashing and role-based access tokens
- **Product Browsing** — Browse all products with image rendering, category-based filtering, and real-time keyword search
- **Shopping Cart** — Add products with quantity management, dynamic price calculation, and persistent cart state
- **Secure Checkout** — Integrated Razorpay payment gateway with order creation, payment verification, and confirmation
- **Order History** — View past orders with payment IDs, timestamps, and itemized details

### 🔐 Enterprise-Grade Security

- **JWT Filter Chain** — Every request passes through a custom `JwtFilter` that validates tokens before reaching controllers
- **Role-Based Access Control** — `USER` and `ADMIN` roles with Spring Security's `hasRole()` authorization
- **BCrypt Hashing** — Passwords stored with BCrypt (strength 12) — never in plain text
- **CORS Configuration** — Restricted cross-origin access to authorized frontend origins only
- **Auto-Redirect on 401/403** — Axios interceptor automatically clears tokens and redirects to login on unauthorized responses

### 👨‍💼 Admin Dashboard (`/admin`)

- **Category Management** — Full CRUD operations for product categories
- **Product Management** — Create, read, update, delete products with multipart image upload
- **User Management** — View all registered users and delete accounts
- **Order Management** — View all orders across all users with payment details
- **Stock Tracking** — Inventory automatically updated via Kafka consumers on order placement

### 📨 Event-Driven Architecture (Transactional Outbox + Apache Kafka)

- **`OrderService` + `OutboxPublisher`** — Saves the order, clears `cart_items`, and persists an `OutboxEvent` in one ACID transaction; `OutboxPublisher` polls every 5s and publishes `OrderPlacedEvent` to topic `order-events`
- **`EmailNotificationConsumer`** — Listens to `order-events` and sends HTML order confirmation emails via the **Resend HTTP API**
- **`InventoryUpdateConsumer`** — Deduplicates events via `processed_events`, decrements product stock using JPA `@Version` optimistic locking, and routes persistent failures to `order-events.DLT`
- **Fault-Tolerant** — Kafka is configured with `fatalIfBrokerNotAvailable=false` so the app starts even without Kafka running

### ⚡ Performance & Load Testing Benchmarks

| Test Parameter | **Without Kafka (Synchronous Mode)** | **With Kafka (Event-Driven Mode)** | **Improvement** |
| :--- | :--- | :--- | :--- |
| **HTTP `/checkout` Latency** | **~8,420 ms** (8.42s per order under load) | **~15 ms – 40 ms** | ⚡ **~95% Latency Drop** |
| **System Throughput** | **~1.2 requests/sec** (Tomcat threads wait for SMTP mail I/O) | **~100+ requests/sec** | 🚀 **~80x Capacity Increase** |
| **Downstream Fault Tolerance** | ❌ SMTP failure/delay blocks HTTP checkout | ✅ 0% HTTP failure rate (Background consumer retries) | 🛡️ **Complete Fault Isolation** |

#### Included Load Testing Tools:
- 🧪 **`benchmark.js`**: Automated Node.js benchmark runner with auto-JWT registration and latency statistics (`node benchmark.js`).
- ⚡ **`k6-script.js`**: Grafana k6 load test script simulating 50 concurrent Virtual Users over 20s (`k6 run k6-script.js`).

---

## 📁 Project Structure

```
Full-Stack-E-Commerce-Application/
├── backend/                                    # Spring Boot REST API
│   ├── src/main/java/com/likhith/ecomproj/
│   │   ├── config/                             # Security, JWT, Redis, Kafka & Observability
│   │   │   ├── CorrelationIdFilter.java        # X-Correlation-ID request tracing & MDC
│   │   │   ├── GlobalExceptionHandler.java       # Centralized @RestControllerAdvice error handler
│   │   │   ├── JwtFilter.java                  # JWT token validation filter
│   │   │   ├── KafkaConfig.java                # Kafka producer factory & admin
│   │   │   ├── KafkaConsumerConfig.java        # Kafka DLT & retry error handler
│   │   │   ├── RedisConfig.java                # Redis CacheManager & graceful fallback
│   │   │   └── SecurityConfig.java             # Spring Security filter chain & CORS
│   │   ├── controller/                         # REST API endpoint handlers
│   │   │   ├── AuthController.java             # /api/auth — Register & Login
│   │   │   ├── ProductController.java          # /api/product(s) — Product CRUD, Pagination & Search
│   │   │   ├── CategoryController.java         # /api/categories — Authenticated category listing
│   │   │   ├── CartController.java             # /api/cart — DB-backed cart operations
│   │   │   ├── PaymentController.java          # /api/payments — Server-calculated Razorpay orders
│   │   │   ├── WebhookController.java          # /api/payments/webhook — Razorpay webhook handler
│   │   │   ├── OrderController.java            # /api/orders — Checkout & Order history
│   │   │   ├── AdminCategoryController.java    # /api/admin/categories — Admin category CRUD
│   │   │   ├── AdminUserController.java        # /api/admin/users — Admin user management
│   │   │   └── TestEmailController.java        # /api/test — Legacy SMTP debugging endpoint
│   │   ├── dto/                                # API Request/Response DTOs
│   │   │   ├── ApiErrorResponse.java           # Standardized error payload
│   │   │   ├── CheckoutRequest.java            # Checkout input DTO
│   │   │   ├── OrderResponseDTO.java           # Clean order response DTO
│   │   │   ├── ProductSummaryDTO.java          # Lightweight product DTO (no BLOB)
│   │   │   └── UserResponseDTO.java            # Safe user DTO (no password hash)
│   │   ├── model/                              # JPA Entities & Event Models
│   │   │   ├── User.java                       # User entity (id, username, password, email, role)
│   │   │   ├── Product.java                    # Product entity (@Lob image, @Version optimistic lock)
│   │   │   ├── Category.java                   # Category entity
│   │   │   ├── CartItem.java                   # DB-persisted cart item entity
│   │   │   ├── OrderEntity.java                # Persisted order record
│   │   │   ├── OrderStatus.java                # Order lifecycle enum
│   │   │   ├── OutboxEvent.java                # Transactional outbox table entity
│   │   │   ├── ProcessedEvent.java             # Idempotent consumer tracking entity
│   │   │   └── OrderPlacedEvent.java           # Kafka event DTO with nested OrderItem
│   │   ├── repo/                               # Spring Data JPA Repositories
│   │   │   ├── UserRepo.java                   # User database queries
│   │   │   ├── ProductRepo.java                # Product queries (DTO projection & keyword search)
│   │   │   ├── CategoryRepo.java               # Category database queries
│   │   │   ├── CartItemRepo.java               # DB cart queries
│   │   │   ├── OrderRepo.java                  # Order queries (by username, orderId, paymentId)
│   │   │   ├── OutboxEventRepo.java            # Pending outbox event queries
│   │   │   └── ProcessedEventRepo.java         # Processed event deduplication queries
│   │   └── service/                            # Business logic & Kafka producers/consumers
│   │       ├── UserService.java                # User registration & DTO mapping
│   │       ├── ProductService.java             # Product CRUD, Redis caching & optimistic locking
│   │       ├── CategoryService.java            # Category CRUD operations
│   │       ├── CartService.java                # Transactional DB cart service
│   │       ├── OrderService.java               # Idempotent checkout, server pricing & outbox
│   │       ├── OutboxPublisher.java            # Scheduled outbox-to-Kafka relay
│   │       ├── JwtService.java                 # JWT generation, validation & startup secret check
│   │       ├── MyUserDetailsService.java       # Spring Security UserDetailsService impl
│   │       ├── RazorPayService.java            # Razorpay SDK order creation & HMAC verification
│   │       ├── ResendEmailService.java         # Resend HTTP API email client
│   │       ├── OrderEventProducer.java         # Kafka producer — publishes OrderPlacedEvent
│   │       ├── EmailNotificationConsumer.java  # Kafka consumer — sends Resend confirmation emails
│   │       └── InventoryUpdateConsumer.java    # Kafka consumer — idempotent stock decrement
│   ├── src/main/resources/
│   │   └── application.properties              # DB, Kafka, Redis, Razorpay, Actuator config
│   ├── Dockerfile                              # Multi-stage Docker image + Aiven CA truststore
│   └── pom.xml                                 # Maven dependencies & build config
│
├── frontend/                                   # React + Vite SPA
│   ├── public/                                 # Static assets & HTML template
│   ├── src/
│   │   ├── components/                         # UI Components
│   │   │   ├── Home.jsx                        # Product grid with category filter & search
│   │   │   ├── Navbar.jsx                      # Navigation bar with category dropdown
│   │   │   ├── Product.jsx                     # Single product detail view
│   │   │   ├── Cart.jsx                        # Shopping cart with Razorpay checkout
│   │   │   ├── CheckoutPopup.jsx               # Checkout confirmation modal
│   │   │   ├── Login.jsx                       # Login & Registration forms
│   │   │   ├── AddProduct.jsx                  # Admin — Add new product form
│   │   │   ├── UpdateProduct.jsx               # Admin — Edit existing product
│   │   │   └── admin/                          # Admin Dashboard components
│   │   │       ├── AdminDashboard.jsx          # Admin layout with sidebar navigation
│   │   │       ├── AdminCategories.jsx         # Category management panel
│   │   │       ├── AdminProducts.jsx           # Product management panel
│   │   │       ├── AdminUsers.jsx              # User management panel
│   │   │       └── AdminOrders.jsx             # Order management panel
│   │   ├── Context/
│   │   │   └── Context.jsx                     # React Context for global state management
│   │   ├── axios.jsx                           # Axios instance with JWT interceptor
│   │   ├── App.jsx                             # Root component with routing & route guards
│   │   ├── App.css                             # Global application styles
│   │   ├── index.css                           # Root CSS reset
│   │   └── main.jsx                            # React DOM entry point
│   ├── index.html                              # HTML template
│   ├── vite.config.js                          # Vite configuration
│   └── package.json                            # NPM dependencies & scripts
│
├── .env.example                                  # Environment variable template
├── .gitignore                                  # Git ignore rules (node_modules, target, IDE files)
├── benchmark.js                                # Node.js checkout latency benchmark
├── k6-script.js                                # Grafana k6 load test (50 VUs / 20s)
├── docker-compose.monitoring.yml               # Prometheus + Grafana local monitoring stack
├── prometheus.yml                              # Prometheus scrape config (/actuator/prometheus)
├── DEPLOYMENT_GUIDE.md                         # Cloud deployment guide (Vercel/Render/Neon/Aiven)
├── EMAIL_SETUP.md                              # Resend & legacy SMTP email setup guide
├── PROJECT_DOCUMENTATION.md                    # Comprehensive architecture & API documentation
├── REDIS_INTEGRATION_GUIDE.md                  # Redis cache-aside integration guide
├── RUN_STEPS.md                                # Step-by-step run & verification instructions
├── vercel.json                                 # Root Vercel SPA rewrite configuration
└── README.md                                   # Project overview (this file)
```

---

## 🔌 API Endpoints Reference

### Authentication (`/api/auth`)

| Method | Endpoint | Description | Auth Required |
|:---|:---|:---|:---:|
| `POST` | `/register` | Create a new user account | No |
| `POST` | `/login` | Authenticate and receive JWT token | No |

### Products (`/api`)

| Method | Endpoint | Description | Auth Required |
|:---|:---|:---|:---:|
| `GET` | `/products` | Retrieve product summaries (optional `?page=&size=`) | No |
| `GET` | `/product/:id` | Get single product by ID | No |
| `GET` | `/product/:id/image` | Get product image binary | No |
| `GET` | `/products/search?keyword=` | Search products by keyword | No |
| `POST` | `/product` | Add a new product (multipart) | Admin |
| `PUT` | `/product/:id` | Update product details and image | Admin |
| `DELETE` | `/product/:id` | Delete a product | Admin |

### Categories (`/api/categories`)

| Method | Endpoint | Description | Auth Required |
|:---|:---|:---|:---:|
| `GET` | `/` | List all categories | Yes |

### Cart (`/api/cart`)

| Method | Endpoint | Description | Auth Required |
|:---|:---|:---|:---:|
| `GET` | `/` | Get authenticated user's DB cart items | Yes |
| `POST` | `/` | Add product to cart or increment quantity | Yes |
| `PUT` | `/:productId?quantity=` | Update cart item quantity | Yes |
| `DELETE` | `/:productId` | Remove item from cart | Yes |
| `DELETE` | `/` | Clear entire cart | Yes |

### Payments (`/api/payments`)

| Method | Endpoint | Description | Auth Required |
|:---|:---|:---|:---:|
| `POST` | `/create-order` | Create Razorpay order with server-calculated total | Yes |
| `POST` | `/webhook` | Razorpay payment webhook (`X-Razorpay-Signature`) | Signature |

### Orders (`/api/orders`)

| Method | Endpoint | Description | Auth Required |
|:---|:---|:---|:---:|
| `POST` | `/checkout` | Place order after payment success | Yes |
| `GET` | `/my-orders` | Get logged-in user's orders | Yes |
| `GET` | `/all` | Get all orders (admin view) | Admin |

### Admin — Categories (`/api/admin/categories`)

| Method | Endpoint | Description | Auth Required |
|:---|:---|:---|:---:|
| `GET` | `/` | List all categories | Admin |
| `GET` | `/:id` | Get category by ID | Admin |
| `POST` | `/` | Create a new category | Admin |
| `PUT` | `/:id` | Update a category | Admin |
| `DELETE` | `/:id` | Delete a category | Admin |

### Admin — Users (`/api/admin/users`)

| Method | Endpoint | Description | Auth Required |
|:---|:---|:---|:---:|
| `GET` | `/` | List all users | Admin |
| `GET` | `/:id` | Get user by ID | Admin |
| `DELETE` | `/:id` | Delete a user | Admin |

---

## 🚀 Getting Started

### Prerequisites

| Requirement | Version |
|:---|:---|
| Java | 21+ |
| Node.js | 18+ |
| MySQL | 8+ |
| Apache Kafka | 3.x (KRaft mode) |
| Maven | 3.8+ (or use included `mvnw`) |

### 1️⃣ Clone the Repository

```bash
git clone https://github.com/<your-username>/Full-Stack-E-Commerce-Application.git
cd Full-Stack-E-Commerce-Application
```

### 2️⃣ Database Setup

MySQL is the default database. The schema `ecom_proj` will be **auto-created** on first run.

```bash
# Ensure MySQL is running on port 3306
# Default credentials in application.properties:
#   username: root
#   password: root@123
```

> **Switching to PostgreSQL?** Uncomment the PostgreSQL section and comment out MySQL in `backend/src/main/resources/application.properties`.

### 3️⃣ Kafka Setup (KRaft Mode — No ZooKeeper)

```bash
# Generate a cluster UUID
kafka-storage.bat random-uuid

# Format the log directory
kafka-storage.bat format -t <GENERATED_UUID> -c config/kraft/server.properties

# Start the Kafka broker
kafka-server-start.bat config/kraft/server.properties
```

> **Note:** The app is configured to start even without Kafka running (`fatalIfBrokerNotAvailable=false`). Kafka features (email notifications, auto stock update) will be disabled until Kafka is available.

### 4️⃣ Backend Setup

```bash
cd backend

# Update application.properties with your credentials:
#   - Razorpay API key & secret
#   - Gmail address & app password
#   - Database credentials (if different from defaults)

# Build and run
mvn clean install -DskipTests
mvn spring-boot:run
```

> Backend starts at: **`http://localhost:8081`**

### 5️⃣ Frontend Setup

```bash
cd frontend

# Install dependencies
npm install

# Start development server
npm run dev
```

> Frontend starts at: **`http://localhost:5173`**

### 6️⃣ Create an Admin User

Register a user through the app normally, then promote them to admin:

```sql
UPDATE users SET role = 'ADMIN' WHERE username = 'your_admin_username';
```

---

## 🔧 Configuration

All backend configuration is centralized in `backend/src/main/resources/application.properties`:

| Property | Description | Default |
|:---|:---|:---|
| `server.port` | Backend API port | `8081` |
| `spring.datasource.url` | Database JDBC URL | `jdbc:mysql://localhost:3306/ecom_proj` |
| `spring.datasource.username` | Database username | `root` |
| `spring.datasource.password` | Database password | `root@123` |
| `razorpay.api.key` | Razorpay public key | *(your key)* |
| `razorpay.api.secret` | Razorpay secret key | *(your secret)* |
| `razorpay.webhook.secret` | Razorpay webhook HMAC secret | *(your webhook secret)* |
| `jwt.secret` | JWT signing secret (`JWT_SECRET`, ≥ 256 bits) | *(dev default)* |
| `spring.kafka.bootstrap-servers` | Kafka broker address | `localhost:9092` |
| `spring.data.redis.host` / `port` | Redis cache host & port | `localhost` / `6379` |
| `RESEND_API_KEY` | Resend HTTP API key for order emails | *(your key)* |
| `spring.mail.username` / `password` | Legacy Gmail SMTP (for `/api/test/send-email`) | *(optional)* |

> ⚠️ **Security**: Never commit real API keys or passwords to Git. Use environment variables or a `.env` file for production deployments.

---

## 📐 Frontend Routes

| Path | Component | Access | Description |
|:---|:---|:---|:---|
| `/login` | `Login` | Public | Login and registration page |
| `/` | `Home` | User | Product grid with search and category filter |
| `/product/:id` | `Product` | User | Single product detail view |
| `/cart` | `Cart` | User | Shopping cart with checkout |
| `/admin` | `AdminDashboard` | Admin | Admin panel (redirects to `/admin/categories`) |
| `/admin/categories` | `AdminCategories` | Admin | Category management |
| `/admin/products` | `AdminProducts` | Admin | Product management |
| `/admin/users` | `AdminUsers` | Admin | User management |
| `/admin/orders` | `AdminOrders` | Admin | Order management |
| `/add_product` | `AddProduct` | Admin | Add new product form |
| `/product/update/:id` | `UpdateProduct` | Admin | Edit product form |

---

## 📨 Event-Driven Flow (Transactional Outbox + Kafka)

```
User completes Razorpay payment (or Manual Checkout)
        │
        ▼
OrderController.checkout() ──▶ OrderService.checkout() [@Transactional]
        │
        ├──▶ Verify Razorpay HMAC signature & compute server-side total
        ├──▶ Save OrderEntity to DB (`orders` table)
        ├──▶ Clear user's `cart_items` rows in DB
        └──▶ Save PENDING OutboxEvent (`outbox_events` table)
                │
                ▼
         OutboxPublisher (@Scheduled 5s)
                │
                ▼
         Kafka Topic: "order-events" (with .DLT on failure)
                │
                ├──▶ EmailNotificationConsumer
                │         └──▶ Sends HTML confirmation email via Resend HTTP API
                │
                └──▶ InventoryUpdateConsumer
                          └──▶ Checks `processed_events` & decrements stock via @Version
```

---

## 🤝 Contributing

1. Fork the repository
2. Create a feature branch (`git checkout -b feature/amazing-feature`)
3. Commit your changes (`git commit -m 'Add amazing feature'`)
4. Push to the branch (`git push origin feature/amazing-feature`)
5. Open a Pull Request

---

## 📄 License

This project is licensed under the MIT License — see the [LICENSE](LICENSE) file for details.

---

<p align="center">
  Built by <strong>Likhith</strong>
</p>
