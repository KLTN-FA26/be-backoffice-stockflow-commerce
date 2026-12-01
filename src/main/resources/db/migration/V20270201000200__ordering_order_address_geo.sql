-- =============================================================================
-- Coordinates on an order's address snapshot and on its address changes (kltn-docs 14 BR-24, 17 BR-32, decided
-- 2026-12-01). Module: order. Follows V20270201000100 (the address book's coordinates).
--
-- The order copies the address it was given from the customer's address book, coordinates included when the address
-- has them; changing the delivery address replaces them with the new address's (or with none). Booking an API carrier
-- sends them with the address text (09 BR-29).
--
-- What changes:
--   * ordering.customer_order: shipping_latitude / shipping_longitude / shipping_geo_source, and the same three for
--     billing. Both addresses are one embeddable in the application (OrderAddressJpaEmbeddable), so both get the
--     columns; a billing address comes from the same address book and keeps what it has there.
--   * ordering.order_address_change: previous_* and new_* geo columns, so the history of a change says which point
--     each side had.
--   * One CHECK per triple, as ck_address_geo: all set or all NULL, GOONG, within Vietnam.
--   * ordering.guard_order_label_lock() (tg_order_label_lock) now freezes the shipping coordinates with the rest of the
--     delivery address once the first carton is labelled (17 BR-16): otherwise a point could move after the lock.
--     The function is the baseline's, rewritten whole with the three columns added to the compared row.
--   * Nothing is backfilled (open question G15).
-- =============================================================================

ALTER TABLE ordering.customer_order
    ADD COLUMN shipping_latitude   numeric(9, 6),
    ADD COLUMN shipping_longitude  numeric(9, 6),
    ADD COLUMN shipping_geo_source varchar(16),
    ADD COLUMN billing_latitude    numeric(9, 6),
    ADD COLUMN billing_longitude   numeric(9, 6),
    ADD COLUMN billing_geo_source  varchar(16);

ALTER TABLE ordering.customer_order
    ADD CONSTRAINT ck_customer_order_shipping_geo CHECK (
        (shipping_latitude IS NULL AND shipping_longitude IS NULL AND shipping_geo_source IS NULL)
        OR (shipping_latitude IS NOT NULL AND shipping_longitude IS NOT NULL AND shipping_geo_source IS NOT DISTINCT FROM 'GOONG'
            AND shipping_latitude BETWEEN 6 AND 24 AND shipping_longitude BETWEEN 102 AND 118)),
    ADD CONSTRAINT ck_customer_order_billing_geo CHECK (
        (billing_latitude IS NULL AND billing_longitude IS NULL AND billing_geo_source IS NULL)
        OR (billing_latitude IS NOT NULL AND billing_longitude IS NOT NULL AND billing_geo_source IS NOT DISTINCT FROM 'GOONG'
            AND billing_latitude BETWEEN 6 AND 24 AND billing_longitude BETWEEN 102 AND 118));

ALTER TABLE ordering.order_address_change
    ADD COLUMN previous_latitude   numeric(9, 6),
    ADD COLUMN previous_longitude  numeric(9, 6),
    ADD COLUMN previous_geo_source varchar(16),
    ADD COLUMN new_latitude        numeric(9, 6),
    ADD COLUMN new_longitude       numeric(9, 6),
    ADD COLUMN new_geo_source      varchar(16);

ALTER TABLE ordering.order_address_change
    ADD CONSTRAINT ck_order_address_change_previous_geo CHECK (
        (previous_latitude IS NULL AND previous_longitude IS NULL AND previous_geo_source IS NULL)
        OR (previous_latitude IS NOT NULL AND previous_longitude IS NOT NULL AND previous_geo_source IS NOT DISTINCT FROM 'GOONG'
            AND previous_latitude BETWEEN 6 AND 24 AND previous_longitude BETWEEN 102 AND 118)),
    ADD CONSTRAINT ck_order_address_change_new_geo CHECK (
        (new_latitude IS NULL AND new_longitude IS NULL AND new_geo_source IS NULL)
        OR (new_latitude IS NOT NULL AND new_longitude IS NOT NULL AND new_geo_source IS NOT DISTINCT FROM 'GOONG'
            AND new_latitude BETWEEN 6 AND 24 AND new_longitude BETWEEN 102 AND 118));

CREATE OR REPLACE FUNCTION ordering.guard_order_label_lock() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF OLD.first_labeled_at IS NULL THEN
        IF NEW.first_labeled_at IS NOT NULL AND NEW.status = 'ON_HOLD' THEN
            RAISE EXCEPTION 'tg_order_label_lock: order % is on hold; its first carton is labelled once the hold is '
                'resolved (kltn-docs 08 BR-04)', OLD.order_number
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_label_lock';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.first_labeled_at IS DISTINCT FROM OLD.first_labeled_at THEN
        RAISE EXCEPTION 'tg_order_label_lock: order % was first labelled at %; that does not change',
            OLD.order_number, OLD.first_labeled_at
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_label_lock';
    END IF;
    IF ROW(NEW.shipping_recipient_name, NEW.shipping_phone, NEW.shipping_line1, NEW.shipping_line2,
           NEW.shipping_ward_code, NEW.shipping_ward_name, NEW.shipping_province_code, NEW.shipping_province_name,
           NEW.shipping_country_code, NEW.shipping_postal_code,
           NEW.shipping_latitude, NEW.shipping_longitude, NEW.shipping_geo_source)
       IS DISTINCT FROM
       ROW(OLD.shipping_recipient_name, OLD.shipping_phone, OLD.shipping_line1, OLD.shipping_line2,
           OLD.shipping_ward_code, OLD.shipping_ward_name, OLD.shipping_province_code, OLD.shipping_province_name,
           OLD.shipping_country_code, OLD.shipping_postal_code,
           OLD.shipping_latitude, OLD.shipping_longitude, OLD.shipping_geo_source) THEN
        RAISE EXCEPTION 'tg_order_label_lock: order % has a labelled carton; its delivery address does not change '
            '(kltn-docs 17 BR-16)', OLD.order_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_label_lock';
    END IF;
    RETURN NEW;
END
$$;
