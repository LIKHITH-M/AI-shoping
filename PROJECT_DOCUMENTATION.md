# 🛒 Full-Stack E-Commerce Application — Comprehensive Project Documentation

---

## 1. Project Overview

### What is this project?
The **Full-Stack E-Commerce Application** is a production-ready, cloud-deployed, multi-role online retail platform designed to deliver a seamless shopping experience for customers while giving administrators full control over inventory, catalog categories, user accounts, and customer orders. It is engineered using **Spring Boot 3.3.2 (Java 21)** on the backend and **React 18 with Vite 5** on the frontend, supported by **Redis** cache-aside acceleration, a **Transactional Outbox** + **Apache Kafka** event-streaming pipeline (KRaft locally / Aiven SASL_SSL in cloud), **Resend HTTP API** email delivery, and **Prometheus + Grafana** observability.

### What business problem does it solve?
In modern retail e-commerce, synchronous checkout flows can suffer from slow external I/O (payment verification, email API calls), dual-write data loss between databases and message brokers, race conditions during concurrent stock decrements or cart updates, and client-side price tampering.
This application solves those challenges:
1. **Decoupled Reliable Event Processing (Transactional Outbox + Kafka):** Checkout saves the order, clears the database cart, and records an `OutboxEvent` inside a single ACID database transaction. A scheduled `OutboxPublisher` polls and publishes `OrderPlacedEvent` messages to Kafka, guaranteeing at-least-once event delivery without blocking checkout HTTP latency.
2. **Idempotency & Concurrency Control:** Prevents duplicate orders (via `orderId`/`paymentId` checks), duplicate Kafka stock deductions (via the `processed_events` table), concurrent stock lost-updates (via JPA `@Version` optimistic locking with retry + Dead Letter Topic `.DLT`), and duplicate cart rows (via `@Transactional` + unique constraint handling).
3. **Server-Side Financial & Payment Security:** Prices and order totals are strictly computed on the server from database product records—never trusted from client payloads. Razorpay payment callbacks and webhooks are cryptographically verified with HMAC-SHA256.
4. **High-Performance Catalog Reads (DTO Projections + Redis Caching):** Product listings use `ProductSummaryDTO` (excluding binary `imageData` blobs), support optional pagination, and cache hot reads in Redis with automatic write-through eviction and graceful fallback to the database if Redis is unavailable.
5. **Secure Multi-Role Access:** Enforces stateless JWT authentication and role-based separation between shoppers (`USER`) and store operators (`ADMIN`).

### Who are the intended users?
* **Shoppers / Customers (`USER` role):** Individuals who register/log in, browse products, filter by category, perform live keyword searches, manage a database-persisted cart, and purchase items using Razorpay or manual checkout.
* **Store Administrators (`ADMIN` role):** Store managers who create, edit, and delete product listings (with binary image uploads), manage product categories, audit user accounts, and monitor customer orders across the platform.
* **Guests / Visitors:** Unauthenticated users who reach the app and are routed to `/login` to authenticate before accessing shopping or admin features.

### What are the core features?
* **JWT Stateless Authentication & RBAC:** Registration (enforcing `USER` role) and dual-tab login (User vs. Admin) powered by `BCryptPasswordEncoder(12)` and HMAC-SHA256 JWT tokens validated against a required `JWT_SECRET`.
* **Product Catalog, Pagination & Redis Caching:** Interactive grid displaying product cards with on-demand image previews, category filtering, lightweight `ProductSummaryDTO` payloads, optional `?page=&size=` pagination, and Redis cache-aside caching (`products::all` 10m TTL, `product::<id>` 30m TTL) with graceful DB fallback.
* **Live Keyword Search:** Real-time case-insensitive search matching product `name`, `description`, `brand`, and `category`.
* **Database-Backed Persistent Cart:** User carts are stored in the `cart_items` table via the `CartItem` entity, `CartService`, and `/api/cart` REST endpoints—persisting across sessions and clearing atomically inside the checkout transaction.
* **Dual Checkout & Webhook Verification:** Integrated **Razorpay** payment gateway (with server-side total calculation, checkout HMAC signature verification, and `POST /api/payments/webhook` idempotent payment confirmation) plus **Manual Checkout** (`PAY_MANUAL_*`) for testing.
* **Transactional Outbox & Event-Driven Kafka Pipeline:** `OrderService` writes `OutboxEvent` records (`outbox_events`), `OutboxPublisher` drains them every 5 seconds to Kafka topic `order-events`, and two independent consumer groups process them concurrently:
  * `EmailNotificationConsumer` (`email-group`): Sends HTML order confirmation emails via **Resend HTTP API** (`ResendEmailService` over HTTPS port 443).
  * `InventoryUpdateConsumer` (`inventory-group`): Deduplicates via `processed_events`, decrements `stockQuantity` via JPA `@Version` optimistic locking, marks `available = false` at zero stock, and routes persistent failures to `order-events.DLT`.
* **Observability, Testing & Load Benchmarking:** Exposes `/actuator/health`, `/actuator/info`, `/actuator/prometheus`, and `/actuator/metrics` (with `docker-compose.monitoring.yml` for Prometheus & Grafana) plus `X-Correlation-ID` request tracing (`CorrelationIdFilter`). Includes 10 JUnit 5/Mockito/H2 backend test suites, Playwright E2E tests (`frontend/e2e/checkout.spec.js`), GitHub Actions CI (`.github/workflows/ci.yml`), a Node.js benchmark (`benchmark.js`), and a Grafana `k6` load test (`k6-script.js`).
* **Comprehensive Admin Control Panel (`/admin`):**
  * **Category CRUD:** Add, rename, and remove categories.
  * **Product CRUD:** Add/edit/delete products with multipart binary image upload and live 5-second auto-refresh stock badges.
  * **User Management:** View all user accounts (`UserResponseDTO` without password hashes) and remove non-admin users.
  * **Order Tracking:** Real-time table of all customer orders (`OrderResponseDTO`) with auto-refresh every 5 seconds.

### Complete Workflow from User Perspective

```
[ Visitor / Shopper ]
        │
        ▼
   Open App (http://localhost:5173) ──► Redirected to /login
        │
        ├── Register new account (Username, Email, Password)
        │
        └── Select "User Login" ──► Enter Credentials ──► Receive JWT Token
                │
                ▼
           Home Page (/)
                │
                ├── Filter by Category / Live Keyword Search
                ├── Click Product Card ──► View Details (/product/:id)
                └── Click "Add to Cart" ──► POST /api/cart (Saved to `cart_items` DB table)
                        │
                        ▼
                   Cart Page (/cart)
                        │
                        ├── Adjust item quantities (PUT /api/cart/{productId}) or remove items
                        │
                        ├── Choose Checkout Method:
                        │     ├── [ Option A: Pay with Razorpay ]
                        │     │      └─► POST /api/payments/create-order (Server calculates total)
                        │     │      └─► Razorpay Payment Modal ──► Returns paymentId, orderId, signature
                        │     │
                        │     └── [ Option B: Manual Checkout ]
                        │            └─► Opens Checkout Summary Modal ──► Confirm Purchase (`PAY_MANUAL_*`)
                        │
                        ▼
                 POST /api/orders/checkout
                        │
                        ├── OrderService (@Transactional):
                        │     1. Idempotency check (orderId / paymentId)
                        │     2. Server-side price & stock validation
                        │     3. Razorpay HMAC signature verification (unless PAY_MANUAL_*)
                        │     4. Save OrderEntity (`orders` table: PAID or PLACED)
                        │     5. Clear user's `cart_items` rows
                        │     6. Save OutboxEvent (`outbox_events` table: PENDING)
                        │
                        ▼
                 OutboxPublisher (@Scheduled every 5s) ──► Kafka topic `order-events`
                        │
                        ├── [ Async Consumer 1 ] EmailNotificationConsumer ──► Resend HTTP API ──► Confirmation Email
                        └── [ Async Consumer 2 ] InventoryUpdateConsumer   ──► `processed_events` check + Optimistic Lock stock update
```

---

## 2. High-Level Architecture

### Architecture Description
The system is built as a decoupled single-page application (SPA) backed by a RESTful Spring Boot backend, a Redis cache layer, a relational database, and an asynchronous Kafka event pipeline.

* **Frontend:** Built with **React 18** and **Vite 5**. Uses **React Router DOM v6** for client-side routing (`UserRoute` and `AdminRoute` guards), **Bootstrap 5** / **React Bootstrap** / **Bootstrap Icons** for UI, and **Axios** with interceptors to attach `Authorization: Bearer <JWT>` headers and redirect on `401`/`403` responses. Deployed to **Vercel** with SPA rewrite rules (`vercel.json` / `frontend/vercel.json`).
* **Backend:** Built on **Spring Boot 3.3.2** using **Java 21**. Features stateless **Spring Security** with `JwtFilter`, `CorrelationIdFilter` for `X-Correlation-ID` log tracing, `GlobalExceptionHandler` (`@RestControllerAdvice`) returning standardized `ApiErrorResponse` JSON errors, **Spring Data JPA** with Hibernate, and **Spring Boot Actuator** + **Micrometer Prometheus**. Containerized via `backend/Dockerfile` (including Aiven CA truststore import) for **Render**.
* **Caching Layer (Redis):** Configured via `RedisConfig` (`GenericJackson2JsonRedisSerializer`, `StringRedisSerializer`). Caches product summaries (`products::all`, 10m TTL) and individual products (`product::<id>`, 30m TTL) with a custom `CacheErrorHandler` that logs cache errors and falls back transparently to the database.
* **Database Layer:** Supports **MySQL 8+** (local default) and **PostgreSQL** (Neon Cloud in production), plus **H2** in-memory for tests. JPA manages tables (`users`, `product`, `categories`, `cart_items`, `orders`, `outbox_events`, `processed_events`) with `ddl-auto=update` and performance indexes. Product images are stored as binary `@Lob` columns.
* **Event Bus (Apache Kafka):** Runs in ZooKeeper-less KRaft mode locally or Aiven Kafka (`SASL_SSL` / `SCRAM-SHA-256`) in cloud production. `OutboxPublisher` publishes `OrderPlacedEvent` messages to `order-events`. Two consumer groups (`email-group` and `inventory-group`) consume events asynchronously, backed by `KafkaConsumerConfig` (`DefaultErrorHandler` + `DeadLetterPublishingRecoverer` sending failures after 3 retries to `order-events.DLT`).
* **External Services:**
  * **Razorpay Payment Gateway:** Server-side order creation and HMAC-SHA256 payment/webhook signature verification (`com.razorpay:razorpay-java`), paired with the client-side Razorpay Checkout modal (`checkout.js`).
  * **Resend HTTP API:** Transactional HTML email delivery over HTTPS (Port 443) via `ResendEmailService`, avoiding outbound SMTP port blocks on free-tier PaaS hosts. (Legacy `JavaMailSender` remains wired only for `/api/test/send-email`.)

### Architecture Diagram (Mermaid)

