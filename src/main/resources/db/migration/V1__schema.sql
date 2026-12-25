-- All amounts are BIGINT minor units (paise). Never floating point.

CREATE TABLE accounts (
    id       UUID PRIMARY KEY,
    code     TEXT NOT NULL UNIQUE,
    type     TEXT NOT NULL CHECK (type IN ('MERCHANT', 'SYSTEM')),
    -- Cached only for MERCHANT accounts. SYSTEM balances are derived from postings, so
    -- payments for different merchants never queue behind one hot clearing row.
    balance  BIGINT NOT NULL DEFAULT 0 CHECK (balance >= 0)
);

CREATE TABLE payments (
    id                  UUID PRIMARY KEY,
    merchant_account_id UUID NOT NULL REFERENCES accounts (id),
    idempotency_key     TEXT NOT NULL,
    request_hash        TEXT NOT NULL,
    bank_reference      TEXT NOT NULL UNIQUE,
    beneficiary         TEXT NOT NULL,
    amount              BIGINT NOT NULL CHECK (amount > 0),
    status              TEXT NOT NULL CHECK (status IN ('PENDING', 'SUBMITTED', 'UNKNOWN', 'SETTLED', 'FAILED')),
    status_checks       INT NOT NULL DEFAULT 0,
    next_check_at       TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (merchant_account_id, idempotency_key)
);
CREATE INDEX payments_to_check ON payments (next_check_at) WHERE status IN ('SUBMITTED', 'UNKNOWN');
CREATE INDEX payments_created ON payments (created_at);

CREATE TABLE payment_events (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id UUID NOT NULL REFERENCES payments (id),
    type       TEXT NOT NULL,
    detail     TEXT NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX payment_events_payment ON payment_events (payment_id);

CREATE TABLE journal_entries (
    id         UUID PRIMARY KEY,
    payment_id UUID REFERENCES payments (id),
    kind       TEXT NOT NULL CHECK (kind IN ('FUNDING', 'HOLD', 'SETTLE', 'RELEASE')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- A payment can be held, settled or released at most once, whatever the code does.
    UNIQUE (payment_id, kind)
);

CREATE TABLE postings (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    entry_id   UUID NOT NULL REFERENCES journal_entries (id),
    account_id UUID NOT NULL REFERENCES accounts (id),
    amount     BIGINT NOT NULL CHECK (amount <> 0)
);
CREATE INDEX postings_entry ON postings (entry_id);
CREATE INDEX postings_account ON postings (account_id);

-- Double entry: checked at commit, so a transaction may insert its postings one at a time.
CREATE FUNCTION assert_entry_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (SELECT sum(amount) FROM postings WHERE entry_id = NEW.entry_id) <> 0 THEN
        RAISE EXCEPTION 'journal entry % does not balance', NEW.entry_id;
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER postings_balanced AFTER INSERT ON postings
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION assert_entry_balanced();

CREATE FUNCTION reject_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
END $$;
CREATE TRIGGER postings_immutable BEFORE UPDATE OR DELETE ON postings
    FOR EACH ROW EXECUTE FUNCTION reject_change();
CREATE TRIGGER entries_immutable BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION reject_change();
CREATE TRIGGER events_immutable BEFORE UPDATE OR DELETE ON payment_events
    FOR EACH ROW EXECUTE FUNCTION reject_change();

CREATE TABLE outbox (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    topic        TEXT NOT NULL,
    message_key  TEXT NOT NULL,
    payload      TEXT NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ
);
CREATE INDEX outbox_unpublished ON outbox (id) WHERE published_at IS NULL;

CREATE TABLE bank_callbacks (
    event_id    TEXT PRIMARY KEY,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- The simulated bank's own books. Only the bank package reads or writes this table.
CREATE TABLE simulated_bank_records (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    reference  TEXT NOT NULL,
    amount     BIGINT NOT NULL,
    narration  TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX simulated_bank_reference ON simulated_bank_records (reference);

CREATE TABLE statements (
    id          UUID PRIMARY KEY,
    period_from TIMESTAMPTZ NOT NULL,
    period_to   TIMESTAMPTZ NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE statement_lines (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    statement_id UUID NOT NULL REFERENCES statements (id),
    reference    TEXT NOT NULL,
    amount       BIGINT NOT NULL,
    narration    TEXT NOT NULL
);
CREATE INDEX statement_lines_reference ON statement_lines (statement_id, reference);

CREATE TABLE breaks (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    statement_id UUID NOT NULL REFERENCES statements (id),
    type         TEXT NOT NULL,
    reference    TEXT NOT NULL,
    payment_id   UUID REFERENCES payments (id),
    our_amount   BIGINT,
    bank_amount  BIGINT,
    status       TEXT NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'RESOLVED', 'DISPUTED', 'ESCALATED')),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- Re-running reconciliation must not raise the same unresolved break twice.
CREATE UNIQUE INDEX breaks_one_active ON breaks (reference, type) WHERE status <> 'RESOLVED';

CREATE TABLE investigations (
    id          UUID PRIMARY KEY,
    break_id    UUID NOT NULL REFERENCES breaks (id),
    engine      TEXT NOT NULL,
    root_cause  TEXT NOT NULL,
    action      TEXT NOT NULL,
    confidence  TEXT NOT NULL,
    summary     TEXT NOT NULL,
    evidence    JSONB NOT NULL,
    trace       JSONB NOT NULL,
    status      TEXT NOT NULL DEFAULT 'PROPOSED' CHECK (status IN ('PROPOSED', 'APPROVED', 'REJECTED')),
    decided_by  TEXT,
    decided_at  TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX investigations_one_pending ON investigations (break_id) WHERE status = 'PROPOSED';

INSERT INTO accounts (id, code, type) VALUES
    ('00000000-0000-0000-0000-000000000001', 'BANK', 'SYSTEM'),
    ('00000000-0000-0000-0000-000000000002', 'PAYOUT_CLEARING', 'SYSTEM');
