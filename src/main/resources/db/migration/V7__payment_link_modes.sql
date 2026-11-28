ALTER TABLE demo_link_orders ADD COLUMN mode varchar(4) NOT NULL DEFAULT 'TEST' CHECK (mode IN ('TEST', 'LIVE'));
ALTER TABLE demo_link_orders
    DROP CONSTRAINT demo_link_orders_merchant_id_idempotency_key_key,
    DROP CONSTRAINT demo_link_orders_merchant_id_order_reference_key,
    ADD UNIQUE (mode, merchant_id, idempotency_key),
    ADD UNIQUE (mode, merchant_id, order_reference);

ALTER TABLE demo_link_webhook_inbox ADD COLUMN mode varchar(4) NOT NULL DEFAULT 'TEST';
ALTER TABLE demo_link_webhook_inbox DROP CONSTRAINT demo_link_webhook_inbox_pkey, ADD PRIMARY KEY (mode, event_id);
