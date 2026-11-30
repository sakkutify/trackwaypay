CREATE TABLE demo_link_refunds (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES demo_link_orders(id),
    request_key uuid NOT NULL,
    amount_paise bigint NOT NULL CHECK (amount_paise > 0),
    state varchar(16) NOT NULL CHECK (state IN ('SUBMITTING', 'PENDING', 'PROCESSED', 'FAILED', 'REJECTED', 'SIMULATED')),
    provider_id varchar(80) UNIQUE,
    created_at timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz,
    UNIQUE (order_id, request_key)
);

CREATE TABLE demo_link_refund_journals (
    refund_id uuid PRIMARY KEY REFERENCES demo_link_refunds(id),
    amount_paise bigint NOT NULL CHECK (amount_paise > 0),
    debit_account text NOT NULL,
    credit_account text NOT NULL CHECK (debit_account <> credit_account),
    posted_at timestamptz NOT NULL DEFAULT now()
);
