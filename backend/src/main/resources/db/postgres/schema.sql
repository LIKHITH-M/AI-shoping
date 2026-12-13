-- ===================================================================
-- PostgreSQL + pgvector Polyglot Schema Foundation
-- Executed automatically on PostgreSQL startup (skipped on H2 tests)
-- ===================================================================

CREATE EXTENSION IF NOT EXISTS vector;

-- Searchable catalog projection for PostgreSQL Full-Text Search (FTS)
CREATE TABLE IF NOT EXISTS product_search_projection (
    product_id BIGINT PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    brand VARCHAR(255),
    category VARCHAR(255),
    description TEXT,
    attributes_text TEXT,
    price NUMERIC(12, 2) NOT NULL DEFAULT 0,
    available BOOLEAN NOT NULL DEFAULT TRUE,
    stock_quantity INT NOT NULL DEFAULT 0,
    search_tsv tsvector,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_proj_search_tsv
    ON product_search_projection USING GIN (search_tsv);
CREATE INDEX IF NOT EXISTS idx_proj_category_price
    ON product_search_projection (category, available, price);

-- Vector embeddings table (derived data, tracks embedding model version & content hash)
CREATE TABLE IF NOT EXISTS product_embeddings (
    product_id BIGINT PRIMARY KEY,
    embedding_model VARCHAR(120) NOT NULL,
    model_version VARCHAR(64) NOT NULL,
    content_hash VARCHAR(64) NOT NULL,
    embedding vector(768) NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_product_embeddings_hnsw
    ON product_embeddings USING hnsw (embedding vector_cosine_ops)
    WITH (m = 16, ef_construction = 64);

-- Processed customer preference profiles generated asynchronously from orders & behavior events
CREATE TABLE IF NOT EXISTS customer_preference_profiles (
    username VARCHAR(255) PRIMARY KEY,
    pseudonymous_id VARCHAR(128) NOT NULL,
    preferred_categories JSONB NOT NULL DEFAULT '{}'::jsonb,
    preferred_brands JSONB NOT NULL DEFAULT '{}'::jsonb,
    avg_spend NUMERIC(12, 2) NOT NULL DEFAULT 0,
    min_spend NUMERIC(12, 2) NOT NULL DEFAULT 0,
    max_spend NUMERIC(12, 2) NOT NULL DEFAULT 0,
    recent_interests JSONB NOT NULL DEFAULT '[]'::jsonb,
    spec_preferences JSONB NOT NULL DEFAULT '{}'::jsonb,
    order_count INT NOT NULL DEFAULT 0,
    personalization_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
