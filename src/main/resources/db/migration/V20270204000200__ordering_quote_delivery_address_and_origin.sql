-- =============================================================================
-- The delivery address and the origin warehouse of a quote (shipping fee plan 2026-12-01, VC-7, VC-8, VC-9;
-- HOP-DONG-API §1.7, §2.2).
--
-- Why: the shipping fee is priced on a route (VC-5), so a quote names where the goods go before it is priced and sent.
-- Sales choose one of the customer's SHIPPING addresses (or add one to the book first); the quote keeps a snapshot of
-- it, because the snapshot - not the book - is what the customer sees, accepts (VC-8: accepting is agreeing to the
-- address) and what the order is delivered to. The book entry may change or go afterwards: deleting it only clears
-- delivery_address_id (ON DELETE SET NULL), the snapshot stays.
--
--   delivery_address_id         the book entry chosen; NULL once it was deleted, or when none was chosen
--   delivery_recipient_name ... the snapshot, all or nothing (ck_quote_delivery_address): a recipient, a phone and a
--   delivery_geo_source         ward are required because the order's address snapshot requires them (O-22); the
--                               province is the quote's delivery_province_code / _name, so it is not repeated
--   origin_warehouse_id         the warehouse Sales expect the goods to leave from (VC-9), for the route only: the real
--                               shipping warehouse is still chosen on the order
--
-- A draft without an address may still carry a province only, to try an estimate (VC-7). The send-readiness trigger
-- reads quote_line columns of the next file, so it is created there. No backfill: no quote had an address.
-- =============================================================================

ALTER TABLE ordering.quote
    ADD COLUMN delivery_address_id     UUID,
    ADD COLUMN delivery_recipient_name VARCHAR(200),
    ADD COLUMN delivery_phone          VARCHAR(32),
    ADD COLUMN delivery_line1          VARCHAR(255),
    ADD COLUMN delivery_line2          VARCHAR(255),
    ADD COLUMN delivery_ward_code      VARCHAR(20),
    ADD COLUMN delivery_ward_name      VARCHAR(120),
    ADD COLUMN delivery_country_code   VARCHAR(2),
    ADD COLUMN delivery_postal_code    VARCHAR(20),
    ADD COLUMN delivery_latitude       NUMERIC(9,6),
    ADD COLUMN delivery_longitude      NUMERIC(9,6),
    ADD COLUMN delivery_geo_source     VARCHAR(16),
    ADD COLUMN origin_warehouse_id     UUID,
    ADD CONSTRAINT fk_quote_delivery_address FOREIGN KEY (delivery_address_id)
        REFERENCES customer.address (id) ON DELETE SET NULL,
    ADD CONSTRAINT fk_quote_origin_warehouse FOREIGN KEY (origin_warehouse_id) REFERENCES warehouse.warehouse (id),
    ADD CONSTRAINT ck_quote_delivery_address CHECK (
        (delivery_line1 IS NULL AND delivery_line2 IS NULL AND delivery_recipient_name IS NULL AND delivery_phone IS NULL
         AND delivery_ward_code IS NULL AND delivery_ward_name IS NULL AND delivery_country_code IS NULL
         AND delivery_postal_code IS NULL AND delivery_address_id IS NULL)
        OR (COALESCE(btrim(delivery_line1), '') <> '' AND COALESCE(btrim(delivery_recipient_name), '') <> ''
            AND COALESCE(btrim(delivery_phone), '') <> '' AND COALESCE(btrim(delivery_ward_code), '') <> ''
            AND COALESCE(btrim(delivery_ward_name), '') <> '' AND delivery_country_code IS NOT NULL
            AND delivery_province_code IS NOT NULL)),
    ADD CONSTRAINT ck_quote_delivery_geo CHECK (
        (delivery_latitude IS NULL AND delivery_longitude IS NULL AND delivery_geo_source IS NULL)
        OR (delivery_latitude IS NOT NULL AND delivery_longitude IS NOT NULL AND delivery_line1 IS NOT NULL
            AND delivery_geo_source IS NOT DISTINCT FROM 'GOONG'
            AND delivery_latitude BETWEEN 6 AND 24 AND delivery_longitude BETWEEN 102 AND 118));
CREATE INDEX ix_quote_delivery_address ON ordering.quote (delivery_address_id) WHERE delivery_address_id IS NOT NULL;

COMMENT ON COLUMN ordering.quote.delivery_address_id IS 'VC-7: the customer''s SHIPPING address Sales chose for the quote; NULL when none, or once the book entry was deleted (the snapshot stays).';
COMMENT ON COLUMN ordering.quote.delivery_recipient_name IS 'VC-7, VC-8: snapshot of the delivery address taken when Sales chose it - what the customer sees and accepts and what the order is delivered to. With delivery_phone, delivery_line1/2, delivery_ward_*, delivery_country_code, delivery_postal_code: all or nothing.';
COMMENT ON COLUMN ordering.quote.delivery_latitude IS 'VC-7: the point of the address as the book kept it (Goong, 18 BR-13); NULL when it was never placed on the map.';
COMMENT ON COLUMN ordering.quote.origin_warehouse_id IS 'VC-9: the warehouse Sales expect the goods to leave from, used only to price the route. The real shipping warehouse is chosen on the order.';
