ALTER TABLE payments DROP CONSTRAINT payments_status_check;
ALTER TABLE payments ADD CHECK (status IN ('AUTHORIZED', 'DECLINED', 'CAPTURED', 'CANCELLED', 'SETTLED', 'REFUNDED'));

ALTER TABLE capture_journals RENAME TO ledger_journals;
ALTER TABLE ledger_journals ADD COLUMN kind text NOT NULL DEFAULT 'CAPTURE';
ALTER TABLE ledger_journals ADD CHECK (kind IN ('CAPTURE', 'SETTLEMENT', 'REFUND'));
ALTER TABLE ledger_journals DROP CONSTRAINT capture_journals_pkey;
ALTER TABLE ledger_journals ADD PRIMARY KEY (payment_id, kind);

CREATE TABLE settlement_outbox (
    event_id uuid PRIMARY KEY,
    payment_id uuid NOT NULL UNIQUE REFERENCES payments (id),
    created_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz
);
CREATE INDEX settlement_outbox_pending_idx ON settlement_outbox (created_at, event_id) WHERE published_at IS NULL;

CREATE TABLE processed_settlement_events (
    event_id uuid PRIMARY KEY,
    processed_at timestamptz NOT NULL DEFAULT now()
);

INSERT INTO settlement_outbox (event_id, payment_id)
SELECT gen_random_uuid(), id FROM payments WHERE status = 'CAPTURED';