CREATE INDEX payments_merchant_history_idx ON payments (merchant_id, created_at DESC, id DESC);
