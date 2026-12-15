-- =============================================================================
-- ordering: the plate set rules a review found missing (SOAT-CODE-2, quote rework 2026-12-15; KE-HOACH 3.11;
-- LUONG-NGHIEP-VU 4.3). Module: order. Each is stated in Java too (CLAUDE.md §7), named beside it.
--
--   ordering.plate_set_still_needed(set)   one statement of "an order still needs this set": one of its SKUs is on a
--                                          customer order not finished, or a production order not yet in production
--                                          (nor cancelled or closed) prints with it. Read by PlateSetService.skuRetired
--                                          (PlateUsageQuery.stillNeeded) and by tg_plate_set_sku_retired.
--   tg_plate_set_sku_retired               a set is retired SKU_RETIRED only once every SKU printing with it is
--                                          OBSOLETE (a BLOCKED one may be sold again) and no order still needs it
--                                          (#4, #5).
--   tg_plate_set_remake_base               a remake names a base in the state its cause says: REMAKE_EXPIRED a set
--                                          retired REPLACED by it, REMAKE_WORN a set retired WORN or OTHER,
--                                          REMAKE_WORKSHOP one retired DAMAGED_OR_LOST_BY_WORKSHOP or OTHER (#6).
--   uk_plate_set_one_remake                a set is made again once (#9).
--   tg_production_order_plates_live        deferred: a production order is sent only while every line prints with
--                                          plates that exist - its set, and a PARTIAL set's base, not RETIRED (#1).
--   tg_production_order_plates_made        (function replaced) deferred: a production order goes into production with
--                                          every line's set made and not RETIRED, nor a PARTIAL set's base (#1).
--
-- Expiry is not stated here: EXPIRED is worked out from the print method's limits as they are now, what the set
-- printed and the coordinator's extension (PlateSet.expired, PlateUsageQuery.page), and sending refuses an expired
-- set in Java only (PlateSetService.requireSendable), as the band check of a print rule is Java only.
-- =============================================================================

-- 1. An order still needs a set ------------------------------------------------------------------------------------------

-- A customer order is finished when nothing more will be produced for it: delivered (with whatever followed),
-- completed, refunded, cancelled or closed. SHIPPED and RETURN_REQUESTED are not: a delivery may still fail and be
-- made up, and keeping a set a little longer than needed costs nothing, retiring it early stops a production order.
CREATE FUNCTION ordering.plate_set_still_needed(set_id UUID) RETURNS BOOLEAN
    LANGUAGE sql STABLE
    AS $$
    SELECT EXISTS (SELECT 1 FROM ordering.plate_set_sku p
                     JOIN ordering.order_line l ON l.sku = p.sku
                     JOIN ordering.customer_order o ON o.id = l.order_id
                    WHERE p.plate_set_id = set_id
                      AND o.status NOT IN ('DELIVERED', 'RETURNED', 'REFUNDED', 'PARTIALLY_REFUNDED', 'COMPLETED',
                                           'CANCELLED', 'CLOSED'))
        OR EXISTS (SELECT 1 FROM ordering.production_order_line l
                     JOIN ordering.production_order o ON o.id = l.production_order_id
                    WHERE l.plate_set_id = set_id AND o.production_started_at IS NULL
                      AND o.status NOT IN ('CANCELLED', 'CLOSED'))
$$;

COMMENT ON FUNCTION ordering.plate_set_still_needed(UUID) IS 'SOAT-CODE-2 #4: one of the set''s SKUs is on a customer order not finished, or a production order not yet in production prints with it. A set an order still needs is not retired with its SKU.';

-- 2. Retired with its SKUs only when they all ended and no order needs it --------------------------------------------------

CREATE FUNCTION ordering.check_plate_set_sku_retired() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    sold VARCHAR(64);
BEGIN
    SELECT p.sku INTO sold
      FROM ordering.plate_set_sku p JOIN product.customer_skus c ON c.id = p.customer_sku_id
     WHERE p.plate_set_id = NEW.id AND c.status <> 'OBSOLETE'
     ORDER BY p.sku LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'plate set %: SKU % still prints with it, so it is not retired with its SKUs', NEW.id, sold
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_sku_retired';
    END IF;
    IF ordering.plate_set_still_needed(NEW.id) THEN
        RAISE EXCEPTION 'plate set %: an order still needs it, so it is not retired with its SKUs', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_sku_retired';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_plate_set_sku_retired BEFORE UPDATE OF status, retired_kind ON ordering.plate_set
    FOR EACH ROW WHEN (NEW.retired_kind = 'SKU_RETIRED' AND OLD.status <> 'RETIRED')
    EXECUTE FUNCTION ordering.check_plate_set_sku_retired();

-- 3. A remake builds on a set in the state its cause names, once -----------------------------------------------------------

CREATE FUNCTION ordering.check_plate_set_remake_base() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    base_kind VARCHAR(32);
BEGIN
    -- coalesce: a base not retired has no kind, and a NULL would make the whole test NULL, which IF reads as false.
    SELECT coalesce(s.retired_kind, '') INTO base_kind FROM ordering.plate_set s WHERE s.id = NEW.based_on_set_id;
    IF NOT ((NEW.cause = 'REMAKE_EXPIRED' AND base_kind = 'REPLACED')
            OR (NEW.cause = 'REMAKE_WORN' AND base_kind IN ('WORN', 'OTHER'))
            OR (NEW.cause = 'REMAKE_WORKSHOP' AND base_kind IN ('DAMAGED_OR_LOST_BY_WORKSHOP', 'OTHER'))) THEN
        RAISE EXCEPTION 'plate set %: a % remake builds on a set retired for that reason, not on one retired %',
            NEW.id, NEW.cause, coalesce(nullif(base_kind, ''), '(not retired)')
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_remake_base';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_plate_set_remake_base BEFORE INSERT ON ordering.plate_set
    FOR EACH ROW WHEN (NEW.cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP'))
    EXECUTE FUNCTION ordering.check_plate_set_remake_base();

CREATE UNIQUE INDEX uk_plate_set_one_remake ON ordering.plate_set (based_on_set_id)
    WHERE cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP');

-- 4. Sent and started only with plates that exist ----------------------------------------------------------------------------

-- The first line printing with a retired set, or with a PARTIAL set whose base is retired; NULL when none.
CREATE FUNCTION ordering.production_order_retired_plates(po_id UUID) RETURNS TEXT
    LANGUAGE sql STABLE
    AS $$
    SELECT 'plate set ' || coalesce(b.id, s.id) || ' of SKU ' || l.sku || ' is retired'
      FROM ordering.production_order_line l
      JOIN ordering.plate_set s ON s.id = l.plate_set_id
      LEFT JOIN ordering.plate_set b ON b.id = s.based_on_set_id AND s.cause = 'PARTIAL' AND b.status = 'RETIRED'
     WHERE l.production_order_id = po_id AND (s.status = 'RETIRED' OR b.id IS NOT NULL)
     ORDER BY l.id LIMIT 1
$$;

CREATE FUNCTION ordering.check_production_order_plates_live() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    retired TEXT;
BEGIN
    retired := ordering.production_order_retired_plates(NEW.id);
    IF retired IS NOT NULL THEN
        RAISE EXCEPTION 'production order %: sent while %', NEW.code, retired
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_production_order_plates_live';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_production_order_plates_live AFTER UPDATE OF status
    ON ordering.production_order DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (NEW.status = 'SENT' AND OLD.status IS DISTINCT FROM NEW.status)
    EXECUTE FUNCTION ordering.check_production_order_plates_live();

CREATE OR REPLACE FUNCTION ordering.check_production_order_plates_made() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    unmade  RECORD;
    retired TEXT;
BEGIN
    SELECT l.sku, s.id INTO unmade
      FROM ordering.production_order_line l JOIN ordering.plate_set s ON s.id = l.plate_set_id
     WHERE l.production_order_id = NEW.id AND s.status = 'NOT_MADE'
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'production order %: in production while plate set % of SKU % is not made', NEW.code,
            unmade.id, unmade.sku USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_production_order_plates_made';
    END IF;
    retired := ordering.production_order_retired_plates(NEW.id);
    IF retired IS NOT NULL THEN
        RAISE EXCEPTION 'production order %: in production while %', NEW.code, retired
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_production_order_plates_made';
    END IF;
    RETURN NULL;
END
$$;
