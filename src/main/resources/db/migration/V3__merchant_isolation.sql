-- Earlier builds had a single shared sandbox. Reserve those rows for the legacy owner.
ALTER TABLE payments ADD COLUMN merchant_id uuid NOT NULL DEFAULT '00000000-0000-0000-0000-000000000001';
ALTER TABLE payments ALTER COLUMN merchant_id DROP DEFAULT;
ALTER TABLE payments ADD UNIQUE (merchant_id, id);

ALTER TABLE idempotency_requests ADD COLUMN merchant_id uuid NOT NULL DEFAULT '00000000-0000-0000-0000-000000000001';
ALTER TABLE idempotency_requests ALTER COLUMN merchant_id DROP DEFAULT;
ALTER TABLE idempotency_requests DROP CONSTRAINT idempotency_requests_pkey;
ALTER TABLE idempotency_requests ADD PRIMARY KEY (merchant_id, operation, request_key);
ALTER TABLE idempotency_requests DROP CONSTRAINT idempotency_requests_payment_id_fkey;
ALTER TABLE idempotency_requests ADD FOREIGN KEY (merchant_id, payment_id) REFERENCES payments (merchant_id, id);