```mermaid
graph TD
    subgraph Client ["Client Layer (Browser / Vercel)"]
        UI["React 18 + Vite 5 SPA"]
        CTX["Context API (Cart & Product State)"]
        AXI["Axios + JWT Interceptor"]
        UI --> CTX
        CTX --> AXI
    end

    subgraph Backend ["Backend Layer (Spring Boot 3.3.2 / Java 21 / Render)"]
        CID["CorrelationIdFilter (X-Correlation-ID)"]
        SEC["Spring Security Filter Chain"]
        JWT["JwtFilter (Token Validation)"]
        ERR["GlobalExceptionHandler (ApiErrorResponse)"]

        AC["AuthController (/api/auth)"]
        PC["ProductController (/api/products, /api/product)"]
        CC["CategoryController (/api/categories)"]
        CART["CartController (/api/cart)"]
        PAY["PaymentController (/api/payments)"]
        WH["WebhookController (/api/payments/webhook)"]
        OC["OrderController (/api/orders)"]
        ADC["Admin Controllers (/api/admin/*)"]
        ACT["Actuator (/actuator/prometheus, /health)"]

        SVC["Services (UserService, ProductService, CartService,\nOrderService, RazorPayService, CategoryService)"]
        OUTBOX["OutboxPublisher (@Scheduled 5s)"]
        PROD["OrderEventProducer"]

        CID --> SEC --> JWT
        JWT --> AC & PC & CC & CART & PAY & WH & OC & ADC
        AC & PC & CC & CART & PAY & WH & OC & ADC --> SVC
        OUTBOX --> PROD
    end

    subgraph CacheAndDB ["Cache & Database Layer"]
        REDIS[("Redis Cache\n(products::all, product::id)")]
        DB[("MySQL 8+ / Neon PostgreSQL\nusers, product, categories, cart_items,\norders, outbox_events, processed_events")]
        SVC <--> REDIS
        SVC <--> DB
        OUTBOX <--> DB
    end

    subgraph Messaging ["Event Streaming Layer"]
        KAFKA["Apache Kafka (KRaft / Aiven SASL_SSL)\nTopic: order-events (+ .DLT)"]
        PROD -- "Publish OrderPlacedEvent" --> KAFKA
    end

    subgraph Consumers ["Async Background Workers"]
        EC["EmailNotificationConsumer\n(Group: email-group)"]
        IC["InventoryUpdateConsumer\n(Group: inventory-group)"]
        KAFKA --> EC
        KAFKA --> IC
    end

    subgraph External ["External & Monitoring Services"]
        RZP["Razorpay API\n(Orders & Webhooks)"]
        RESEND["Resend HTTP API\n(HTTPS Port 443)"]
        MON["Prometheus + Grafana\n(Scrapes /actuator/prometheus)"]

        PAY -- "SDK Order Creation" --> RZP
        RZP -- "Webhook POST" --> WH
        EC -- "Send HTML Email" --> RESEND
        IC -- "Idempotent Stock Update (@Version)" --> DB
        MON -. "Scrape Metrics" .-> ACT
    end

    AXI -- "HTTPS / REST API" --> CID
```

---

## 3. Complete User Journey

```
User opens website (http://localhost:5173)
        ↓
App checks localStorage for 'token'
        ↓
No token found → UserRoute / AdminRoute redirects to /login
        ↓
User selects "User Login" or "Create Account"
        ↓
User enters registration details (Username, Email, Password) → POST /api/auth/register → DB saves user (role forced to USER, BCrypt strength 12)
        ↓
User enters credentials → POST /api/auth/login → Server returns JWT token & user details
        ↓
Frontend saves token, username, email, role in localStorage → Redirects to Home Page (/)
        ↓
Home Page loads catalog → GET /api/products (Redis-cached ProductSummaryDTO list) → Renders cards & fetches images (GET /api/product/{id}/image)
        ↓
User filters by category via Navbar dropdown → GET /api/categories → Catalog displays matching items
        ↓
User types in Search bar → GET /api/products/search?keyword=... → Real-time search suggestions display
        ↓
User clicks product card → Navigates to /product/:id → GET /api/product/{id} (Redis-cached) → Renders full details, price, description, stock count
        ↓
User clicks "Add to Cart" → POST /api/cart → Saved to `cart_items` table in DB → Context refreshes cart via GET /api/cart
        ↓
User clicks Cart icon → Navigates to /cart → Displays item list, unit prices, +/- quantity buttons (PUT /api/cart/{productId}), remove buttons, and Grand Total
        ↓
User clicks "Pay with Razorpay" OR "Checkout (Manual)"
        ├───────────────────────────────────────────────────────┐
        ▼                                                       ▼
[ Pay with Razorpay ]                                    [ Manual Checkout ]
        ↓                                                       ↓
POST /api/payments/create-order                          User reviews order summary in CheckoutPopup modal
        ↓                                                       ↓
Backend computes total strictly from DB & calls Razorpay SDK  User clicks "Confirm Purchase"
        ↓                                                       ↓
Client opens Razorpay payment modal                      POST /api/orders/checkout (paymentId = PAY_MANUAL_*)
        ↓                                                       │
User completes payment → Receives signature                     │
        ↓                                                       │
POST /api/orders/checkout (includes razorpaySignature)          │
        ├───────────────────────────────────────────────────────┘
        ▼
OrderService.checkout() executes in ONE @Transactional DB commit:
1. Checks idempotency on orderId and paymentId
2. Validates stock and computes totalAmount strictly from DB product prices
3. Verifies Razorpay HMAC-SHA256 signature (unless PAY_MANUAL_*)
4. Saves OrderEntity to `orders` table (status = PAID or PLACED)
5. Deletes user's rows from `cart_items` table
6. Inserts PENDING OutboxEvent into `outbox_events` table
        ↓
OutboxPublisher (@Scheduled every 5s) reads PENDING outbox events → Publishes OrderPlacedEvent to Kafka topic `order-events` → Marks PUBLISHED
        ↓
Kafka consumers process event concurrently:
├── EmailNotificationConsumer → Builds HTML order summary → Dispatches via ResendEmailService (HTTPS API)
└── InventoryUpdateConsumer   → Checks `processed_events` for duplicates → Decrements stockQuantity via @Version optimistic locking → Marks available=false if stock hits 0 → Records `processed_events` row
        ↓
Frontend calls fetchCart() (now empty) → Displays confirmation alert → Catalog refreshes updated stock counts
```

---

## 4. Complete Feature Breakdown

### 1. JWT Authentication & Role-Based Security
* **Purpose:** Provides secure user registration, password hashing, stateless token generation, and role enforcement.
* **Who uses it:** All users (Shoppers & Administrators).
* **Inputs:** Registration payload (`username`, `password`, `email`) or Login payload (`username`, `password`).
* **Outputs:** JWT authorization token string (10-hour expiry), `role` (`USER` or `ADMIN`), `email`, `username`.
* **Dependencies:** Spring Security, `BCryptPasswordEncoder(12)`, JJWT `0.12.6`, `JwtService`, `JwtFilter`, `UserRepo`.
* **Connected Pages:** `/login`.
* **Connected APIs:** `POST /api/auth/register`, `POST /api/auth/login`.
* **Database Tables Used:** `users`.

### 2. Product Catalog Browsing, Pagination & Redis Caching
* **Purpose:** Serves product listings efficiently without transferring heavy binary images in list queries and caches hot catalog reads in Redis.
* **Who uses it:** Shoppers (`USER`) and Administrators (`ADMIN`).
* **Inputs:** Optional `page` & `size` query parameters, optional category filter.
* **Outputs:** `List<ProductSummaryDTO>` or `Page<ProductSummaryDTO>` plus on-demand binary images.
* **Dependencies:** `ProductService`, `ProductRepo`, `RedisConfig` (`CacheManager` with graceful `CacheErrorHandler` fallback), `CategoryService`.
* **Connected Pages:** `/` (Home), `Navbar`, `/admin/products`.
* **Connected APIs:** `GET /api/products`, `GET /api/product/{id}`, `GET /api/product/{id}/image`, `GET /api/categories`.
* **Database Tables Used:** `product`, `categories` (plus Redis keys `products::all` and `product::<id>`).

### 3. Real-Time Product Keyword Search
* **Purpose:** Allows shoppers to quickly locate items by searching titles, descriptions, brands, and categories.
* **Who uses it:** Shoppers (`USER` role).
* **Inputs:** Search keyword string (`keyword`).
* **Outputs:** Filtered list of matching `Product` objects.
* **Dependencies:** `ProductService`, `ProductRepo` (case-insensitive JPQL `LOWER(...)` query across `name`, `description`, `brand`, `category`).
* **Connected Pages:** `Navbar` (Search input dropdown).
* **Connected APIs:** `GET /api/products/search?keyword={keyword}`.
* **Database Tables Used:** `product`.

### 4. Database-Backed Cart Management & Concurrency Safety
* **Purpose:** Persists each user's shopping cart in the relational database, prevents duplicate row creation under concurrent requests, and validates stock limits.
* **Who uses it:** Shoppers (`USER` role).
* **Inputs:** `productId`, `quantity` adjustments, item/cart removals.
* **Outputs:** Persisted `CartItem` rows scoped to authenticated `username`.
* **Dependencies:** `CartController`, `CartService` (`@Transactional` + `DataIntegrityViolationException` race fallback), `CartItemRepo`, React `AppContext`.
* **Connected Pages:** `/cart`, `/product/:id`, `/`.
* **Connected APIs:** `GET /api/cart`, `POST /api/cart`, `PUT /api/cart/{productId}`, `DELETE /api/cart/{productId}`, `DELETE /api/cart`.
* **Database Tables Used:** `cart_items`, `product`.

### 5. Razorpay Payment Gateway & Webhook Verification
* **Purpose:** Processes online payments securely with server-side amount calculation, client callback HMAC signature verification, and idempotent asynchronous webhook updates.
* **Who uses it:** Shoppers (`USER` role) and Razorpay webhook servers.
* **Inputs:** Cart/checkout items, currency (`INR`), receipt ID, Razorpay signature (`razorpaySignature` / `X-Razorpay-Signature`).
* **Outputs:** Razorpay Order JSON, `razorpayKeyId`, `serverCalculatedAmount`, verified `PAID` order status.
* **Dependencies:** `PaymentController`, `WebhookController`, `RazorPayService`, `OrderService`, Razorpay Java SDK (`1.4.8`), Razorpay `checkout.js`.
* **Connected Pages:** `/cart`.
* **Connected APIs:** `POST /api/payments/create-order`, `POST /api/payments/webhook`, `POST /api/orders/checkout`.
* **Database Tables Used:** `orders`, `product`, `cart_items`.

