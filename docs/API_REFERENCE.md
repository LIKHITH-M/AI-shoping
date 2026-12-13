# API Reference (Upgraded AI & Polyglot E-Commerce)

## Authentication & Privacy
- `POST /api/auth/register` — Register user (always forces role `USER`).
- `POST /api/auth/login` — Authenticate and receive JWT token (`Authorization: Bearer <token>`).
- `GET /api/privacy/personalization` — Check user's personalization opt-in status.
- `PUT /api/privacy/personalization` — `{ "personalizationEnabled": true|false }` (clearing stored preference profile on opt-out).
- `GET /api/preferences/me` — View sanitized preference profile for authenticated user.

## Polyglot Catalog & Media
- `GET /api/products` (`?page=&size=`) — Lightweight `ProductSummaryDTO` list (Redis-cached).
- `GET /api/product/{id}` — `ProductDetailDTO` merging PostgreSQL pricing/stock with MongoDB descriptions, dynamic `attributes`, and SeaweedFS `media`.
- `GET /api/product/{id}/image` — Streams product image from SeaweedFS (with legacy SQL BLOB fallback).
- `POST /api/product` (`ADMIN`) — Multipart `product` JSON (`ProductPayloadDTO` including `attributes`) + `imageFile` (validated & uploaded to SeaweedFS).
- `PUT /api/product/{id}` (`ADMIN`) — Updates product & cleans up replaced SeaweedFS object keys.
- `DELETE /api/product/{id}` (`ADMIN`) — Deletes from PostgreSQL, MongoDB, SeaweedFS, and `product_embeddings`.

## Semantic & Hybrid Search
- `GET /api/products/search?keyword=...` — Traditional keyword search (preserved).
- `GET /api/products/hybrid-search` (`?query=&category=&brand=&minPrice=&maxPrice=&onlyAvailable=true&limit=10`) — Hybrid FTS + `pgvector` RRF search with hard constraint & stock verification.
- `POST /api/products/hybrid-search` — JSON body supporting `requiredAttributes` map (e.g., `{"RAM": "16GB"}`).
- `GET /api/products/trending?limit=8` — Sliding-window trending products (Redis-cached).

## AI Shopping & Voice (Authenticated, Rate-Limited)
- `GET /api/ai/models` — Lists configured free-tier Groq chat, STT, and Gemini embedding models.
- `POST /api/ai/chat` — `{ "conversationId", "message", "model", "maxBudget", "category" }` -> Returns grounded `AiShoppingResponse` (verified product cards, optional comparison matrix, deterministic bundle plan, pending cart confirmations).
- `POST /api/ai/voice/transcribe` — Multipart `audio` upload -> Transcribes via Groq `whisper-large-v3-turbo` and deletes temp audio immediately.
- `POST /api/ai/compare` — `[productId1, productId2, ...]` -> Side-by-side comparison matrix.
- `POST /api/ai/optimize-bundle` — `{ "maxBudget", "categories", "queryHint" }` -> Deterministic budget-constrained bundle optimization.
- `POST /api/ai/cart/confirm` — `{ "productId", "quantity" }` -> Explicit user confirmation to add AI-recommended item to cart.
- `GET /api/ai/conversations`, `GET /api/ai/conversations/{id}`, `DELETE /api/ai/conversations/{id}` — Strictly scoped to authenticated user.

## Behavior Events & Admin Operations
- `POST /api/events/behavior` — Validated behavior tracking (`PRODUCT_VIEWED`, `PRODUCT_SEARCHED`, `AI_RECOMMENDATION_*`, etc.) pseudonymized before Kafka publishing.
- `POST /api/admin/catalog/migrate?purgeLegacyImages=false` (`ADMIN`) — Idempotent migration of legacy products & images.
- `POST /api/admin/catalog/reconcile?repairMissingDocs=true&deleteOrphanedObjects=false` (`ADMIN`) — Cross-DB consistency check & repair.
- `POST /api/admin/embeddings/reindex?force=false` (`ADMIN`) — Incremental/full product embedding indexing.
