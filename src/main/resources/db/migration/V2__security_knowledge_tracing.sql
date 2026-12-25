CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE users (
    username            TEXT PRIMARY KEY,
    password_hash       TEXT NOT NULL,
    role                TEXT NOT NULL CHECK (role IN ('MERCHANT', 'OPERATOR', 'APPROVER', 'ADMIN')),
    merchant_account_id UUID REFERENCES accounts (id),
    CHECK ((role = 'MERCHANT') = (merchant_account_id IS NOT NULL))
);

-- Two-person rule: whoever asked for an investigation cannot approve its result.
ALTER TABLE investigations ADD COLUMN requested_by TEXT NOT NULL DEFAULT 'unknown';
ALTER TABLE investigations ADD CONSTRAINT two_person_rule CHECK (decided_by IS NULL OR decided_by <> requested_by);

CREATE TABLE knowledge (
    id        BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kind      TEXT NOT NULL CHECK (kind IN ('RUNBOOK', 'CASE')),
    source    TEXT NOT NULL UNIQUE,
    body      TEXT NOT NULL,
    embedding vector(384) NOT NULL,
    words     tsvector GENERATED ALWAYS AS (to_tsvector('english', body)) STORED
);
CREATE INDEX knowledge_embedding ON knowledge USING hnsw (embedding vector_cosine_ops);
CREATE INDEX knowledge_words ON knowledge USING gin (words);

-- Carries the trace across the outbox, so one trace covers the request and the later bank call.
ALTER TABLE outbox ADD COLUMN trace_parent TEXT;
