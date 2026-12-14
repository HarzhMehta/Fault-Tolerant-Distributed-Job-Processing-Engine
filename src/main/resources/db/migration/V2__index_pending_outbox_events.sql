CREATE INDEX outbox_pending_events_order
    ON outbox_events (created_at, id)
    WHERE published_at IS NULL;
