ALTER TABLE demo_link_orders ADD COLUMN gateway varchar(10) NOT NULL DEFAULT 'RAZORPAY'
    CHECK (gateway IN ('RAZORPAY', 'CASHFREE'));
ALTER TABLE demo_link_orders ADD CHECK (gateway <> 'CASHFREE' OR mode = 'TEST');

ALTER TABLE demo_link_webhook_inbox ADD COLUMN gateway varchar(10) NOT NULL DEFAULT 'RAZORPAY'
    CHECK (gateway IN ('RAZORPAY', 'CASHFREE'));
ALTER TABLE demo_link_webhook_inbox DROP CONSTRAINT demo_link_webhook_inbox_pkey,
    ADD PRIMARY KEY (mode, gateway, event_id);
