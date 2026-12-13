# Polyglot Migration & Rollback Runbook

## 1. Pre-Migration Checklist
1. Back up the existing SQL database (`pg_dump` or `mysqldump`).
2. Start core & polyglot infrastructure profiles:
   ```powershell
   docker compose --profile core --profile polyglot up -d
   ```
3. Verify `pgvector` extension is enabled (`CREATE EXTENSION IF NOT EXISTS vector;` runs automatically via `infra/postgres/init-pgvector.sql` and `PostgresPolyglotInitializer`).
4. Ensure environment variables in `.env` are populated (`SPRING_DATASOURCE_*`, `MONGODB_URI`, `SEAWEEDFS_*`, `GROQ_API_KEY`, `GEMINI_API_KEY`, `JWT_SECRET`).

## 2. Executing Idempotent Catalog & Media Migration
Run with `purgeLegacyImages=false` first (safe dual-retention mode):
```powershell
python scripts/migrate_catalog_polyglot.py --api-base http://localhost:8081/api --admin-user <ADMIN_USER> --admin-password <ADMIN_PASSWORD>
```
What this does:
1. Iterates all rows in SQL `product`.
2. Uploads non-null `image_data` bytes to SeaweedFS (`products/{productId}/{uuid}.{ext}`) and verifies `headObject` existence.
3. Upserts `product_catalog` documents in MongoDB with descriptions and SeaweedFS `MediaAsset` metadata.
4. Runs `reconcileCatalog` to confirm PostgreSQL, MongoDB, and SeaweedFS parity.

After verifying images load properly via `GET /api/product/{id}/image`, optionally clear SQL `image_data` BLOBs:
```powershell
python scripts/migrate_catalog_polyglot.py --api-base http://localhost:8081/api --admin-user <ADMIN_USER> --admin-password <ADMIN_PASSWORD> --purge-legacy-blobs --delete-orphans
```

## 3. Rebuilding Vector Embeddings & FTS Projections
Trigger full or incremental embedding reindexing (respecting Gemini free-tier batch limits):
```bash
POST /api/admin/embeddings/reindex?force=false
```
- `force=false`: embeds only products whose `content_hash` or `embedding_model`/`model_version` changed.
- `force=true`: rebuilds all vectors (e.g., after changing `GEMINI_EMBEDDING_DIMENSIONS`).

## 4. Rollback & Recovery Procedures
- **Storage Rollback:** Because `image_data` is retained until `--purge-legacy-blobs` is explicitly invoked, setting `SEAWEEDFS_ENABLED=false` immediately reverts image serving to SQL `image_data` with zero downtime.
- **MongoDB Rollback:** Setting `MONGODB_ENABLED=false` reverts `GET /api/product/{id}` cleanly to PostgreSQL `Product` fields.
- **AI Provider Outage / Rollback:** Setting `AI_SHOPPING_ENABLED=false` (or removing `GROQ_API_KEY`) automatically switches `/api/ai/chat` to deterministic `HybridSearchService` fallback while Traditional Shopping continues uninterrupted.
- **Manual Checkout Safety:** Ensure `SPRING_PROFILES_ACTIVE=prod` (or `MANUAL_CHECKOUT_ENABLED=false`) in production so `PAY_MANUAL_*` payloads are always rejected with `403 Forbidden`.
