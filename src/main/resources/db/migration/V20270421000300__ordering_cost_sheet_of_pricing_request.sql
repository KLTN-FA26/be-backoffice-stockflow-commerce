-- =============================================================================
-- The cost sheets of a pricing request (quote rework 2026-12-18; THIET-KE-BE D3, D4, D13, D15, §2 L0). Module: order.
--
-- The Accountant now enters one unit cost per line of a pricing request, on the route the coordinator locked, freight
-- included. The storage stays ordering.sku_cost_sheet / sku_cost_break: a request's sheet names the request and the
-- route version it was costed on, and has exactly one break, at 1 carton - so every quote tier reads it, and the band
-- triggers (2130, 2140, 2150) stay true unchanged.
--
--   origin ENTERED       typed by the Accountant for the request (or, with no request, the SKU-level sheets of before);
--          EXTENDED      a new validity, the same cost - of the same SKU and the same request (or none);
--          REUSED        a request whose fingerprint equals an earlier request's of the same customer takes that one's
--                        sheet in force (D13): same break, same cost, same last day, nobody's entry;
--          ROUTE_CHANGE  an applied route change request re-costs a line: the new sheet supersedes the line's sheet of
--                        the same request;
--          COPIED_FROM_PARENT  T2's copy (SKU-level only), kept for the rows that have it.
--
-- One sheet in force per SKU and request (uk_sku_cost_sheet_active_per_request): the SKU-level sheets of before (no
-- request) and the requests' sheets coexist until L2's migration closes the former (status CLOSED, declared here so the
-- status lands once). A request's sheet is written only for a request COSTED or QUOTED at commit, on its current
-- route: a deferred rule, because the persistence layer inserts the sheets before it updates the request, and the reuse
-- moves a request from AWAITING_ROUTE to COSTED in the transaction that copies its sheets.
--
-- The history (sku_cost_sheet_change) gains REUSED (nobody's) and ROUTE_CHANGE.
-- =============================================================================

ALTER TABLE ordering.sku_cost_sheet
    ADD COLUMN pricing_request_id       UUID,
    ADD COLUMN pricing_request_route_id UUID,
    ADD COLUMN closed_at                TIMESTAMPTZ,
    ADD CONSTRAINT fk_sku_cost_sheet_pricing_request FOREIGN KEY (pricing_request_id)
        REFERENCES ordering.pricing_request (id) ON DELETE RESTRICT,
    ADD CONSTRAINT fk_sku_cost_sheet_pricing_request_route FOREIGN KEY (pricing_request_route_id)
        REFERENCES ordering.pricing_request_route (id) ON DELETE RESTRICT,
    ADD CONSTRAINT ck_sku_cost_sheet_request CHECK ((pricing_request_id IS NULL) = (pricing_request_route_id IS NULL)),
    DROP CONSTRAINT ck_sku_cost_sheet_origin,
    ADD CONSTRAINT ck_sku_cost_sheet_origin CHECK (
        origin IN ('ENTERED', 'EXTENDED', 'COPIED_FROM_PARENT', 'REUSED', 'ROUTE_CHANGE')
        AND (origin = 'ENTERED' OR source_sheet_id IS NOT NULL)
        AND (source_sheet_id IS NULL OR source_sheet_id <> id)
        AND ((entered_by IS NULL) = (origin IN ('COPIED_FROM_PARENT', 'REUSED')))
        AND (origin NOT IN ('REUSED', 'ROUTE_CHANGE') OR pricing_request_id IS NOT NULL)
        AND (origin <> 'COPIED_FROM_PARENT' OR pricing_request_id IS NULL)),
    DROP CONSTRAINT ck_sku_cost_sheet_status,
    ADD CONSTRAINT ck_sku_cost_sheet_status CHECK (status IN ('ACTIVE', 'SUPERSEDED', 'CLOSED')
        AND (status = 'CLOSED') = (closed_at IS NOT NULL)),
    DROP CONSTRAINT uk_sku_cost_sheet_active,
    -- One sheet in force per SKU and request, the SKU-level sheets (no request) counting as one more "request". Deferred,
    -- so the old sheet may be superseded after the new one is inserted, in whichever order the flush writes them.
    ADD CONSTRAINT uk_sku_cost_sheet_active_per_request EXCLUDE USING btree (customer_sku_id WITH =,
        (coalesce(pricing_request_id, '00000000-0000-0000-0000-000000000000'::uuid)) WITH =)
        WHERE (status = 'ACTIVE') DEFERRABLE INITIALLY DEFERRED;
CREATE INDEX ix_sku_cost_sheet_pricing_request ON ordering.sku_cost_sheet (pricing_request_id, sku)
    WHERE pricing_request_id IS NOT NULL;
CREATE INDEX ix_sku_cost_sheet_pricing_request_route ON ordering.sku_cost_sheet (pricing_request_route_id)
    WHERE pricing_request_route_id IS NOT NULL;

COMMENT ON COLUMN ordering.sku_cost_sheet.pricing_request_id IS 'Quote rework 18/12 (D3): the pricing request the sheet costs a line of; NULL for the SKU-level sheets of before (closed by L2''s migration).';
COMMENT ON COLUMN ordering.sku_cost_sheet.pricing_request_route_id IS 'The route version of the request the cost was entered on (the request''s current route at commit).';
COMMENT ON COLUMN ordering.sku_cost_sheet.closed_at IS 'When a sheet was taken out of force without a newer one (status CLOSED): the SKU-level sheets once every quote prices from a request (D4).';
COMMENT ON COLUMN ordering.sku_cost_sheet.origin IS 'ENTERED (typed), EXTENDED (same cost, new validity), REUSED (D13: an earlier request''s sheet with the same fingerprint), ROUTE_CHANGE (re-costed by an applied route change), COPIED_FROM_PARENT (T2, SKU-level only).';
COMMENT ON COLUMN ordering.sku_cost_sheet.entered_by IS 'Who typed or extended it; null exactly for COPIED_FROM_PARENT and REUSED, which nobody typed.';

-- What a sheet says never changes; status moves once (ACTIVE -> SUPERSEDED or CLOSED), its columns from null to a value.
DROP TRIGGER tg_sku_cost_sheet_immutable ON ordering.sku_cost_sheet;
CREATE TRIGGER tg_sku_cost_sheet_immutable BEFORE UPDATE ON ordering.sku_cost_sheet
    FOR EACH ROW EXECUTE FUNCTION platform.forbid_update_of('customer_sku_id', 'sku', 'customer_id', 'valid_from',
        'valid_until', 'entered_by', 'entered_at', 'origin', 'source_sheet_id', 'superseded_at', 'superseded_by_id',
        'copied_for_plate_set_id', 'pricing_request_id', 'pricing_request_route_id', 'closed_at');

-- An extended, copied or reused sheet carries exactly the breaks and costs of its source. An extension is of the same
-- SKU and the same request; a copy is of the parent SKU's sheet in force (T2); a reuse is of the sheet in force of the
-- same SKU and customer of another request with this request's fingerprint, and ends the day it ends; a route change's
-- source is the sheet of the same request and SKU it supersedes. Checked at commit, once the breaks are in. Rewritten
-- whole from V20270420000800's body.
CREATE OR REPLACE FUNCTION ordering.check_sku_cost_sheet_origin() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    source ordering.sku_cost_sheet;
    parent_sku_id UUID;
    source_fingerprint CHAR(64);
    own_fingerprint CHAR(64);
BEGIN
    IF NEW.origin = 'ENTERED' THEN
        RETURN NULL;
    END IF;
    SELECT * INTO source FROM ordering.sku_cost_sheet s WHERE s.id = NEW.source_sheet_id;
    IF NEW.origin = 'ROUTE_CHANGE' THEN
        IF source.pricing_request_id IS DISTINCT FROM NEW.pricing_request_id
           OR source.customer_sku_id <> NEW.customer_sku_id OR source.superseded_by_id IS DISTINCT FROM NEW.id THEN
            RAISE EXCEPTION 'cost sheet %: a route change supersedes the sheet of the same request and SKU, and % is not',
                NEW.id, source.id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
        END IF;
        RETURN NULL;
    END IF;
    IF EXISTS (SELECT b.min_cartons, b.unit_cost FROM ordering.sku_cost_break b WHERE b.cost_sheet_id = NEW.id
               EXCEPT SELECT b.min_cartons, b.unit_cost FROM ordering.sku_cost_break b WHERE b.cost_sheet_id = source.id)
       OR EXISTS (SELECT b.min_cartons, b.unit_cost FROM ordering.sku_cost_break b WHERE b.cost_sheet_id = source.id
               EXCEPT SELECT b.min_cartons, b.unit_cost FROM ordering.sku_cost_break b WHERE b.cost_sheet_id = NEW.id) THEN
        RAISE EXCEPTION 'cost sheet % (%): its breaks and costs are not those of its source %', NEW.id, NEW.origin,
            source.id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
    END IF;
    IF NEW.origin = 'EXTENDED' THEN
        IF source.customer_sku_id <> NEW.customer_sku_id
           OR source.pricing_request_id IS DISTINCT FROM NEW.pricing_request_id THEN
            RAISE EXCEPTION 'cost sheet %: an extension extends a sheet of the same SKU and request', NEW.id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
        END IF;
        RETURN NULL;
    END IF;
    IF NEW.origin = 'REUSED' THEN
        SELECT r.fingerprint INTO source_fingerprint FROM ordering.pricing_request r WHERE r.id = source.pricing_request_id;
        SELECT r.fingerprint INTO own_fingerprint FROM ordering.pricing_request r WHERE r.id = NEW.pricing_request_id;
        IF source.pricing_request_id IS NULL OR source.pricing_request_id = NEW.pricing_request_id
           OR source.customer_sku_id <> NEW.customer_sku_id OR source.customer_id <> NEW.customer_id
           OR source_fingerprint IS NULL OR source_fingerprint IS DISTINCT FROM own_fingerprint THEN
            RAISE EXCEPTION 'cost sheet %: a reuse takes the sheet of the same SKU of another request with the same '
                'fingerprint, and % is not', NEW.id, source.id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
        END IF;
        IF NOT ordering.cost_sheet_valid(source.id, (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date) THEN
            RAISE EXCEPTION 'cost sheet %: a reuse is of a sheet in force, and % is not', NEW.id, source.id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
        END IF;
        IF NEW.valid_until <> source.valid_until THEN
            RAISE EXCEPTION 'cost sheet %: a reuse ends the day its source ends (%)', NEW.id, source.valid_until
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
        END IF;
        RETURN NULL;
    END IF;
    -- COPIED_FROM_PARENT
    SELECT p.id INTO parent_sku_id
      FROM product.customer_skus c
      JOIN design.design_snapshot s ON s.id = c.design_snapshot_id
      JOIN design.design_draft d ON d.id = s.draft_id
      JOIN product.customer_skus p ON p.design_snapshot_id = d.parent_snapshot_id
     WHERE c.id = NEW.customer_sku_id;
    IF parent_sku_id IS NULL OR source.customer_sku_id <> parent_sku_id THEN
        RAISE EXCEPTION 'cost sheet %: a copy is of the sheet of the SKU its design revises', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
    END IF;
    IF NOT ordering.cost_sheet_valid(source.id, (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date) THEN
        RAISE EXCEPTION 'cost sheet %: a copy is of a sheet in force, and % is not', NEW.id, source.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
    END IF;
    IF NEW.valid_until <> source.valid_until THEN
        RAISE EXCEPTION 'cost sheet %: a copy ends the day its source ends (%)', NEW.id, source.valid_until
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
    END IF;
    IF EXISTS (SELECT 1 FROM ordering.sku_margin_override o WHERE o.cost_sheet_id = NEW.id) THEN
        RAISE EXCEPTION 'cost sheet %: a copy comes with no band of its own', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
    END IF;
    -- The reason a copy is allowed: the revision reuses its parent's plates, so the two SKUs print with one set.
    IF (SELECT count(DISTINCT p.customer_sku_id) FROM ordering.plate_set_sku p
         WHERE p.plate_set_id = NEW.copied_for_plate_set_id
           AND p.customer_sku_id IN (NEW.customer_sku_id, parent_sku_id)) <> 2 THEN
        RAISE EXCEPTION 'cost sheet %: a copy is for a plate set the SKU shares with its parent, and % is not',
            NEW.id, NEW.copied_for_plate_set_id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
    END IF;
    RETURN NULL;
END
$$;

-- A sheet is superseded by another sheet of the same SKU and the same request (or of none, for the SKU-level sheets).
CREATE OR REPLACE FUNCTION ordering.check_sku_cost_sheet_superseded() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NEW.superseded_by_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM ordering.sku_cost_sheet s
             WHERE s.id = NEW.superseded_by_id AND s.customer_sku_id = NEW.customer_sku_id) THEN
        RAISE EXCEPTION 'cost sheet %: superseded by %, which is not a sheet of the same SKU', NEW.id,
            NEW.superseded_by_id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_superseded';
    END IF;
    IF NEW.superseded_by_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM ordering.sku_cost_sheet s
             WHERE s.id = NEW.superseded_by_id AND s.pricing_request_id IS NOT DISTINCT FROM NEW.pricing_request_id) THEN
        RAISE EXCEPTION 'cost sheet %: superseded by %, a sheet of another pricing request', NEW.id,
            NEW.superseded_by_id USING ERRCODE = 'check_violation',
            CONSTRAINT = 'tg_sku_cost_sheet_superseded_same_request';
    END IF;
    RETURN NULL;
END
$$;

-- A request's sheet, at commit: its SKU is a line of the request, its route the request's current route, the request
-- COSTED or QUOTED; exactly one break, at 1 carton; an ENTERED or REUSED sheet is the first of its SKU in the request
-- (a later cost is a ROUTE_CHANGE or an EXTENDED sheet).
CREATE FUNCTION ordering.check_sku_cost_sheet_of_request() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    request ordering.pricing_request%ROWTYPE;
BEGIN
    SELECT * INTO request FROM ordering.pricing_request r WHERE r.id = NEW.pricing_request_id;
    IF NOT EXISTS (SELECT 1 FROM ordering.pricing_request_line l
                    WHERE l.pricing_request_id = NEW.pricing_request_id AND l.customer_sku_id = NEW.customer_sku_id) THEN
        RAISE EXCEPTION 'cost sheet %: SKU % is not a line of pricing request %', NEW.id, NEW.sku,
            request.request_number USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_request_line';
    END IF;
    IF request.current_route_id IS DISTINCT FROM NEW.pricing_request_route_id THEN
        RAISE EXCEPTION 'cost sheet %: costed on route %, not on the current route % of pricing request %', NEW.id,
            NEW.pricing_request_route_id, request.current_route_id, request.request_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_request_line';
    END IF;
    IF request.status NOT IN ('COSTED', 'QUOTED') THEN
        RAISE EXCEPTION 'cost sheet %: pricing request % is %, its costs are written as it is costed', NEW.id,
            request.request_number, request.status
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_request_line';
    END IF;
    IF NEW.origin IN ('ENTERED', 'REUSED') AND EXISTS (
            SELECT 1 FROM ordering.sku_cost_sheet s
             WHERE s.pricing_request_id = NEW.pricing_request_id AND s.customer_sku_id = NEW.customer_sku_id
               AND s.id <> NEW.id) THEN
        RAISE EXCEPTION 'cost sheet %: pricing request % already has a cost of SKU %; a new one is a route change',
            NEW.id, request.request_number, NEW.sku
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_request_line';
    END IF;
    IF (SELECT count(*) FILTER (WHERE b.min_cartons = 1) <> 1 OR count(*) <> 1
          FROM ordering.sku_cost_break b WHERE b.cost_sheet_id = NEW.id) THEN
        RAISE EXCEPTION 'cost sheet %: a pricing request''s sheet has exactly one break, at 1 carton', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_break_request_single';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_sku_cost_sheet_request_line AFTER INSERT ON ordering.sku_cost_sheet
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.pricing_request_id IS NOT NULL)
    EXECUTE FUNCTION ordering.check_sku_cost_sheet_of_request();

COMMENT ON FUNCTION ordering.check_sku_cost_sheet_of_request() IS 'Quote rework 18/12 (D3): a pricing request''s cost sheet names a line''s SKU, the request''s current route, a request COSTED or QUOTED at commit, and has one break at 1 carton; ENTERED / REUSED only as the first cost of the SKU in the request. CostSheet.enterForRequest / reusedFor / routeChanged state it in Java.';

-- The history: a reuse is nobody's, a route change is the Accountant's who costed it.
ALTER TABLE ordering.sku_cost_sheet_change
    DROP CONSTRAINT ck_sku_cost_sheet_change_action,
    ADD CONSTRAINT ck_sku_cost_sheet_change_action CHECK (action IN ('ENTERED', 'EXTENDED', 'COPIED_FROM_PARENT',
        'SUPERSEDED', 'REUSED', 'ROUTE_CHANGE')),
    DROP CONSTRAINT ck_sku_cost_sheet_change_by,
    ADD CONSTRAINT ck_sku_cost_sheet_change_by CHECK (changed_by IS NOT NULL
        OR action IN ('COPIED_FROM_PARENT', 'REUSED'));