### 6. Transactional Outbox & Event-Driven Order Processing
* **Purpose:** Guarantees zero lost order events on checkout while decoupling email delivery and inventory deduction from the HTTP checkout path.
* **Who uses it:** Internal backend execution upon checkout.
* **Inputs:** `CheckoutRequest` (`paymentId`, `orderId`, `email`, `razorpaySignature`, `items`).
* **Outputs:** `OrderResponseDTO` (`PAID` or `PLACED`), `OutboxEvent` published to Kafka `order-events`, HTML confirmation email via Resend, and idempotent optimistic-locked stock updates (with `.DLT` fallback).
* **Dependencies:** `OrderService`, `OutboxPublisher`, `OrderEventProducer`, `EmailNotificationConsumer`, `ResendEmailService`, `InventoryUpdateConsumer`, `KafkaConsumerConfig`, Apache Kafka.
* **Connected Pages:** N/A (Background worker execution).
* **Connected APIs:** Triggered by `POST /api/orders/checkout`.
* **Database Tables Used:** `orders`, `cart_items`, `outbox_events`, `processed_events`, `product`.

### 7. Admin Category Management
* **Purpose:** Allows administrators to create, update, and delete product categories.
* **Who uses it:** Store Administrators (`ADMIN` role).
* **Inputs:** Category `name`.
* **Outputs:** Updated list of categories.
* **Dependencies:** `AdminCategoryController`, `CategoryService`, `CategoryRepo`.
* **Connected Pages:** `/admin/categories`.
* **Connected APIs:** `GET /api/admin/categories`, `GET /api/admin/categories/{id}`, `POST /api/admin/categories`, `PUT /api/admin/categories/{id}`, `DELETE /api/admin/categories/{id}`.
* **Database Tables Used:** `categories`.

### 8. Admin Product Management & Image Upload
* **Purpose:** Gives administrators complete CRUD authority over inventory products, including binary image uploads, pricing, stock quantities, and cache invalidation.
* **Who uses it:** Store Administrators (`ADMIN` role).
* **Inputs:** Multipart form data (`product` JSON blob + `imageFile` binary).
* **Outputs:** Persisted product records and evicted Redis cache keys (`products::all`, `product::<id>`).
* **Dependencies:** `ProductController`, `ProductService`, `ProductRepo`, Spring Multipart Resolver.
* **Connected Pages:** `/admin/products`, `/add_product`, `/product/update/:id`, `/product/:id`.
* **Connected APIs:** `GET /api/products`, `POST /api/product`, `PUT /api/product/{id}`, `DELETE /api/product/{id}`.
* **Database Tables Used:** `product`.

### 9. Admin User Management
* **Purpose:** Enables administrators to audit registered user accounts (via `UserResponseDTO`, never exposing password hashes) and delete non-admin accounts.
* **Who uses it:** Store Administrators (`ADMIN` role).
* **Inputs:** Target user ID.
* **Outputs:** Updated user roster without sensitive credentials.
* **Dependencies:** `AdminUserController`, `UserService`, `UserRepo`.
* **Connected Pages:** `/admin/users`.
* **Connected APIs:** `GET /api/admin/users`, `GET /api/admin/users/{id}`, `DELETE /api/admin/users/{id}`.
* **Database Tables Used:** `users`.

### 10. Admin Order Audit & Real-Time Stock Tracking
* **Purpose:** Provides a centralized audit trail of all orders placed across all users (`OrderResponseDTO` with `OrderStatus`), auto-refreshing every 5 seconds.
* **Who uses it:** Store Administrators (`ADMIN` role).
* **Inputs:** None (Read-only polling).
* **Outputs:** Tabular view of all system orders.
* **Dependencies:** `OrderController`, `OrderService`, `OrderRepo`.
* **Connected Pages:** `/admin/orders`.
* **Connected APIs:** `GET /api/orders/all`.
* **Database Tables Used:** `orders`.

### 11. Observability, Request Tracing & Monitoring
* **Purpose:** Provides request-level correlation tracing in logs/headers and exposes JVM, HikariCP, HTTP, and Kafka metrics for Prometheus and Grafana.
* **Who uses it:** Operators / DevOps / Developers.
* **Inputs:** Optional incoming `X-Correlation-ID` header.
* **Outputs:** `X-Correlation-ID` response header, SLF4J MDC `correlationId`, JSON error payloads (`ApiErrorResponse`), `/actuator/health`, `/actuator/prometheus`.
* **Dependencies:** `CorrelationIdFilter`, `GlobalExceptionHandler`, Spring Boot Actuator, Micrometer Prometheus, `docker-compose.monitoring.yml`, `prometheus.yml`.

---

## 5. Every Page / Screen

