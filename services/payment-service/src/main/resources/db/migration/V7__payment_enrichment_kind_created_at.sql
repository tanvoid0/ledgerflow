-- GET /api/v1/payments/totals (the assistant's refund_total) reads WHERE kind = ? AND created_at in [from, to).
-- The (kind, category) index cannot range over time, so without this every question scans the whole read model,
-- which grows by a row per settled payment and refund. The extra index write lands on the async consumer, never
-- on the money path.
CREATE INDEX idx_payment_enrichment_kind_created_at ON payment_enrichment (kind, created_at);
