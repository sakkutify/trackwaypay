CREATE TABLE payments (
    id uuid PRIMARY KEY,
    order_reference varchar(100) NOT NULL,
    amount_paise bigint NOT NULL CHECK (amount_paise > 0),
    status varchar(20) NOT NULL CHECK (status IN ('AUTHORIZED', 'DECLINED', 'CAPTURED')),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE idempotency_requests (
    operation varchar(20) NOT NULL,
    request_key varchar(128) NOT NULL,
    fingerprint char(64) NOT NULL,
    payment_id uuid REFERENCES payments (id),
    result_status varchar(20),
    PRIMARY KEY (operation, request_key),
    CHECK ((payment_id IS NULL) = (result_status IS NULL))
);

-- A capture journal represents two equal postings by storing one amount
-- and distinct debit and credit accounts in the same row.
CREATE TABLE capture_journals (
    payment_id uuid PRIMARY KEY REFERENCES payments (id),
    amount_paise bigint NOT NULL CHECK (amount_paise > 0),
    debit_account text NOT NULL,
    credit_account text NOT NULL CHECK (debit_account <> credit_account),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE payment_events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id uuid NOT NULL REFERENCES payments (id),
    status varchar(20) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (payment_id, status)
);
