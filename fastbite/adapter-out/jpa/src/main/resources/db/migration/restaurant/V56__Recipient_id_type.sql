-- How a foreign customer on a full invoice is identified (AEAT list L7: 02 to 07), sent as IDOtro/IDType.
-- Nullable and never backfilled: fiscal tickets are insert-only, and a ticket without a type keeps the
-- IDType it was always sent with (02 for EU countries, 04 otherwise).
ALTER TABLE fiscal_tickets ADD COLUMN recipient_id_type VARCHAR(2);
