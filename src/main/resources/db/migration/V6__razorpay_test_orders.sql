CREATE TABLE demo_link_orders (
    id uuid PRIMARY KEY,
    merchant_id uuid NOT NULL,
    order_reference varchar(100) NOT NULL,
    amount_paise bigint NOT NULL CHECK (amount_paise BETWEEN 100 AND 10000000),
    idempotency_key uuid NOT NULL,
    state varchar(24) NOT NULL CHECK (state IN (
        'LINK_PENDING', 'AWAITING_PAYMENT', 'FAILED', 'PAID', 'EXPIRED',
        'CANCELLED', 'REFUND_PENDING', 'REFUNDED', 'REFUND_FAILED', 'REFUND_UNAVAILABLE', 'SIMULATED_REFUND'
    )),
    provider_link_id varchar(80) UNIQUE,
    provider_order_id varchar(80) UNIQUE,
    provider_payment_id varchar(80) UNIQUE,
    provider_refund_id varchar(80) UNIQUE,
    checkout_url text,
    created_at timestamptz NOT NULL DEFAULT now(),
    last_provider_check_at timestamptz,
    paid_at timestamptz,
    refunded_at timestamptz,
    simulated_settlement_at timestamptz,
    UNIQUE (merchant_id, idempotency_key),
    UNIQUE (merchant_id, order_reference),
    CHECK ((provider_link_id IS NULL) = (checkout_url IS NULL))
);

CREATE INDEX demo_link_orders_merchant_recent
    ON demo_link_orders (merchant_id, created_at DESC, id DESC);

CREATE TABLE demo_link_events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES demo_link_orders (id),
    event_type varchar(32) NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX demo_link_events_order ON demo_link_events (order_id, id);

CREATE TABLE demo_link_webhook_inbox (
    event_id varchar(128) PRIMARY KEY,
    received_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE demo_link_journals (
    order_id uuid NOT NULL REFERENCES demo_link_orders (id),
    journal_kind varchar(24) NOT NULL CHECK (journal_kind IN ('PAYMENT', 'SIMULATED_SETTLEMENT', 'REFUND')),
    debit_account varchar(40) NOT NULL,
    credit_account varchar(40) NOT NULL,
    amount_paise bigint NOT NULL CHECK (amount_paise > 0),
    posted_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (order_id, journal_kind),
    CHECK (debit_account <> credit_account)
);
