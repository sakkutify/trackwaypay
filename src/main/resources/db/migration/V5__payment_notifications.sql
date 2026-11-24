CREATE TABLE merchant_payment_revisions (
    merchant_id uuid PRIMARY KEY,
    revision bigint NOT NULL
);

CREATE TABLE webhook_deliveries (
    event_id bigint PRIMARY KEY REFERENCES payment_events (id),
    state text NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING', 'DELIVERED', 'FAILED')),
    attempts integer NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    last_http_status integer,
    lease_id uuid,
    lease_until timestamptz
);
CREATE INDEX webhook_due_idx ON webhook_deliveries (next_attempt_at, event_id) WHERE state = 'PENDING';

CREATE TABLE demo_webhook_receipts (
    event_id bigint PRIMARY KEY,
    merchant_id uuid NOT NULL,
    payment_id uuid NOT NULL,
    event_type text NOT NULL,
    order_reference varchar(100) NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now()
);

CREATE FUNCTION notify_payment_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE owner uuid;
BEGIN
    SELECT merchant_id INTO STRICT owner FROM payments WHERE id = NEW.payment_id;
    INSERT INTO merchant_payment_revisions (merchant_id, revision) VALUES (owner, 1)
    ON CONFLICT (merchant_id) DO UPDATE SET revision = merchant_payment_revisions.revision + 1;
    IF NEW.status IN ('CAPTURED', 'DECLINED', 'SETTLED', 'REFUNDED') THEN
        INSERT INTO webhook_deliveries (event_id) VALUES (NEW.id);
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER payment_notifications AFTER INSERT ON payment_events
FOR EACH ROW EXECUTE FUNCTION notify_payment_change();
CREATE FUNCTION notify_webhook_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE owner uuid;
BEGIN
    IF OLD.state IS DISTINCT FROM NEW.state OR OLD.attempts IS DISTINCT FROM NEW.attempts THEN
        SELECT p.merchant_id INTO STRICT owner FROM payment_events e
        JOIN payments p ON p.id = e.payment_id WHERE e.id = NEW.event_id;
        UPDATE merchant_payment_revisions SET revision = revision + 1 WHERE merchant_id = owner;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER webhook_notifications AFTER UPDATE ON webhook_deliveries
FOR EACH ROW EXECUTE FUNCTION notify_webhook_change();