### Page 1: `/login` (Authentication & Registration)
* **File:** [Login.jsx](file:///c:/Desktop/Projects/Full%20Stack%20E-commerce%20Application/frontend/src/components/Login.jsx)
* **Purpose:** Entry portal for users and administrators to log in or create a new account.
* **Visible UI Components:** Centered card overlay with gradient background, tab toggles ("User Login" vs. "Admin Login"), conditional email field for registration, success/error alert banners.
* **Buttons:** "User Login", "Admin Login", "Login" / "Register" submit button, toggle button between Login and Register modes.
* **Forms:** Credentials form with `username`, `password`, and optional `email` inputs.
* **User Actions:** Switch login mode, toggle between login and registration, submit credentials.
* **Backend APIs Called:** `POST /api/auth/register`, `POST /api/auth/login`.
* **Database Interaction:** Queries `users` table to authenticate credentials; inserts new `USER` row into `users` table on registration.
* **Navigation:** Redirects to `/` on user login; redirects to `/admin` on admin login.

### Page 2: `/` (Home / Product Catalog)
* **File:** [Home.jsx](file:///c:/Desktop/Projects/Full%20Stack%20E-commerce%20Application/frontend/src/components/Home.jsx)
* **Purpose:** Main shopping catalog showcasing available items with category filtering.
* **Visible UI Components:** Top Navbar (fixed), category-filtered product grid, product card components (image, brand, uppercase title, rupee price `₹`, "Add to Cart" / "Out of Stock" button), empty/error fallback placeholders.
* **Buttons:** "Add to Cart" button on available product cards; disabled "Out of Stock" button when `available` is `false`.
* **User Actions:** Click product card to view details; click "Add to Cart" to persist item via `/api/cart`; filter catalog via navbar category dropdown.
* **Backend APIs Called:** `GET /api/products`, `GET /api/product/{id}/image`, `POST /api/cart`, `GET /api/cart`.
* **Database Interaction:** Reads `product` records (cached in Redis) and inserts/updates `cart_items` rows.
* **Navigation:** Navigates to `/product/:id` on card click; navigates to `/cart` via navbar.

### Page 3: `/product/:id` (Product Details)
* **File:** [Product.jsx](file:///c:/Desktop/Projects/Full%20Stack%20E-commerce%20Application/frontend/src/components/Product.jsx)
* **Purpose:** Detailed view of a single product including description, listed date, stock count, and admin management options.
* **Visible UI Components:** Two-column split layout (product image on left; category, title, brand, description, price, stock count, listed date on right).
* **Buttons:** "Add to cart" / "Out of Stock" button, "Update" button (Admin only), "Delete" button (Admin only).
* **User Actions:** Add item to DB cart; navigate to product edit form (Admin); delete product (Admin).
* **Backend APIs Called:** `GET /api/product/{id}`, `GET /api/product/{id}/image`, `POST /api/cart`, `DELETE /api/product/{id}` (Admin).
* **Database Interaction:** Reads product details (cached in Redis) and binary image; updates `cart_items` on add; deletes row from `product` table if deleted by Admin.
* **Navigation:** Redirects to `/product/update/:id` on Update click; redirects to `/` on Delete click.

### Page 4: `/cart` (Shopping Bag & Checkout Hub)
* **File:** [Cart.jsx](file:///c:/Desktop/Projects/Full%20Stack%20E-commerce%20Application/frontend/src/components/Cart.jsx)
* **Purpose:** Shopping cart management screen displaying database-persisted cart items, price breakdown, quantity adjusters, and checkout trigger buttons.
* **Visible UI Components:** Itemized list of cart products with thumbnail images, brand names, titles, line prices (`₹`), quantity controls (`+` / `-`), trash remove buttons, Grand Total banner, dual checkout buttons.
* **Buttons:** Plus (`+`) quantity button, Minus (`-`) quantity button, Trash delete button, "Pay with Razorpay" button, "Checkout (Manual)" button.
* **Forms:** Includes embedded `CheckoutPopup` modal for manual checkout confirmation.
* **User Actions:** Increment/decrement quantity, remove items, launch Razorpay payment workflow, open manual checkout modal.
* **Backend APIs Called:** `GET /api/cart`, `PUT /api/cart/{productId}`, `DELETE /api/cart/{productId}`, `GET /api/product/{id}/image`, `POST /api/payments/create-order`, `POST /api/orders/checkout`.
* **Database Interaction:** Reads/updates/deletes `cart_items`; `checkout` atomically saves order to `orders`, clears `cart_items`, and writes `outbox_events`.
* **Navigation:** Renders `CheckoutPopup` modal; refreshes empty cart and catalog on checkout completion.

### Page 5: `/admin` (Admin Dashboard Shell)
* **File:** [AdminDashboard.jsx](file:///c:/Desktop/Projects/Full%20Stack%20E-commerce%20Application/frontend/src/components/admin/AdminDashboard.jsx)
* **Purpose:** Layout container providing top header and persistent left sidebar navigation for administrative management screens.
* **Visible UI Components:** Fixed top navigation bar with red "Admin Panel" brand badge and current logged-in username, left dark sidebar menu with navigation links, `<Outlet />` content region.
* **Buttons:** Logout button (`bi bi-box-arrow-right`).
* **User Actions:** Navigate between admin sub-panels (Categories, Products, Users, Orders), logout.
* **Backend APIs Called:** None directly (shell layout).
* **Navigation:** `/admin` index redirects to `/admin/categories`; sub-routes cover `/admin/categories`, `/admin/products`, `/admin/users`, `/admin/orders`. Non-admins redirect to `/login`.

### Page 6: `/admin/categories` (Category Management)
* **File:** [AdminCategories.jsx](file:///c:/Desktop/Projects/Full%20Stack%20E-commerce%20Application/frontend/src/components/admin/AdminCategories.jsx)
* **Purpose:** Administrative interface for viewing, creating, updating, and removing catalog categories.
* **Visible UI Components:** Add category input form, interactive data table listing category ID and Name, inline editing text box.
* **Buttons:** "Add", "Edit", "Save", "Cancel", "Delete".
* **Forms:** Form with `newCategory` text input.
* **User Actions:** Submit new category, edit name inline, save or cancel, delete category.
* **Backend APIs Called:** `GET /api/admin/categories`, `POST /api/admin/categories`, `PUT /api/admin/categories/{id}`, `DELETE /api/admin/categories/{id}`.
* **Database Interaction:** Full CRUD operations on `categories` table.
* **Navigation:** Remains within Admin Dashboard outlet.

### Page 7: `/admin/products` (Product Roster & Stock Audit)
* **File:** [AdminProducts.jsx](file:///c:/Desktop/Projects/Full%20Stack%20E-commerce%20Application/frontend/src/components/admin/AdminProducts.jsx)
* **Purpose:** Table listing all inventory products with live stock quantity badges, image thumbnails, availability status, and 5-second auto-refresh.
* **Visible UI Components:** Header with Refresh button and Add Product link, data table displaying ID, Thumbnail Image, Name, Brand, Category, Price (`₹`), Stock Badge (Green >5, Yellow 1–5, Red 0), Availability Badge (Yes/No), Action buttons.
* **Buttons:** "Refresh", "Add Product" (links to `/add_product`), Edit icon (`bi bi-pencil-fill`), Delete icon (`bi bi-trash3-fill`).
* **User Actions:** Trigger manual refresh, navigate to edit/add pages, delete product.
* **Backend APIs Called:** `GET /api/products`, `GET /api/product/{id}/image`, `DELETE /api/product/{id}`.
* **Database Interaction:** Reads from `product` (via `ProductSummaryDTO` / Redis cache); deletes row on confirmation and evicts cache.
* **Navigation:** Navigates to `/add_product` or `/product/update/:id`.

### Page 8: `/admin/users` (User Accounts Audit)
* **File:** [AdminUsers.jsx](file:///c:/Desktop/Projects/Full%20Stack%20E-commerce%20Application/frontend/src/components/admin/AdminUsers.jsx)
* **Purpose:** Displays registered system users (`UserResponseDTO`) and provides ability to revoke non-admin accounts.
* **Visible UI Components:** Data table with columns ID, Username, Email, Role Badge (`ADMIN` in red, `USER` in blue), Delete action button.
* **Buttons:** "Delete" button (disabled for accounts with role `ADMIN`).
* **User Actions:** Delete registered non-admin user account.
* **Backend APIs Called:** `GET /api/admin/users`, `DELETE /api/admin/users/{id}`.
* **Database Interaction:** Reads and deletes rows from `users` table.
* **Navigation:** Remains within Admin Dashboard outlet.

### Page 9: `/admin/orders` (Global Orders Audit)
* **File:** [AdminOrders.jsx](file:///c:/Desktop/Projects/Full%20Stack%20E-commerce%20Application/frontend/src/components/admin/AdminOrders.jsx)
* **Purpose:** Read-only audit log of all customer transactions with auto-refresh every 5 seconds.
* **Visible UI Components:** Data table showing Order ID, Username, Email, Total Amount (`₹`), Code-formatted Payment ID, Status badge (`PAID`, `PLACED`, etc.), Creation Date.
* **Buttons:** "Refresh" button.
* **User Actions:** Manually trigger table data refresh.
* **Backend APIs Called:** `GET /api/orders/all`.
* **Database Interaction:** Reads all records from `orders` table (mapped to `OrderResponseDTO`).
* **Navigation:** Remains within Admin Dashboard outlet.

### Page 10: `/add_product` (Standalone Product Creation Form)
* **File:** [AddProduct.jsx](file:///c:/Desktop/Projects/Full%20Stack%20E-commerce%20Application/frontend/src/components/AddProduct.jsx)
* **Purpose:** Form for adding new items with binary image attachments.
* **Visible UI Components:** Multi-column Bootstrap form with text inputs (Name, Brand, Description), number inputs (Price, Stock Quantity), category dropdown populated from backend, date picker (Release Date), file input (Image), availability checkbox.
* **Buttons:** "Submit" button.
* **Forms:** Form sending `multipart/form-data`.
* **User Actions:** Fill product fields, select binary image file, submit product.
* **Backend APIs Called:** `GET /api/categories`, `POST /api/product`.
* **Database Interaction:** Inserts new row into `product` table with binary image `@Lob` and evicts `products::all` Redis cache.
* **Navigation:** Stays on page with alert confirmation.

### Page 11: `/product/update/:id` (Standalone Product Edit Form)
* **File:** [UpdateProduct.jsx](file:///c:/Desktop/Projects/Full%20Stack%20E-commerce%20Application/frontend/src/components/UpdateProduct.jsx)
* **Purpose:** Form for updating existing product information, pricing, stock levels, or images.
* **Visible UI Components:** Multi-column form pre-populated with existing product attributes and current image preview.
* **Buttons:** "Update Product" button.
* **Forms:** Form sending `multipart/form-data`.
* **User Actions:** Modify product fields, attach new image (optional), submit updates.
* **Backend APIs Called:** `GET /api/product/{id}`, `GET /api/product/{id}/image`, `PUT /api/product/{id}`.
* **Database Interaction:** Updates row in `product` table (with optimistic locking `@Version` guard) and evicts `products::all` and `product::<id>` Redis caches.
* **Navigation:** Stays on page with alert confirmation.

---

## 6. Component Breakdown

| Component | Display & Functionality | Used By (Parent) | Child Components | Backend APIs Used |
|:---|:---|:---|:---|:---|
| **`App.jsx`** | Central Router component configuring `ProtectedRoute`, `UserRoute`, and `AdminRoute` guards and top-level category state. | `main.jsx` | `Navbar`, `Home`, `Product`, `Cart`, `Login`, `AdminDashboard`, `AddProduct`, `UpdateProduct` | None directly |
| **`Context.jsx`** | Provides `AppContext` and `AppProvider` managing product data cache and database-backed cart state (`fetchCart`, `addToCart`, `removeFromCart`, `clearCart`, `refreshData`). | `App.jsx` | Children wrapped inside provider | `GET /api/products`, `GET /api/cart`, `POST /api/cart`, `DELETE /api/cart/{productId}`, `DELETE /api/cart` |
| **`axios.jsx`** | Custom Axios instance with interceptors for attaching `Bearer <token>` headers and clearing `token`/`username` + redirecting to `/login` on `401`/`403`. | All components issuing HTTP requests | N/A | Intercepts all REST endpoints |
| **`Navbar.jsx`** | Fixed header navigation bar featuring brand link, category dropdown, theme toggle (light/dark), live product search input with dropdown results, Cart link, and logout button. | `App.jsx` (User layout) | Bootstrap Dropdown, React Router `Link` | `GET /api/products`, `GET /api/categories`, `GET /api/products/search` |
| **`Home.jsx`** | Grid container rendering product cards with image previews, category filtering, `₹` price tags, and add-to-cart buttons. | `App.jsx` | `Link` components | `GET /api/products`, `GET /api/product/{id}/image` (plus `Context.addToCart`) |
| **`Product.jsx`** | Detailed view for a single product with image, category, price, stock count, and admin edit/delete controls. | `App.jsx` | None rendered directly | `GET /api/product/{id}`, `GET /api/product/{id}/image`, `DELETE /api/product/{id}` |
| **`Cart.jsx`** | Shopping cart view displaying itemized DB cart items, image thumbnails, `+`/`-` quantity controls, grand total calculation (`₹`), and Razorpay/Manual checkout triggers. | `App.jsx` | `CheckoutPopup` | `GET /api/cart`, `PUT /api/cart/{productId}`, `DELETE /api/cart/{productId}`, `GET /api/product/{id}/image`, `POST /api/payments/create-order`, `POST /api/orders/checkout` |
| **`CheckoutPopup.jsx`** | Modal dialog displaying final purchase summary (`productName`, quantity, `₹` line prices, total) before confirming manual checkout. | `Cart.jsx` | React Bootstrap `Modal`, `Button` | Triggered by `Cart.jsx` (`POST /api/orders/checkout`) |
| **`Login.jsx`** | Dual-tab card interface handling user registration and login with role-tab matching (User vs. Admin). | `App.jsx` | Bootstrap Form elements | `POST /api/auth/register`, `POST /api/auth/login` |
| **`AdminDashboard.jsx`** | Admin control panel shell with top header, fixed sidebar navigation menu, and nested `<Outlet />`. | `App.jsx` | `NavLink`, `<Outlet />`, `AdminCategories`, `AdminProducts`, `AdminUsers`, `AdminOrders` | None directly |
| **`AdminCategories.jsx`** | Category management panel supporting creation, inline editing, and deletion of categories. | `AdminDashboard.jsx` | HTML Table, Form elements | `GET /api/admin/categories`, `POST /api/admin/categories`, `PUT /api/admin/categories/{id}`, `DELETE /api/admin/categories/{id}` |
| **`AdminProducts.jsx`** | Product roster displaying thumbnails, `₹` pricing, stock color badges (Green/Yellow/Red), availability, and 5s auto-refresh. | `AdminDashboard.jsx` | HTML Table, Action buttons | `GET /api/products`, `GET /api/product/{id}/image`, `DELETE /api/product/{id}` |
| **`AdminUsers.jsx`** | User audit table showing ID, username, email, role badge (`ADMIN`/`USER`), and deletion button. | `AdminDashboard.jsx` | HTML Table, Badges | `GET /api/admin/users`, `DELETE /api/admin/users/{id}` |
| **`AdminOrders.jsx`** | Global order audit table listing order IDs, customer names, emails, `₹` totals, payment IDs, status badges, and dates with 5s auto-refresh. | `AdminDashboard.jsx` | HTML Table, Code blocks | `GET /api/orders/all` |
| **`AddProduct.jsx`** | Multipart form for uploading new products with attributes, category selection, and binary image attachments. | `App.jsx` | HTML Form, File inputs | `GET /api/categories`, `POST /api/product` |
| **`UpdateProduct.jsx`** | Pre-filled multipart form for updating existing product information and images. | `App.jsx` | HTML Form | `GET /api/product/{id}`, `GET /api/product/{id}/image`, `PUT /api/product/{id}` |

---

## 7. API Documentation

### Authentication Endpoints (`/api/auth` — Public)

#### 1. `POST /api/auth/register`
* **Purpose:** Registers a new user account with `BCryptPasswordEncoder(12)`. `UserService` always forces `role = "USER"` regardless of client input.
* **Caller:** `Login.jsx` (Register mode).
* **Request Body:**
  ```json
  {
    "username": "johndoe",
    "password": "secretpassword",
    "email": "john@example.com"
  }
  ```
* **Response (201 CREATED):**
  ```json
  {
    "message": "User registered successfully",
    "username": "johndoe",
    "role": "USER"
  }
  ```
* **Database Interaction:** Saves record to `users` table.

#### 2. `POST /api/auth/login`
* **Purpose:** Authenticates user credentials and issues a 10-hour JWT token.
* **Caller:** `Login.jsx` (Login mode).
* **Request Body:**
  ```json
  {
    "username": "johndoe",
    "password": "secretpassword"
  }
  ```
* **Response (200 OK):**
  ```json
  {
    "token": "eyJhbGciOiJIUzI1NiJ9...",
    "username": "johndoe",
    "email": "john@example.com",
    "role": "USER"
  }
  ```
* **Database Interaction:** Queries `users` table via `UserRepo`.

---

### Product Endpoints (`/api/products` & `/api/product`)

#### 3. `GET /api/products` (Public)
* **Purpose:** Fetches all products as lightweight `ProductSummaryDTO` objects (without binary `imageData`). Supports optional pagination via `?page=0&size=20`. Unpaginated calls are cached in Redis (`products::all`, 10m TTL).
* **Caller:** `Home.jsx`, `AdminProducts.jsx`, `Context.jsx`, `Navbar.jsx`.
* **Query Parameters:** Optional `page` (Integer), `size` (Integer, default 20 when `page` is set).
* **Response (200 OK):** `List<ProductSummaryDTO>` (when unpaginated) or Spring Data `Page<ProductSummaryDTO>` (when `page` or `size` is provided).
* **Database Interaction:** Executes `ProductRepo.findAllSummary()` / `findAllSummary(Pageable)` against `product` table on Redis cache miss.

#### 4. `GET /api/product/{id}` (Public)
* **Purpose:** Retrieves full details for a single product by ID (cached in Redis under `product::<id>`, 30m TTL).
* **Caller:** `Product.jsx`, `UpdateProduct.jsx`.
* **Response (200 OK):** `Product` object (or `404 Not Found`).
* **Database Interaction:** Reads product record by primary key on cache miss.

#### 5. `GET /api/product/{productId}/image` (Public)
* **Purpose:** Streams the binary image data for a product (reusing cached `ProductService.getProduct(productId)`).
* **Caller:** `Home.jsx`, `Product.jsx`, `Cart.jsx`, `AdminProducts.jsx`, `UpdateProduct.jsx`.
* **Response (200 OK):** Binary image bytes (`Content-Type` from `imageType`, defaulting to `image/jpeg`), or `404 Not Found`.
* **Database Interaction:** Reads `imageData` (`@Lob`) from `product` table on cache miss.

#### 6. `GET /api/products/search?keyword={keyword}` (Public)
* **Purpose:** Case-insensitive search across product `name`, `description`, `brand`, and `category`.
* **Caller:** `Navbar.jsx` (Search input).
* **Response (200 OK):** `List<Product>` matching the keyword.
* **Database Interaction:** Executes JPQL `LOWER(p.name) LIKE ... OR LOWER(p.description) LIKE ... OR LOWER(p.brand) LIKE ... OR LOWER(p.category) LIKE ...`.

#### 7. `POST /api/product` (Admin Only)
* **Purpose:** Creates a new product with an uploaded image and evicts `products::all` cache.
* **Caller:** `AddProduct.jsx`.
* **Headers:** `Content-Type: multipart/form-data`, `Authorization: Bearer <JWT>`.
* **Parts:** `product` (JSON blob), `imageFile` (Multipart binary file).
* **Response (201 CREATED):** Created `Product` object.
* **Database Interaction:** Inserts new `product` row with binary `imageData`.

#### 8. `PUT /api/product/{id}` (Admin Only)
* **Purpose:** Updates an existing product and optional image, evicting `products::all` and `product::<id>` caches.
* **Caller:** `UpdateProduct.jsx`.
* **Parts:** `product` (JSON blob), `imageFile` (optional).
* **Response (200 OK):** `"updated"` string (or `404`/`400`).
* **Database Interaction:** Modifies existing `product` row inside a `@Transactional` boundary.

#### 9. `DELETE /api/product/{id}` (Admin Only)
* **Purpose:** Deletes a product by ID and evicts `products::all` and `product::<id>` caches.
* **Caller:** `Product.jsx`, `AdminProducts.jsx`.
* **Response (200 OK):** `"Deleted"` string (or `404 Not Found`).
* **Database Interaction:** Removes record from `product` table.

---

### Cart Endpoints (`/api/cart` — Authenticated)

#### 10. `GET /api/cart`
* **Purpose:** Fetches all persisted cart items for the authenticated user.
* **Caller:** `Context.jsx` (`fetchCart`).
* **Response (200 OK):** `List<CartItem>`.
* **Database Interaction:** Queries `cart_items` by `username`.

#### 11. `POST /api/cart`
* **Purpose:** Adds a product to the user's cart or increments quantity if already present (`@Transactional` with concurrent-insert conflict fallback).
* **Caller:** `Context.jsx` (`addToCart`).
* **Request Body:** `{ "productId": 1, "quantity": 1 }` (server looks up `productName`, `brand`, `price`, `stockQuantity` from DB if creating a new row).
* **Response (201 CREATED):** Saved `CartItem`.
* **Database Interaction:** Inserts or updates `cart_items`.

#### 12. `PUT /api/cart/{productId}?quantity={quantity}`
* **Purpose:** Updates the quantity of a specific product in the authenticated user's cart (clamped to minimum `1`).
* **Caller:** `Cart.jsx` (`+` / `-` buttons).
* **Response (200 OK):** Updated `CartItem` (or `404 Not Found`).
* **Database Interaction:** Updates `quantity` in `cart_items` via `CartService.updateQuantity`.

#### 13. `DELETE /api/cart/{productId}`
* **Purpose:** Removes a specific product from the authenticated user's cart.
* **Caller:** `Context.jsx` (`removeFromCart`).
* **Response (200 OK):** Empty body.
* **Database Interaction:** Deletes matching row from `cart_items`.

#### 14. `DELETE /api/cart`
* **Purpose:** Clears all items from the authenticated user's cart.
* **Caller:** `Context.jsx` (`clearCart`).
* **Response (200 OK):** Empty body.
* **Database Interaction:** Deletes all rows for `username` from `cart_items`.

---

### Category Endpoints (`/api/categories` & `/api/admin/categories`)

#### 15. `GET /api/categories` (Authenticated)
* **Purpose:** Fetches all categories for product filtering and forms (requires valid JWT per `SecurityConfig`).
* **Caller:** `Navbar.jsx`, `AddProduct.jsx`.
* **Response (200 OK):** `List<Category>` (`id`, `name`).
* **Database Interaction:** Reads from `categories` table.

#### 16. `GET /api/admin/categories` & `GET /api/admin/categories/{id}` (Admin Only)
* **Purpose:** Lists all categories or retrieves a single category by ID.
* **Caller:** `AdminCategories.jsx`.
* **Response (200 OK):** `List<Category>` or `Category` (or `404 Not Found`).

#### 17. `POST /api/admin/categories` (Admin Only)
* **Purpose:** Creates a new product category.
* **Caller:** `AdminCategories.jsx`.
* **Request Body:** `{"name": "Electronics"}`.
* **Response (201 CREATED):** Created `Category` object.
* **Database Interaction:** Inserts row into `categories` table.

#### 18. `PUT /api/admin/categories/{id}` (Admin Only)
* **Purpose:** Updates a category name.
* **Caller:** `AdminCategories.jsx`.
* **Response (200 OK):** Updated `Category` object (or `404 Not Found`).
* **Database Interaction:** Updates row in `categories` table.

#### 19. `DELETE /api/admin/categories/{id}` (Admin Only)
* **Purpose:** Deletes a category by ID.
* **Caller:** `AdminCategories.jsx`.
* **Response (200 OK):** `"Category deleted"`.
* **Database Interaction:** Removes row from `categories` table.

---

### Payment, Webhook & Order Endpoints (`/api/payments` & `/api/orders`)

#### 20. `POST /api/payments/create-order` (Authenticated)
* **Purpose:** Creates a Razorpay order via the Razorpay SDK using strictly **server-calculated totals** from the database (either from `requestItems` body or the user's DB `cart_items`, logging a warning if client `amount` differs).
* **Caller:** `Cart.jsx` ("Pay with Razorpay").
* **Query Parameters:** Optional `amount` (ignored for billing, used for tamper detection logging), `currency` (default `INR`), `receiptId`.
* **Request Body (optional):** `List<CheckoutRequest.CheckoutItem>` (`[{ "productId": 1, "quantity": 2 }]`).
* **Response (200 OK):**
  ```json
  {
    "order": "{\"id\":\"order_L1x2y3z4\",\"amount\":50000,\"currency\":\"INR\"...}",
    "razorpayKeyId": "rzp_test_...",
    "serverCalculatedAmount": 500
  }
  ```
* **External Integration:** Calls Razorpay REST API via `RazorpayClient`.

#### 21. `POST /api/payments/webhook` (Public — Signature Verified)
* **Purpose:** Receives asynchronous Razorpay webhook events (`payment.captured`, `order.paid`), verifies `X-Razorpay-Signature` with `RAZORPAY_WEBHOOK_SECRET`, and idempotently updates existing order status to `PAID`.
* **Caller:** Razorpay Webhook Service.
* **Headers:** `X-Razorpay-Signature`.
* **Response (200 OK):** `{"status": "success"}` (or `401 Unauthorized` on invalid/missing signature).
* **Database Interaction:** Updates `orders` record via `OrderService.processPaymentWebhook`.

#### 22. `POST /api/orders/checkout` (Authenticated)
* **Purpose:** Idempotently creates an order, calculates totals strictly from DB prices, verifies Razorpay HMAC-SHA256 signature (unless `paymentId` starts with `PAY_MANUAL_`), clears `cart_items`, and records an `OutboxEvent` (`ORDER_PLACED`) in one database transaction.
* **Caller:** `Cart.jsx` (Razorpay success handler or Manual Checkout modal), `k6-script.js`, `benchmark.js`.
* **Request Body (`CheckoutRequest`):**
  ```json
  {
    "paymentId": "pay_L1x2y3z4",
    "orderId": "order_L1x2y3z4",
    "razorpaySignature": "hmac_sha256_hex_signature",
    "email": "customer@example.com",
    "items": [
      {
        "productId": 1,
        "quantity": 2
      }
    ]
  }
  ```
* **Response (201 CREATED):** `OrderResponseDTO` (`status` is `PAID` for Razorpay, `PLACED` for `PAY_MANUAL_*`).
* **Database Interaction:** Writes to `orders`, deletes from `cart_items`, writes to `outbox_events`.

#### 23. `GET /api/orders/my-orders` (Authenticated)
* **Purpose:** Retrieves all orders belonging to the logged-in user as `OrderResponseDTO` objects.
* **Response (200 OK):** `List<OrderResponseDTO>`.
* **Database Interaction:** Queries `orders` table by `username`.

#### 24. `GET /api/orders/all` (Admin Only)
* **Purpose:** Retrieves all orders across all users for admin auditing.
* **Caller:** `AdminOrders.jsx`.
* **Response (200 OK):** `List<OrderResponseDTO>`.
* **Database Interaction:** Queries `orders` table via `findAll()`.

---

### Admin User Management & Diagnostics Endpoints

#### 25. `GET /api/admin/users` & `GET /api/admin/users/{id}` (Admin Only)
* **Purpose:** Lists all registered users or fetches a single user as `UserResponseDTO` (excluding `password` hashes).
* **Caller:** `AdminUsers.jsx`.
* **Response (200 OK):** `List<UserResponseDTO>` or `UserResponseDTO` (`id`, `username`, `email`, `role`).

#### 26. `DELETE /api/admin/users/{id}` (Admin Only)
* **Purpose:** Deletes a user account.
* **Caller:** `AdminUsers.jsx`.
* **Response (200 OK):** `"User deleted"`.

#### 27. `GET /api/test/send-email?to={email}` (Public Diagnostic)
* **Purpose:** Legacy SMTP diagnostic endpoint using `JavaMailSender` (`TestEmailController`).

#### 28. Actuator Endpoints (`/actuator/health`, `/actuator/info`, `/actuator/prometheus`, `/actuator/metrics` — Public)
* **Purpose:** Exposes service health checks, JVM/HikariCP/HTTP/Kafka metrics, and Prometheus scraping endpoint.

---

## 8. Backend Services & Configuration Components

```
backend/src/main/java/com/likhith/ecomproj/
├── EcomProjApplication.java                 # @SpringBootApplication, @EnableScheduling, @EnableCaching
├── config/
│   ├── CorrelationIdFilter.java             # Assigns/propagates X-Correlation-ID header & SLF4J MDC
│   ├── GlobalExceptionHandler.java          # @RestControllerAdvice returning ApiErrorResponse JSON
│   ├── JwtFilter.java                       # Per-request Bearer JWT validation (skips /actuator)
│   ├── KafkaConfig.java                     # KafkaAdmin + ProducerFactory + KafkaTemplate
│   ├── KafkaConsumerConfig.java             # DefaultErrorHandler + DeadLetterPublishingRecoverer (.DLT, 3 retries)
│   ├── RedisConfig.java                     # RedisCacheManager (JSON serialization, TTLs) + graceful DB fallback
│   └── SecurityConfig.java                  # Stateless security rules, BCrypt(12), CORS configuration
├── dto/
│   ├── ApiErrorResponse.java                # Standardized error response (timestamp, status, error, message, path)
│   ├── CheckoutRequest.java                 # Checkout payload (paymentId, orderId, email, razorpaySignature, items)
│   ├── OrderResponseDTO.java                # Clean order response DTO
│   ├── ProductSummaryDTO.java               # Lightweight catalog DTO excluding imageData BLOB
│   └── UserResponseDTO.java                 # Safe user DTO excluding password hash
└── service/
    ├── UserService.java                     # User registration (forces USER role), lookup, DTO mapping, deletion
    ├── ProductService.java                  # Product CRUD, Redis caching/eviction, optimistic lock stock decrement
    ├── CategoryService.java                 # Category CRUD business logic
    ├── CartService.java                     # Transactional DB cart ops (add w/ race fallback, update, remove, clear)
    ├── OrderService.java                    # Idempotent checkout, server-side pricing, signature/webhook verification, outbox save
    ├── OutboxPublisher.java                 # @Scheduled(5000ms) polls PENDING outbox_events -> publishes to Kafka
    ├── OrderEventProducer.java              # KafkaTemplate producer publishing OrderPlacedEvent to `order-events`
    ├── EmailNotificationConsumer.java       # Kafka listener (email-group) calling ResendEmailService
    ├── InventoryUpdateConsumer.java         # Kafka listener (inventory-group) w/ processed_events idempotency & retry
    ├── ResendEmailService.java              # HTTPS Resend API client with owner-email test fallback
    ├── RazorPayService.java                 # Razorpay SDK order creation + HMAC-SHA256 payment & webhook verification
    ├── JwtService.java                      # Validates JWT_SECRET (@PostConstruct) & builds/validates 10h JWT tokens
    └── MyUserDetailsService.java            # Spring Security UserDetailsService loading DB users & ROLE_* authorities
```

### Key Service Summaries

1. **`OrderService.java`**
   * **Purpose:** Core transactional checkout and webhook state processor.
   * **Responsibilities:** Enforces idempotency on `orderId`/`paymentId`, calculates order totals strictly from DB product prices, validates stock availability, verifies Razorpay HMAC-SHA256 signatures (`PAY_MANUAL_*` bypasses signature check as `PLACED`, verified Razorpay orders become `PAID`), clears `cart_items`, writes `OutboxEvent` in the same transaction, and handles idempotent webhook updates (`processPaymentWebhook`).
   * **Used By:** `OrderController`, `PaymentController`, `WebhookController`.

2. **`OutboxPublisher.java`**
   * **Purpose:** Reliable asynchronous event dispatcher (Transactional Outbox Pattern).
   * **Responsibilities:** Polls `outbox_events` every 5 seconds (`@Scheduled(fixedDelay = 5000)`) for `PENDING` events with `retryCount < 5`, invokes `OrderEventProducer`, and updates status to `PUBLISHED` (or `FAILED` after 5 retries).

3. **`CartService.java`**
   * **Purpose:** Transactional shopping cart manager.
   * **Responsibilities:** Fetches user cart items, adds items (catching `DataIntegrityViolationException` on concurrent first-adds to fall back to incrementing quantity), updates quantities, removes items, and clears the cart.
   * **Used By:** `CartController`.

4. **`ProductService.java`**
   * **Purpose:** Catalog business logic, Redis cache-aside management, and concurrency-safe stock updates.
   * **Responsibilities:** Caches `getAllProductSummaries()` (`products::all`, 10m TTL) and `getProduct(id)` (`product::<id>`, 30m TTL), evicts caches on `addProduct`/`updateProduct`/`deleteProduct`/`decrementStockWithOptimisticLocking`, leaves paginated `Pageable` queries uncached, and decrements stock inside `@Transactional` using JPA `@Version` optimistic locking.
   * **Used By:** `ProductController`, `InventoryUpdateConsumer`.

5. **`InventoryUpdateConsumer.java`**
   * **Purpose:** Idempotent asynchronous inventory updater.
   * **Responsibilities:** Consumes `OrderPlacedEvent` (`inventory-group`), checks `ProcessedEventRepo` (`processed_events`) to ignore redelivered duplicates, retries `ObjectOptimisticLockingFailureException` up to 3 times with backoff (`50ms * attempt`), rethrows persistent failures to trigger Kafka DLT (`order-events.DLT`), and records a `ProcessedEvent` row.

6. **`EmailNotificationConsumer.java` & `ResendEmailService.java`**
   * **Purpose:** Asynchronous HTML email notification pipeline over HTTPS (Port 443).
   * **Responsibilities:** `EmailNotificationConsumer` (`email-group`) formats an HTML order confirmation and calls `ResendEmailService`, which posts to `https://api.resend.com/emails` using `RESEND_API_KEY` (with automatic fallback to `RESEND_TEST_RECIPIENT` if Resend testing-domain restrictions block the recipient).

7. **`RazorPayService.java`**
   * **Purpose:** Payment gateway integration & cryptographic verification.
   * **Responsibilities:** Creates Razorpay orders (`amount * 100` paise) and verifies payment signatures (`orderId|paymentId` with `razorpay.api.secret`) and webhook signatures (raw body with `razorpay.webhook.secret`) using constant-time `MessageDigest.isEqual`.

8. **`JwtService.java`**
   * **Purpose:** JWT cryptographic validation & generation.
   * **Responsibilities:** Enforces at startup (`@PostConstruct`) that `jwt.secret` is present and at least 256 bits (32 bytes), generates 10-hour HMAC-SHA256 tokens with `role` claims, and validates/extracts claims.

---

## 9. Database Documentation

### Schema Overview

```
 ┌────────────────────────────────────────────────────────┐
 │                         users                          │
 ├───────────────────┬──────────────┬─────────────────────┤
 │ PK  id            │ INT          │ AUTO_INCREMENT      │
 │     username      │ VARCHAR(255) │ UNIQUE, NOT NULL    │
 │     password      │ VARCHAR(255) │ BCrypt Hash, NOT NULL│
 │     email         │ VARCHAR(255) │ NULLABLE            │
 │     role          │ VARCHAR(255) │ NOT NULL, DEF 'USER'│
 └───────────────────┴──────────────┴─────────────────────┘

 ┌────────────────────────────────────────────────────────┐
 │                        product                         │
 ├───────────────────┬──────────────┬─────────────────────┤
 │ PK  id            │ INT          │ AUTO_INCREMENT      │
 │     name          │ VARCHAR(255) │ NULLABLE            │
 │     description   │ VARCHAR(255) │ NULLABLE            │
 │     brand         │ VARCHAR(255) │ INDEXED             │
 │     price         │ DECIMAL(38,2)│ NULLABLE            │
 │     category      │ VARCHAR(255) │ INDEXED             │
 │     release_date  │ DATETIME(6)  │ NULLABLE            │
 │     available     │ BOOLEAN      │ NOT NULL            │
 │     stock_quantity│ INT          │ NOT NULL            │
 │     image_name    │ VARCHAR(255) │ NULLABLE            │
 │     image_type    │ VARCHAR(255) │ NULLABLE            │
 │     image_data    │ LOB / BYTEA  │ @Lob Binary Storage │
 │     version       │ BIGINT       │ @Version (Opt Lock) │
 └───────────────────┴──────────────┴─────────────────────┘

 ┌────────────────────────────────────────────────────────┐
 │                       categories                       │
 ├───────────────────┬──────────────┬─────────────────────┤
 │ PK  id            │ INT          │ AUTO_INCREMENT      │
 │     name          │ VARCHAR(255) │ UNIQUE, NOT NULL    │
 └───────────────────┴──────────────┴─────────────────────┘

 ┌────────────────────────────────────────────────────────┐
 │                       cart_items                       │
 ├───────────────────┬──────────────┬─────────────────────┤
 │ PK  id            │ BIGINT       │ AUTO_INCREMENT      │
 │     username      │ VARCHAR(255) │ NOT NULL, UQ(u,pid) │
 │     product_id    │ INT          │ NOT NULL, UQ(u,pid) │
 │     product_name  │ VARCHAR(255) │ NULLABLE            │
 │     brand         │ VARCHAR(255) │ NULLABLE            │
 │     price         │ DECIMAL(38,2)│ NULLABLE            │
 │     quantity      │ INT          │ NOT NULL            │
 │     stock_quantity│ INT          │ NOT NULL            │
 └───────────────────┴──────────────┴─────────────────────┘

 ┌────────────────────────────────────────────────────────┐
 │                         orders                         │
 ├───────────────────┬──────────────┬─────────────────────┤
 │ PK  id            │ INT          │ AUTO_INCREMENT      │
 │     username      │ VARCHAR(255) │ INDEXED             │
 │     email         │ VARCHAR(255) │ NULLABLE            │
 │     total_amount  │ DECIMAL(38,2)│ NULLABLE            │
 │     payment_id    │ VARCHAR(255) │ UNIQUE, INDEXED     │
 │     order_id      │ VARCHAR(255) │ UNIQUE, INDEXED     │
 │     status        │ VARCHAR(255) │ NOT NULL, DEF 'PENDING'│
 │     created_at    │ DATETIME(6)  │ TIMESTAMP           │
 │     order_items   │ TEXT         │ JSON Array String   │
 └───────────────────┴──────────────┴─────────────────────┘

 ┌────────────────────────────────────────────────────────┐
 │                     outbox_events                      │
 ├───────────────────┬──────────────┬─────────────────────┤
 │ PK  id            │ BIGINT       │ AUTO_INCREMENT      │
 │     event_id      │ VARCHAR(255) │ UNIQUE, NOT NULL    │
 │     event_type    │ VARCHAR(255) │ NOT NULL            │
 │     aggregate_id  │ VARCHAR(255) │ NOT NULL (orderId)  │
 │     payload       │ TEXT         │ NOT NULL (JSON)     │
 │     status        │ VARCHAR(255) │ INDEXED (PENDING/PUBLISHED/FAILED)│
 │     created_at    │ DATETIME(6)  │ INDEXED             │
 │     processed_at  │ DATETIME(6)  │ NULLABLE            │
 │     retry_count   │ INT          │ NOT NULL            │
 └───────────────────┴──────────────┴─────────────────────┘

 ┌────────────────────────────────────────────────────────┐
 │                    processed_events                    │
 ├───────────────────┬──────────────┬─────────────────────┤
 │ PK  id            │ BIGINT       │ AUTO_INCREMENT      │
 │     event_id      │ VARCHAR(255) │ NOT NULL, UQ(eid,et)│
 │     event_type    │ VARCHAR(255) │ NOT NULL, UQ(eid,et)│
 │     aggregate_id  │ VARCHAR(255) │ NULLABLE            │
 │     processed_at  │ DATETIME(6)  │ TIMESTAMP           │
 └───────────────────┴──────────────┴─────────────────────┘
```

*Note:* `Product` omits MySQL-specific `columnDefinition = "LONGBLOB"` and uses portable `@Lob` so Hibernate works seamlessly across both **MySQL** and **PostgreSQL** (`Neon`).

---

## 10. External Integrations & Infrastructure

1. **Razorpay Payment Gateway:** Creates orders (`POST /api/payments/create-order`), renders the client modal (`checkout.js`), and verifies both checkout signatures (`RAZORPAY_API_SECRET`) and webhooks (`RAZORPAY_WEBHOOK_SECRET` at `POST /api/payments/webhook`).
2. **Apache Kafka (KRaft / Aiven Cloud):** Asynchronous event streaming on topic `order-events` (with Dead Letter Topic `order-events.DLT`). Locally connects to `localhost:9092`; in cloud production connects to Aiven Kafka using `SASL_SSL` (`SCRAM-SHA-256`) and a custom JVM truststore containing `backend/aiven-ca.pem` built in `backend/Dockerfile`.
3. **Resend HTTP API (`ResendEmailService`):** Sends transactional HTML confirmation emails over HTTPS (`https://api.resend.com/emails`, port 443) using `RESEND_API_KEY`. (`JavaMailSender` remains only for `TestEmailController`.)
4. **Redis Cache:** In-memory cache-aside store (`spring.cache.type=redis`) caching product list and single-product reads with automatic fallback to SQL if Redis is unreachable.
5. **MySQL 8+ / Neon PostgreSQL / H2:** Relational persistence (MySQL locally by default, Neon PostgreSQL in production, H2 in-memory for automated tests).
6. **Prometheus & Grafana:** `docker-compose.monitoring.yml` + `prometheus.yml` scrape `/actuator/prometheus` locally (and Grafana Cloud can scrape the Render `/actuator/prometheus` endpoint in production).
7. **Containerization, Hosting & CI/CD:**
   * **Backend:** Containerized with `backend/Dockerfile` (multi-stage Maven + Eclipse Temurin 21 JRE + Aiven CA truststore) for **Render**.
   * **Frontend:** Hosted on **Vercel** with SPA rewrite rules (`vercel.json`, `frontend/vercel.json`).
   * **CI/CD:** `.github/workflows/ci.yml` runs backend JUnit/Mockito tests (`mvn test`) and frontend Playwright E2E tests (`npx playwright test`) on push/PR to `main`/`master`.

---

## 11. Event Flow

### 1. User Authentication & JWT Validation

```mermaid
sequenceDiagram
    autonumber
    actor User as Shopper / Admin
    participant Client as React App (/login)
    participant CID as CorrelationIdFilter
    participant Auth as AuthController
    participant Mgr as AuthenticationManager
    participant JWT as JwtService
    participant DB as DB (users)

    User->>Client: Enters credentials & clicks Login
    Client->>CID: POST /api/auth/login {username, password}
    CID->>Auth: Propagates X-Correlation-ID
    Auth->>Mgr: authenticate(UsernamePasswordAuthenticationToken)
    Mgr->>DB: Query user by username
    DB-->>Mgr: Return User entity (BCrypt password)
    Mgr-->>Auth: Authentication Success
    Auth->>JWT: generateToken(username, role)
    JWT-->>Auth: Signed JWT (10h expiry, validated JWT_SECRET)
    Auth-->>Client: HTTP 200 OK {token, username, email, role}
    Client->>Client: Save token, username, email, role in localStorage
    Client-->>User: Redirect to Home (/) or Admin (/admin)
```

### 2. Product Catalog, Redis Cache-Aside & Search

```mermaid
sequenceDiagram
    autonumber
    actor User as Shopper
    participant Home as Home / Navbar
    participant PC as ProductController
    participant SVC as ProductService
    participant Redis as Redis Cache
    participant DB as DB (product)

    User->>Home: Opens Home (/)
    Home->>PC: GET /api/products
    PC->>SVC: getAllProductSummaries()
    SVC->>Redis: Lookup key "products::all"
    alt Cache Hit
        Redis-->>SVC: Cached List<ProductSummaryDTO>
    else Cache Miss or Redis Down
        SVC->>DB: SELECT new ProductSummaryDTO(...) FROM product
        DB-->>SVC: List<ProductSummaryDTO>
        SVC-->>Redis: Store "products::all" (TTL 10m)
    end
    SVC-->>PC: List<ProductSummaryDTO> (no imageData BLOB)
    PC-->>Home: HTTP 200 OK

    Home->>PC: GET /api/product/{id}/image
    PC->>SVC: getProduct(id) (cached at "product::id", TTL 30m)
    PC-->>Home: HTTP 200 OK (binary image)

    User->>Home: Types keyword in Search bar
    Home->>PC: GET /api/products/search?keyword=...
    PC->>DB: JPQL LOWER(...) match on name/description/brand/category
    DB-->>Home: HTTP 200 OK [Matching Products]
```

### 3. Order Placement, Transactional Outbox & Idempotent Kafka Consumers

```mermaid
sequenceDiagram
    autonumber
    actor User as Shopper
    participant Cart as Cart Page (/cart)
    participant PayCtrl as PaymentController
    participant RZP as Razorpay API
    participant OrdCtrl as OrderController
    participant OrdSvc as OrderService
    participant DB as DB (orders, cart_items, outbox_events)
    participant Outbox as OutboxPublisher (@Scheduled)
    participant Kafka as Kafka (order-events)
    participant EmailCons as EmailNotificationConsumer
    participant InvCons as InventoryUpdateConsumer
    participant Resend as Resend HTTP API

    User->>Cart: Clicks "Pay with Razorpay"
    Cart->>PayCtrl: POST /api/payments/create-order
    PayCtrl->>OrdSvc: calculateServerTotal(cartItems)
    PayCtrl->>RZP: Create Razorpay Order (serverTotal * 100 paise)
    RZP-->>PayCtrl: Razorpay Order JSON
    PayCtrl-->>Cart: HTTP 200 OK {order, razorpayKeyId, serverCalculatedAmount}
    Cart->>User: Display Razorpay Checkout Modal
    User->>Cart: Completes Payment
    Cart->>OrdCtrl: POST /api/orders/checkout {paymentId, orderId, razorpaySignature, items}
    OrdCtrl->>OrdSvc: checkout(username, request)

    rect rgb(230, 245, 255)
        note over OrdSvc, DB: Single ACID @Transactional Commit
        OrdSvc->>OrdSvc: Idempotency check + Server price calc + HMAC signature verification
        OrdSvc->>DB: Save OrderEntity (PAID / PLACED)
        OrdSvc->>DB: Delete user rows from cart_items
        OrdSvc->>DB: Save OutboxEvent (status=PENDING)
    end

    OrdCtrl-->>Cart: HTTP 201 CREATED {OrderResponseDTO}
    Cart->>Cart: fetchCart() clears UI cart

    Outbox->>DB: Poll PENDING outbox_events (every 5s)
    Outbox->>Kafka: Publish OrderPlacedEvent to `order-events`
    Outbox->>DB: Mark OutboxEvent status=PUBLISHED

    par Asynchronous Kafka Processing
        Kafka->>EmailCons: Consume event (email-group)
        EmailCons->>Resend: POST https://api.resend.com/emails
    and
        Kafka->>InvCons: Consume event (inventory-group)
        InvCons->>DB: Check processed_events (skip if duplicate)
        InvCons->>DB: Decrement product stockQuantity (@Version retry up to 3x)
        InvCons->>DB: Insert processed_events record
    end
```

---

## 12. Navigation Map

```
App Navigation Hierarchy
 ├── /login (Public) ──► Login & Registration Card (User & Admin Tabs)
 │
 ├── [ USER ROUTE GUARD ] ──► (Accessible only with valid USER token)
 │    ├── / (Home) ──► Main Catalog & Category Filtering Grid
 │    ├── /product ──► Product Route
 │    ├── /product/:id ──► Detailed Product View & Add to Cart
 │    └── /cart ──► DB-Backed Shopping Bag, Quantity Controls & Dual Checkout
 │
 └── [ ADMIN ROUTE GUARD ] ──► (Accessible only with valid ADMIN token)
      ├── /admin ──► Admin Shell (Fixed Top Header + Left Sidebar; index -> /admin/categories)
      │    ├── /admin/categories ──► Category Management (Add/Edit/Delete)
      │    ├── /admin/products ──► Product Roster & Real-Time Stock Badges
      │    ├── /admin/users ──► User Account Audit & Revocation
      │    └── /admin/orders ──► Global Order History & Transaction Audit
      │
      ├── /add_product ──► Standalone Multipart Product Creation Form
      └── /product/update/:id ──► Standalone Multipart Product Edit Form
```

---

## 13. Role-Based Functionality

| Capability / Action | Unauthenticated Guest | Shopper (`USER` Role) | Administrator (`ADMIN` Role) |
|:---|:---:|:---:|:---:|
| Access `/login` & Register Account (`USER` role forced) | ✅ | ✅ | ✅ |
| Browse Product Catalog & Details (UI Guarded; `GET /api/product*` APIs open) | ❌ (Redirected to `/login`) | ✅ | ❌ (Redirected to `/admin`) |
| Fetch Categories (`GET /api/categories`) | ❌ | ✅ | ✅ |
| Search Products & Filter Categories | ❌ | ✅ | ❌ (Uses `/admin/products`) |
| Add Items to DB Cart & Manage Quantities | ❌ | ✅ | ❌ |
| Execute Razorpay / Manual Checkout | ❌ | ✅ | ❌ |
| Call `GET /api/orders/my-orders` (API) | ❌ | ✅ | ✅ |
| Manage Categories (Add / Edit / Delete) | ❌ | ❌ | ✅ |
| Manage Products (Add / Edit / Delete + Image Upload) | ❌ | ❌ | ✅ |
| Audit All Registered Users (`UserResponseDTO`) & Delete Non-Admins | ❌ | ❌ | ✅ |
| Audit All Customer Orders (`GET /api/orders/all`) | ❌ | ❌ | ✅ |

---

## 14. Business Logic & Reliability Rules

1. **Password Encryption & Privilege Escalation Prevention:** `UserService.register` hashes passwords with `BCryptPasswordEncoder(12)` and always overwrites `user.setRole("USER")`.
2. **Role-Tab Validation on Login:** `/login` rejects `USER` tokens on the Admin tab and `ADMIN` tokens on the User tab.
3. **Required JWT Secret & 10-Hour Expiry:** `JwtService` validates at startup (`@PostConstruct`) that `JWT_SECRET` is configured and ≥ 256 bits; tokens expire after 10 hours.
4. **Automatic Session Cleanup (`401`/`403`):** `axios.jsx` clears `token` and `username` from `localStorage` and redirects to `/login` when an API returns `401` or `403`.
5. **Server-Side Pricing & Cryptographic Verification:** `PaymentController` and `OrderService` never trust client-supplied prices or totals; totals are computed from DB `Product` records, and online Razorpay checkouts require a valid HMAC-SHA256 `razorpaySignature` (while `PAY_MANUAL_*` checkouts are recorded as `OrderStatus.PLACED`).
6. **Transactional Outbox & At-Least-Once Kafka Delivery:** Checkout persists the order, clears `cart_items`, and writes an `OutboxEvent` in one transaction. `OutboxPublisher` polls every 5 seconds and retries up to 5 times before marking `FAILED`.
7. **Idempotent Consumers & Optimistic Locking:** `InventoryUpdateConsumer` checks `processed_events` to ignore duplicate Kafka deliveries and updates stock via `Product.@Version` with up to 3 retries (`50ms * attempt`) before routing to `order-events.DLT`.
8. **Cart Concurrency Safety:** `CartService.addToCart` uses `@Transactional` and catches `DataIntegrityViolationException` on the `(username, product_id)` unique constraint to increment quantity safely during concurrent requests.
9. **Graceful Cache & Kafka Degradation:** `RedisConfig` falls back silently to SQL on Redis outages; `KafkaConfig` sets `fatalIfBrokerNotAvailable=false` and `KAFKA_ENABLED` defaults to `false` for local lightweight runs.

---

## 15. Configuration & Environment Variables

| Variable Name | Purpose | Required / Optional | Default / Example Value | Where Used |
|:---|:---|:---:|:---|:---|
| `SERVER_PORT` | HTTP port for Spring Boot backend | Optional | `8081` | `application.properties` |
| `JWT_SECRET` | Base64/raw secret (≥ 256 bits) for JWT signing | Required | Dev default in `application.properties` | `JwtService.java` |
| `FRONTEND_URL` / `CORS_ALLOWED_ORIGINS` | Permitted CORS frontend origins (comma-separated) | Optional | `http://localhost:5173,http://127.0.0.1:5173` | `application.properties`, `SecurityConfig.java` |
| `SPRING_DATASOURCE_URL` | JDBC URL (MySQL local or Neon PostgreSQL cloud) | Required | `jdbc:mysql://localhost:3306/ecom_proj?...` | `application.properties` |
| `SPRING_DATASOURCE_USERNAME` | Database user | Required | `root` | `application.properties` |
| `SPRING_DATASOURCE_PASSWORD` | Database password | Required | `root@123` (override in prod) | `application.properties` |
| `SPRING_DATASOURCE_DRIVER` | Explicit JDBC driver (e.g. `org.postgresql.Driver`) | Optional | Auto-detected if blank | `application.properties` |
| `SPRING_JPA_DATABASE_PLATFORM` | Explicit Hibernate dialect (e.g. `PostgreSQLDialect`) | Optional | Auto-detected if blank | `application.properties` |
| `SPRING_JPA_SHOW_SQL` | Toggle SQL logging | Optional | `true` | `application.properties` |
| `SPRING_JPA_HIBERNATE_DDL_AUTO` | Hibernate schema DDL mode | Optional | `update` | `application.properties` |
| `KAFKA_ENABLED` | Auto-start `@KafkaListener` containers | Optional | `false` (`true` when Kafka is running) | `application.properties` |
| `KAFKA_BOOTSTRAP_SERVERS` | Kafka broker host and port | Optional / Prod Req | `localhost:9092` | `application.properties`, `KafkaConfig.java` |
| `KAFKA_SECURITY_PROTOCOL` | Cloud Kafka security protocol | Prod Optional | `SASL_SSL` | `KafkaConfig.java` |
| `KAFKA_SASL_MECHANISM` | Cloud Kafka SASL mechanism | Prod Optional | `SCRAM-SHA-256` | `KafkaConfig.java` |
| `KAFKA_SASL_JAAS_CONFIG` | Cloud Kafka JAAS credentials | Prod Optional | `ScramLoginModule ...` | `KafkaConfig.java` |
| `RAZORPAY_API_KEY` | Key ID for Razorpay API | Required for Payments | `rzp_test_...` | `PaymentController.java`, `RazorPayService.java` |
| `RAZORPAY_API_SECRET` | Secret key for Razorpay API & payment signature verification | Required for Payments | *(secret)* | `RazorPayService.java` |
| `RAZORPAY_WEBHOOK_SECRET` | Dedicated webhook HMAC secret | Required for Webhooks | *(empty by default)* | `RazorPayService.java` |
| `RESEND_API_KEY` | API key for Resend HTTP email delivery | Required for Emails | *(secret)* | `ResendEmailService.java` |
| `RESEND_FROM_EMAIL` | Sender address for Resend | Optional | `onboarding@resend.dev` | `ResendEmailService.java` |
| `RESEND_TEST_RECIPIENT` | Fallback recipient on Resend free/testing domains | Optional | `likithgowdam10@gmail.com` | `ResendEmailService.java` |
| `SPRING_MAIL_HOST` / `PORT` / `USERNAME` / `PASSWORD` | Legacy SMTP settings for `/api/test/send-email` | Optional | `smtp.gmail.com` / `465` | `application.properties`, `TestEmailController.java` |
| `REDIS_HOST` | Redis server hostname | Optional | `localhost` | `application.properties` |
| `REDIS_PORT` | Redis server port | Optional | `6379` | `application.properties` |
| `ACTUATOR_HEALTH_SHOW_DETAILS` | Actuator health detail visibility | Optional | `when_authorized` | `application.properties` |
| `VITE_API_URL` | Base URL for frontend REST API calls | Optional | `http://localhost:8081/api` | `axios.jsx`, `AdminProducts.jsx` |

---

## 16. Testing, CI/CD & End-to-End Flow Summary

### Automated Testing & Benchmarking
* **Backend Test Suite (`backend/src/test/java/com/likhith/ecomproj/`):** 10 test classes running on an isolated H2 in-memory database (`application-test.properties`): `EcomProjApplicationTests`, `CartServiceConcurrencyTest`, `KafkaIdempotentConsumerTest`, `OrderEventProducerTest`, `OrderServiceIntegrationTest`, `PaymentSecurityAndVerificationTest`, `ProductPerformanceTest`, `ProductServiceTest`, `ProductStockOptimisticLockingTest`, and `UserServiceSecurityTest`.
* **Frontend E2E Suite (`frontend/e2e/checkout.spec.js`):** Playwright specs testing homepage branding, product search, and cart interactions (`npm run test:e2e`).
* **CI Pipeline (`.github/workflows/ci.yml`):** Automatically runs `mvn test` and `npx playwright test` on pushes/PRs to `main` and `master`.
* **Load & Benchmark Scripts:** `benchmark.js` (Node.js sequential checkout latency benchmark) and `k6-script.js` (Grafana k6 load test with 50 VUs for 20s).

### End-to-End Flow Diagram

```mermaid
flowchart TD
    A[Shopper Registers & Logs in on /login] --> B[JWT Token saved in localStorage]
    B --> C[Browse Catalog on Home Page / - Redis Cached ProductSummaryDTO]
    C --> D[Filter by Category or Search Keyword]
    D --> E[Select Product & Add to Cart -> POST /api/cart -> cart_items table]
    E --> F[Open /cart & Review DB Cart Items]
    F --> G{Select Payment Method}

    G -- "Razorpay Payment" --> H[POST /api/payments/create-order - Server calculates total]
    H --> I[Open Razorpay Checkout Dialog]
    I --> J[User Pays -> Signature returned]
    J --> K[POST /api/orders/checkout]

    G -- "Manual Checkout" --> L[Open CheckoutPopup Modal]
    L --> M[Confirm Purchase - PAY_MANUAL_*]
    M --> K

    K --> N[OrderService @Transactional: Save Order, Clear cart_items, Save OutboxEvent]
    N --> O[OutboxPublisher polls every 5s -> Kafka topic order-events]

    O --> P[EmailNotificationConsumer]
    P --> Q[Send HTML Confirmation Email via Resend HTTP API]

    O --> R[InventoryUpdateConsumer]
    R --> S[Check processed_events + Decrement stockQuantity with @Version]
    S --> T[Update available=false if stock=0 / DLT on repeated failure]

    K --> U[Refresh Cart & Catalog -> Admin audits order in /admin/orders]
```

---

## 17. Executive Summary

> [!IMPORTANT]
> **One-Page Project Overview for Stakeholders, Recruiters, and Technical Reviewers**

### What Is The Platform?
The **Full-Stack E-Commerce Application** is a cloud-deployed, event-driven e-commerce system built with **Spring Boot 3.3.2 (Java 21)** and **React 18 (Vite 5)**, pairing a responsive storefront and admin suite with **Redis caching**, a **Transactional Outbox + Apache Kafka** pipeline, **Razorpay** payments, **Resend** HTTP email delivery, and **Prometheus/Grafana** observability.

### Key Architectural Strengths
1. **Stateless JWT Security & Payment Integrity:** Enforces `USER`/`ADMIN` RBAC, startup validation of `JWT_SECRET`, server-side order total calculation, and HMAC-SHA256 verification for both Razorpay checkout callbacks and webhooks.
2. **Reliable Asynchronous Processing (Transactional Outbox + Kafka):** Checkout commits the order, clears the database cart, and writes an `OutboxEvent` atomically. `OutboxPublisher` delivers events to Kafka `order-events`, where idempotent consumers (`processed_events`, `@Version` optimistic locking, `.DLT` recovery) handle stock updates and Resend email notifications without blocking checkout.
3. **High-Performance Reads (DTO Projections + Redis Cache-Aside):** `ProductSummaryDTO` eliminates BLOB transfers on list views, optional pagination scales large catalogs, and Redis caches hot product queries with automatic fallback to SQL if Redis is down.
4. **Production Observability & Automated Quality Gates:** Includes `X-Correlation-ID` tracing, `GlobalExceptionHandler`, Spring Boot Actuator + Prometheus/Grafana monitoring, 10 backend JUnit/Mockito/H2 test suites, Playwright E2E tests, and GitHub Actions CI.

### Tech Stack Snapshot
* **Frontend:** React 18, Vite 5, React Router v6, Axios, Bootstrap 5, React Bootstrap, Sass, Playwright, Vercel.
* **Backend:** Java 21, Spring Boot 3.3.2, Spring Security, Spring Data JPA, Spring Data Redis, Spring Kafka, Spring Boot Actuator + Micrometer Prometheus, Lombok, Render (Docker).
* **Database, Cache & Messaging:** MySQL 8+ / Neon PostgreSQL / H2, Redis, Apache Kafka (KRaft / Aiven SASL_SSL), Resend HTTP API.
* **Integrations & Monitoring:** Razorpay Java SDK & Checkout JS, Prometheus, Grafana.

---
