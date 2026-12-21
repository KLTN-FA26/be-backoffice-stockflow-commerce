-- =============================================================================
-- Pricing requests: a quote drawn from a costed request (quote rework 2026-12-18; THIET-KE-BE §1.1, §2 L0; owner
-- decisions QUYET-DINH 18/12, and 20/12: the coordinator confirms the schedule can be met, no route is locked).
-- Module: order.
--
-- Sales confirm what the customer asked for - lines in cartons, the delivery batches and each line's cartons in each,
-- the delivery address - and that is the request: creating it is confirming it (D1), and its parameters never change
-- again (tg_pricing_request_frozen); a change is a new revision (same number, revision_no + 1) that supersedes the one
-- before, and at most one revision of a root is live (uk_pricing_request_live_revision).
--
--   AWAITING_ROUTE  the Production Coordinator confirms the delivery schedule can be met (feasibility_confirmed_*, an
--                   optional note) or returns it to Sales; nothing is chosen, marked or locked about which producer or
--                   warehouse will serve it (owner 20/12: who is free is a fact of the moment, and the price must not
--                   depend on it). The status keeps its name;
--   AWAITING_COST   the Accountant enters one base unit cost per line, freight included, tied to no producer and no
--                   warehouse (the sheets of the next migrations);
--   COSTED          Sales may draw the quote; QUOTED once drawn (back to COSTED if that quote is cancelled unsent);
--   RETURNED        sent back to Sales from either step, with a reason; CANCELLED / SUPERSEDED are terminal.
--
-- The edges are the rows of pricing_request_status_transition, the ones PricingRequest states in Java
-- (tg_pricing_request_transition refuses any other change of status).
--
-- The delivery address is a snapshot, the same columns ordering.quote keeps (VC-7, VC-8): it is what the quote and
-- the order carry on; the book entry may go afterwards (delivery_address_id ON DELETE SET NULL, not frozen for that
-- reason). Unlike a quote's, the ward name and the province are required: the order's address snapshot needs them.
--
-- Every line can be printed: when the coordinator confirms, each line's method (frozen on the SKU's approved design
-- snapshot) is printed by at least one ACTIVE producer (tg_pricing_request_producible). Which one prints it is chosen
-- only once the order is confirmed, on its production orders.
-- =============================================================================

CREATE SEQUENCE ordering.pricing_request_number_seq;

COMMENT ON SEQUENCE ordering.pricing_request_number_seq IS 'Draws the running part of a pricing request''s number: YCG-<yyyymmdd, Vietnam day>-<4 digits>. Gaps are the accepted price of a rolled-back creation.';

-- 1. The request --------------------------------------------------------------------------------------------------------

CREATE TABLE ordering.pricing_request (
    id                         UUID          NOT NULL,
    request_number             VARCHAR(32)   NOT NULL,
    revision_no                SMALLINT      NOT NULL,
    root_id                    UUID          NOT NULL,
    revision_of_id             UUID,
    customer_id                UUID          NOT NULL,
    project_id                 UUID,
    source                     VARCHAR(16)   NOT NULL,
    source_quote_request_id    UUID,
    requoted_from_quote_id     UUID,
    requoted_from_order_id     UUID,
    amends_order_id            UUID,
    status                     VARCHAR(16)   NOT NULL,
    batch_count                SMALLINT      NOT NULL,
    requested_delivery_date    DATE,
    delivery_dates             DATE[]        NOT NULL DEFAULT '{}',
    delivery_address_id        UUID,
    delivery_recipient_name    VARCHAR(200)  NOT NULL,
    delivery_phone             VARCHAR(32)   NOT NULL,
    delivery_line1             VARCHAR(255)  NOT NULL,
    delivery_line2             VARCHAR(255),
    delivery_ward_code         VARCHAR(20)   NOT NULL,
    delivery_ward_name         VARCHAR(120)  NOT NULL,
    delivery_province_code     VARCHAR(20)   NOT NULL,
    delivery_province_name     VARCHAR(120)  NOT NULL,
    delivery_country_code      VARCHAR(2)    NOT NULL,
    delivery_postal_code       VARCHAR(20),
    delivery_latitude          NUMERIC(9,6),
    delivery_longitude         NUMERIC(9,6),
    delivery_geo_source        VARCHAR(16),
    sales_note                 VARCHAR(1000),
    confirmed_by               UUID          NOT NULL,
    confirmed_at               TIMESTAMPTZ   NOT NULL,
    feasibility_confirmed_at   TIMESTAMPTZ,
    feasibility_confirmed_by   UUID,
    feasibility_note           VARCHAR(1000),
    fingerprint                CHAR(64),
    route_due_at               TIMESTAMPTZ   NOT NULL,
    route_reminded_at          TIMESTAMPTZ,
    route_overdue_notified_at  TIMESTAMPTZ,
    cost_due_at                TIMESTAMPTZ,
    cost_reminded_at           TIMESTAMPTZ,
    cost_overdue_notified_at   TIMESTAMPTZ,
    costed_at                  TIMESTAMPTZ,
    costed_by                  UUID,
    costs_reused_from_id       UUID,
    quoted_at                  TIMESTAMPTZ,
    returned_at                TIMESTAMPTZ,
    returned_by                UUID,
    returned_from              VARCHAR(16),
    return_reason              VARCHAR(500),
    cancelled_at               TIMESTAMPTZ,
    cancelled_by               UUID,
    cancel_reason              VARCHAR(500),
    superseded_at              TIMESTAMPTZ,
    superseded_by_id           UUID,
    version                    BIGINT        NOT NULL DEFAULT 0,
    created_at                 TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    created_by                 VARCHAR(100),
    last_modified_at           TIMESTAMPTZ,
    last_modified_by           VARCHAR(100),
    CONSTRAINT pk_pricing_request PRIMARY KEY (id),
    CONSTRAINT ck_pricing_request_status CHECK (status IN ('AWAITING_ROUTE', 'AWAITING_COST', 'COSTED', 'QUOTED',
        'RETURNED', 'CANCELLED', 'SUPERSEDED')),
    CONSTRAINT ck_pricing_request_number CHECK (request_number ~ '^YCG-[0-9]{8}-[0-9]{4,}$'),
    -- What each source names: a customer's design request (asked, or merged in), a quote or an order drawn up again
    -- (exactly one), an order amended; nothing for a reorder.
    CONSTRAINT ck_pricing_request_source CHECK (
        (source IN ('QUOTE_REQUEST', 'MERGE') AND source_quote_request_id IS NOT NULL
            AND requoted_from_quote_id IS NULL AND requoted_from_order_id IS NULL AND amends_order_id IS NULL)
        OR (source = 'REQUOTE' AND source_quote_request_id IS NULL AND amends_order_id IS NULL
            AND (requoted_from_quote_id IS NULL) <> (requoted_from_order_id IS NULL))
        OR (source = 'SUPPLEMENT' AND amends_order_id IS NOT NULL AND source_quote_request_id IS NULL
            AND requoted_from_quote_id IS NULL AND requoted_from_order_id IS NULL)
        OR (source = 'REORDER' AND source_quote_request_id IS NULL AND requoted_from_quote_id IS NULL
            AND requoted_from_order_id IS NULL AND amends_order_id IS NULL)),
    CONSTRAINT ck_pricing_request_revision CHECK (revision_no >= 1
        AND (revision_no = 1) = (revision_of_id IS NULL) AND (revision_no = 1) = (root_id = id)
        AND (revision_of_id IS NULL OR revision_of_id <> id)),
    CONSTRAINT ck_pricing_request_batches CHECK (batch_count BETWEEN 1 AND 20),
    CONSTRAINT ck_pricing_request_dates CHECK (cardinality(delivery_dates) <= batch_count
        AND array_ndims(delivery_dates) IS NOT DISTINCT FROM
            (CASE WHEN cardinality(delivery_dates) = 0 THEN NULL ELSE 1 END)
        AND ordering.dates_ascending(delivery_dates)
        AND (cardinality(delivery_dates) = 0
             OR delivery_dates[array_lower(delivery_dates, 1)] IS NOT DISTINCT FROM requested_delivery_date)),
    CONSTRAINT ck_pricing_request_address CHECK (btrim(delivery_recipient_name) <> '' AND btrim(delivery_phone) <> ''
        AND btrim(delivery_line1) <> '' AND btrim(delivery_ward_code) <> '' AND btrim(delivery_ward_name) <> ''
        AND btrim(delivery_province_code) <> '' AND btrim(delivery_province_name) <> ''
        AND (delivery_line2 IS NULL OR btrim(delivery_line2) <> '')),
    CONSTRAINT ck_pricing_request_geo CHECK (
        (delivery_latitude IS NULL AND delivery_longitude IS NULL AND delivery_geo_source IS NULL)
        OR (delivery_latitude IS NOT NULL AND delivery_longitude IS NOT NULL
            AND delivery_geo_source IS NOT NULL AND delivery_geo_source IN ('GOONG', 'PIN')
            AND delivery_latitude BETWEEN 6 AND 24 AND delivery_longitude BETWEEN 102 AND 118)),
    CONSTRAINT ck_pricing_request_note CHECK (sales_note IS NULL OR btrim(sales_note) <> ''),
    CONSTRAINT ck_pricing_request_feasibility CHECK (
        (status <> 'AWAITING_ROUTE' OR feasibility_confirmed_at IS NULL)
        AND (status NOT IN ('AWAITING_COST', 'COSTED', 'QUOTED')
             OR (feasibility_confirmed_at IS NOT NULL AND cost_due_at IS NOT NULL))
        AND ((feasibility_confirmed_at IS NULL) = (feasibility_confirmed_by IS NULL))
        AND ((feasibility_confirmed_at IS NULL) = (fingerprint IS NULL))
        AND (feasibility_note IS NULL OR (feasibility_confirmed_at IS NOT NULL AND btrim(feasibility_note) <> ''))
        AND (fingerprint IS NULL OR fingerprint ~ '^[0-9a-f]{64}$')),
    CONSTRAINT ck_pricing_request_costed CHECK (
        (status NOT IN ('COSTED', 'QUOTED') OR costed_at IS NOT NULL)
        AND (costs_reused_from_id IS NULL OR costs_reused_from_id <> id)
        AND (costed_at IS NOT NULL OR (costed_by IS NULL AND costs_reused_from_id IS NULL))
        AND (costed_at IS NULL OR (costed_by IS NULL) = (costs_reused_from_id IS NOT NULL))),
    CONSTRAINT ck_pricing_request_quoted CHECK (status <> 'QUOTED' OR quoted_at IS NOT NULL),
    -- A request leaves RETURNED only for CANCELLED or SUPERSEDED, which keep what it was returned with.
    CONSTRAINT ck_pricing_request_returned CHECK (
        (status <> 'RETURNED' OR returned_at IS NOT NULL)
        AND (returned_at IS NULL OR status IN ('RETURNED', 'CANCELLED', 'SUPERSEDED'))
        AND (returned_at IS NULL) = (returned_by IS NULL)
        AND (returned_at IS NULL) = (returned_from IS NULL)
        AND (returned_at IS NULL) = (return_reason IS NULL)
        AND (returned_from IS NULL OR returned_from IN ('ROUTING', 'COSTING'))
        AND (return_reason IS NULL OR btrim(return_reason) <> '')),
    CONSTRAINT ck_pricing_request_cancelled CHECK ((status = 'CANCELLED') = (cancelled_at IS NOT NULL)
        AND (cancelled_at IS NULL) = (cancelled_by IS NULL)
        AND (cancelled_at IS NULL) = (cancel_reason IS NULL)
        AND (cancel_reason IS NULL OR btrim(cancel_reason) <> '')),
    CONSTRAINT ck_pricing_request_superseded CHECK ((status = 'SUPERSEDED') = (superseded_at IS NOT NULL)
        AND (superseded_at IS NULL) = (superseded_by_id IS NULL)
        AND (superseded_by_id IS NULL OR superseded_by_id <> id)),
    CONSTRAINT uk_pricing_request_number UNIQUE (request_number, revision_no),
    -- One live revision per root, so one live request per design request. Deferred: a revision is inserted before the
    -- one it revises is superseded, in whichever order the persistence layer flushes them.
    CONSTRAINT uk_pricing_request_live_revision EXCLUDE USING btree (root_id WITH =)
        WHERE (status NOT IN ('CANCELLED', 'SUPERSEDED')) DEFERRABLE INITIALLY DEFERRED,
    -- A customer's design request is confirmed once; a revision supersedes the one before first (deferred, likewise).
    CONSTRAINT uk_pricing_request_live_source EXCLUDE USING btree (source_quote_request_id WITH =)
        WHERE (source = 'QUOTE_REQUEST' AND status NOT IN ('CANCELLED', 'SUPERSEDED')) DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT fk_pricing_request_root FOREIGN KEY (root_id) REFERENCES ordering.pricing_request (id)
        DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT fk_pricing_request_revision_of FOREIGN KEY (revision_of_id) REFERENCES ordering.pricing_request (id),
    CONSTRAINT fk_pricing_request_customer FOREIGN KEY (customer_id) REFERENCES customer.customer (id),
    CONSTRAINT fk_pricing_request_project FOREIGN KEY (project_id) REFERENCES design.design_project (id),
    CONSTRAINT fk_pricing_request_source_quote_request FOREIGN KEY (source_quote_request_id)
        REFERENCES design.design_project_quote_request (id),
    CONSTRAINT fk_pricing_request_requoted_quote FOREIGN KEY (requoted_from_quote_id) REFERENCES ordering.quote (id),
    CONSTRAINT fk_pricing_request_requoted_order FOREIGN KEY (requoted_from_order_id)
        REFERENCES ordering.customer_order (id),
    CONSTRAINT fk_pricing_request_amends_order FOREIGN KEY (amends_order_id) REFERENCES ordering.customer_order (id),
    CONSTRAINT fk_pricing_request_delivery_address FOREIGN KEY (delivery_address_id) REFERENCES customer.address (id)
        ON DELETE SET NULL,
    CONSTRAINT fk_pricing_request_confirmed_by FOREIGN KEY (confirmed_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_pricing_request_feasibility_by FOREIGN KEY (feasibility_confirmed_by)
        REFERENCES identity.app_user (id),
    CONSTRAINT fk_pricing_request_costed_by FOREIGN KEY (costed_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_pricing_request_costs_reused_from FOREIGN KEY (costs_reused_from_id)
        REFERENCES ordering.pricing_request (id),
    CONSTRAINT fk_pricing_request_returned_by FOREIGN KEY (returned_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_pricing_request_cancelled_by FOREIGN KEY (cancelled_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_pricing_request_superseded_by FOREIGN KEY (superseded_by_id) REFERENCES ordering.pricing_request (id)
        DEFERRABLE INITIALLY DEFERRED
);
CREATE INDEX ix_pricing_request_route_due ON ordering.pricing_request (route_due_at)
    WHERE status = 'AWAITING_ROUTE';
CREATE INDEX ix_pricing_request_cost_due ON ordering.pricing_request (cost_due_at)
    WHERE status = 'AWAITING_COST';
CREATE INDEX ix_pricing_request_customer ON ordering.pricing_request (customer_id, confirmed_at DESC);
CREATE INDEX ix_pricing_request_source_quote_request ON ordering.pricing_request (source_quote_request_id)
    WHERE source_quote_request_id IS NOT NULL;
CREATE INDEX ix_pricing_request_root ON ordering.pricing_request (root_id);
CREATE INDEX ix_pricing_request_fingerprint ON ordering.pricing_request (fingerprint) WHERE fingerprint IS NOT NULL;
CREATE INDEX ix_pricing_request_amends_order ON ordering.pricing_request (amends_order_id)
    WHERE amends_order_id IS NOT NULL;
CREATE INDEX ix_pricing_request_status ON ordering.pricing_request (status, confirmed_at DESC);

COMMENT ON TABLE ordering.pricing_request IS 'Quote rework 18/12 (THIET-KE-BE §1.1): what Sales confirmed a customer asked to be priced - lines in cartons, delivery batches, the delivery address - frozen at creation; confirmed feasible by the Production Coordinator (20/12: no producer, no warehouse), costed by the Accountant (one base unit cost per line, freight included), then drawn into a quote. A change is a new revision superseding it.';
COMMENT ON COLUMN ordering.pricing_request.request_number IS 'YCG-<yyyymmdd>-<nnnn>, drawn from pricing_request_number_seq; shared by every revision of a root (uk_pricing_request_number is the number with revision_no).';
COMMENT ON COLUMN ordering.pricing_request.root_id IS 'The first revision; equal to id for it. Every revision of a root has its number and customer (tg_pricing_request_revision_same_root).';
COMMENT ON COLUMN ordering.pricing_request.source IS 'QUOTE_REQUEST (a customer''s design request, closed "answered" in the same transaction), REORDER, REQUOTE (a quote or an order drawn up again), MERGE (a revision absorbing another design request), SUPPLEMENT (an amendable order''s added lines).';
COMMENT ON COLUMN ordering.pricing_request.delivery_address_id IS 'The customer''s SHIPPING address the snapshot was taken from; NULL once the book entry was deleted (the snapshot stays).';
COMMENT ON COLUMN ordering.pricing_request.fingerprint IS 'sha-256 (hex) of the frozen parameters - lines, cartons, batches, delivery address (PricingFingerprint) - written when the coordinator confirms: two requests of one customer with the same fingerprint cost the same, so the later reuses the earlier''s sheets (D13).';
COMMENT ON COLUMN ordering.pricing_request.feasibility_confirmed_at IS 'Owner 20/12: when the Production Coordinator confirmed the delivery schedule can be met (AWAITING_ROUTE -> AWAITING_COST); no producer or warehouse is recorded.';
COMMENT ON COLUMN ordering.pricing_request.feasibility_note IS 'The coordinator''s note with the confirmation, optional.';
COMMENT ON COLUMN ordering.pricing_request.route_due_at IS 'When the coordinator''s step (the feasibility confirmation; name kept) is due: confirmed_at + pricing_policy.route_due_hours working hours.';
COMMENT ON COLUMN ordering.pricing_request.cost_due_at IS 'When the costing step is due: the feasibility confirmation + pricing_policy.cost_request_due_hours working hours; set on entering AWAITING_COST.';
COMMENT ON COLUMN ordering.pricing_request.costed_by IS 'Who entered the costs; NULL exactly when they were reused from costs_reused_from_id.';

-- 2. Its lines ---------------------------------------------------------------------------------------------------------

-- ordering.int_array_sum (V20270204000210) sums a line's cartons per batch: a CHECK takes no subquery.

CREATE TABLE ordering.pricing_request_line (
    id                    UUID         NOT NULL,
    pricing_request_id    UUID         NOT NULL,
    line_no               SMALLINT     NOT NULL,
    customer_sku_id       UUID         NOT NULL,
    sku                   VARCHAR(64)  NOT NULL,
    design_snapshot_id    UUID         NOT NULL,
    design_id             UUID,
    uom_conversion_id     UUID         NOT NULL,
    units_per_carton      INTEGER      NOT NULL,
    cartons               INTEGER      NOT NULL,
    batch_cartons         INTEGER[]    NOT NULL,
    amends_order_line_id  UUID,
    CONSTRAINT pk_pricing_request_line PRIMARY KEY (id),
    CONSTRAINT uk_pricing_request_line_no UNIQUE (pricing_request_id, line_no),
    CONSTRAINT uk_pricing_request_line_sku UNIQUE (pricing_request_id, sku),
    CONSTRAINT ck_pricing_request_line_no CHECK (line_no >= 1),
    CONSTRAINT ck_pricing_request_line_units CHECK (units_per_carton >= 2),
    CONSTRAINT ck_pricing_request_line_cartons CHECK (cartons BETWEEN 1 AND 1000000),
    CONSTRAINT ck_pricing_request_line_batches CHECK (array_ndims(batch_cartons) = 1
        AND cardinality(batch_cartons) BETWEEN 1 AND 20
        AND array_position(batch_cartons, NULL) IS NULL AND 0 <= ALL (batch_cartons)
        AND ordering.int_array_sum(batch_cartons) = cartons),
    CONSTRAINT fk_pricing_request_line_request FOREIGN KEY (pricing_request_id)
        REFERENCES ordering.pricing_request (id) ON DELETE CASCADE,
    CONSTRAINT fk_pricing_request_line_customer_sku FOREIGN KEY (customer_sku_id) REFERENCES product.customer_skus (id),
    CONSTRAINT fk_pricing_request_line_sku FOREIGN KEY (sku) REFERENCES product.customer_skus (sku),
    CONSTRAINT fk_pricing_request_line_snapshot FOREIGN KEY (design_snapshot_id) REFERENCES design.design_snapshot (id),
    CONSTRAINT fk_pricing_request_line_design FOREIGN KEY (design_id) REFERENCES design.design_draft (id),
    CONSTRAINT fk_pricing_request_line_unit FOREIGN KEY (uom_conversion_id) REFERENCES inventory.uom_conversions (id),
    CONSTRAINT fk_pricing_request_line_amends FOREIGN KEY (amends_order_line_id) REFERENCES ordering.order_line (id)
);
CREATE INDEX ix_pricing_request_line_customer_sku ON ordering.pricing_request_line (customer_sku_id);
CREATE INDEX ix_pricing_request_line_amends ON ordering.pricing_request_line (amends_order_line_id)
    WHERE amends_order_line_id IS NOT NULL;

COMMENT ON TABLE ordering.pricing_request_line IS 'One customer SKU of a pricing request: its cartons and their split over the request''s delivery batches, frozen with the request (written in its inserting transaction, never changed).';
COMMENT ON COLUMN ordering.pricing_request_line.design_snapshot_id IS 'The SKU''s approved design snapshot: the print method an ACTIVE producer must print for the request to be confirmed feasible (tg_pricing_request_producible).';
COMMENT ON COLUMN ordering.pricing_request_line.design_id IS 'The design the customer asked a price for (QUOTE_REQUEST, MERGE); NULL for the other sources.';
COMMENT ON COLUMN ordering.pricing_request_line.batch_cartons IS 'The line''s cartons in each delivery batch, one figure per batch (as many as the request''s batch_count), none negative, adding up to cartons.';
COMMENT ON COLUMN ordering.pricing_request_line.amends_order_line_id IS 'SUPPLEMENT: the base order''s line this line changes; NULL for a line it adds.';

-- The line's SKU, code, owner, design and carton agree, and the SKU is one the request's customer may still have
-- priced; a supplement's line changes a line of the order it amends, of the same SKU.
CREATE FUNCTION ordering.check_request_line_sku() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    sku_row  product.customer_skus%ROWTYPE;
    request  ordering.pricing_request%ROWTYPE;
    unit     inventory.uom_conversions%ROWTYPE;
BEGIN
    SELECT * INTO request FROM ordering.pricing_request r WHERE r.id = NEW.pricing_request_id;
    IF NOT FOUND THEN
        RETURN NEW; -- fk_pricing_request_line_request reports it
    END IF;
    SELECT * INTO sku_row FROM product.customer_skus s WHERE s.id = NEW.customer_sku_id;
    IF NOT FOUND OR sku_row.sku <> NEW.sku OR sku_row.customer_id <> request.customer_id THEN
        RAISE EXCEPTION 'pricing request %: SKU % is not the customer SKU % of customer %', request.request_number,
            NEW.sku, NEW.customer_sku_id, request.customer_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_line_sku_matches';
    END IF;
    IF sku_row.status <> 'ACTIVE' THEN
        RAISE EXCEPTION 'pricing request %: SKU % is %, it is priced no more', request.request_number, NEW.sku,
            sku_row.status USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_line_sku_matches';
    END IF;
    IF NEW.design_snapshot_id <> sku_row.design_snapshot_id THEN
        RAISE EXCEPTION 'pricing request %: SKU % is printed to snapshot %, not %', request.request_number, NEW.sku,
            sku_row.design_snapshot_id, NEW.design_snapshot_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_line_sku_matches';
    END IF;
    SELECT * INTO unit FROM inventory.uom_conversions u WHERE u.id = NEW.uom_conversion_id;
    IF FOUND AND (unit.variant_id IS DISTINCT FROM sku_row.variant_id OR unit.factor <> NEW.units_per_carton) THEN
        RAISE EXCEPTION 'pricing request %: SKU % is packed in its variant''s carton of %, not % of %',
            request.request_number, NEW.sku, unit.factor, NEW.units_per_carton, NEW.uom_conversion_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_line_sku_matches';
    END IF;
    -- A new line takes a carton still in use; a supplement's line changing an order line may keep that line's unit.
    IF FOUND AND NOT unit.active AND NOT EXISTS (
            SELECT 1 FROM ordering.order_line l
             WHERE l.id = NEW.amends_order_line_id AND l.uom_conversion_id = NEW.uom_conversion_id) THEN
        RAISE EXCEPTION 'pricing request %: the carton % of SKU % is retired', request.request_number,
            NEW.uom_conversion_id, NEW.sku
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_line_sku_matches';
    END IF;
    IF NEW.amends_order_line_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM ordering.order_line l
             WHERE l.id = NEW.amends_order_line_id AND l.order_id = request.amends_order_id AND l.sku = NEW.sku) THEN
        RAISE EXCEPTION 'pricing request %: line % changes order line %, which is not a line of SKU % of the order it amends',
            request.request_number, NEW.line_no, NEW.amends_order_line_id, NEW.sku
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_line_sku_matches';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_pricing_request_line_sku_matches BEFORE INSERT ON ordering.pricing_request_line
    FOR EACH ROW EXECUTE FUNCTION ordering.check_request_line_sku();

CREATE TRIGGER tg_pricing_request_line_append_only BEFORE DELETE OR UPDATE ON ordering.pricing_request_line
    FOR EACH ROW EXECUTE FUNCTION platform.append_only('ordering.pricing_request', 'pricing_request_id');

-- A request's lines are written in the transaction that inserts it and never after: its insert names it in the
-- transaction-local stockflow.pricing_requests_born, which a rolled-back savepoint undoes with the insert (as
-- tg_sku_cost_break_born_with_sheet does for a sheet's breaks).
CREATE FUNCTION ordering.note_pricing_request_born() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    PERFORM set_config('stockflow.pricing_requests_born',
        coalesce(nullif(current_setting('stockflow.pricing_requests_born', true), ''), '') || ',' || NEW.id::text,
        true);
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_pricing_request_born AFTER INSERT ON ordering.pricing_request
    FOR EACH ROW EXECUTE FUNCTION ordering.note_pricing_request_born();

CREATE FUNCTION ordering.check_request_line_born_with_request() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF position(',' || NEW.pricing_request_id::text || ','
                IN coalesce(current_setting('stockflow.pricing_requests_born', true), '') || ',') = 0 THEN
        RAISE EXCEPTION 'pricing request %: its lines are written with it, never added later', NEW.pricing_request_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_line_born_with_request';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_pricing_request_line_born_with_request BEFORE INSERT ON ordering.pricing_request_line
    FOR EACH ROW EXECUTE FUNCTION ordering.check_request_line_born_with_request();

-- At commit: at least one line, each split over exactly the request's batches, and no batch empty over all lines
-- (DeliveryBatchSplit rules 1 and 3; rule 2 is ck_pricing_request_line_batches).
CREATE FUNCTION ordering.check_pricing_request_lines() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    lines INTEGER;
    misshaped INTEGER;
    empty_batch INTEGER;
BEGIN
    SELECT count(*), count(*) FILTER (WHERE cardinality(l.batch_cartons) <> NEW.batch_count)
      INTO lines, misshaped
      FROM ordering.pricing_request_line l WHERE l.pricing_request_id = NEW.id;
    IF lines = 0 THEN
        RAISE EXCEPTION 'pricing request %: it has no line', NEW.request_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_lines_shape';
    END IF;
    IF misshaped > 0 THEN
        RAISE EXCEPTION 'pricing request %: % line(s) not split over its % batch(es)', NEW.request_number, misshaped,
            NEW.batch_count USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_lines_shape';
    END IF;
    SELECT k INTO empty_batch
      FROM generate_series(1, NEW.batch_count) AS k
     WHERE NOT EXISTS (SELECT 1 FROM ordering.pricing_request_line l
                        WHERE l.pricing_request_id = NEW.id AND l.batch_cartons[k] > 0)
     ORDER BY k LIMIT 1;
    IF empty_batch IS NOT NULL THEN
        RAISE EXCEPTION 'pricing request %: batch % has no carton', NEW.request_number, empty_batch
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_lines_shape';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_pricing_request_lines_shape AFTER INSERT ON ordering.pricing_request
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_pricing_request_lines();

-- 3. Frozen parameters, status edges, revisions --------------------------------------------------------------------------

-- The columns named never change at all, not even from NULL (platform.forbid_update_of lets NULL become a value,
-- which would let a blank optional parameter be filled in after the confirmation).
CREATE FUNCTION ordering.forbid_any_update_of() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    col TEXT;
BEGIN
    FOREACH col IN ARRAY TG_ARGV LOOP
        IF (to_jsonb(OLD) -> col) IS DISTINCT FROM (to_jsonb(NEW) -> col) THEN
            RAISE EXCEPTION '%.%.% never changes (was %)', TG_TABLE_SCHEMA, TG_TABLE_NAME, col, to_jsonb(OLD) ->> col
                USING ERRCODE = 'check_violation', CONSTRAINT = TG_NAME;
        END IF;
    END LOOP;
    RETURN NEW;
END
$$;

COMMENT ON FUNCTION ordering.forbid_any_update_of() IS 'BEFORE UPDATE trigger: the columns named as trigger arguments never change, NULL included.';

CREATE TRIGGER tg_pricing_request_frozen BEFORE UPDATE ON ordering.pricing_request
    FOR EACH ROW EXECUTE FUNCTION ordering.forbid_any_update_of('request_number', 'revision_no', 'root_id',
        'revision_of_id', 'customer_id', 'project_id', 'source', 'source_quote_request_id', 'requoted_from_quote_id',
        'requoted_from_order_id', 'amends_order_id', 'batch_count', 'requested_delivery_date', 'delivery_dates',
        'delivery_recipient_name', 'delivery_phone', 'delivery_line1', 'delivery_line2', 'delivery_ward_code',
        'delivery_ward_name', 'delivery_province_code', 'delivery_province_name', 'delivery_country_code',
        'delivery_postal_code', 'delivery_latitude', 'delivery_longitude', 'delivery_geo_source', 'sales_note',
        'confirmed_by', 'confirmed_at', 'route_due_at');

-- What happens to a request is written once: these go from NULL to a value and stay.
CREATE TRIGGER tg_pricing_request_written_once BEFORE UPDATE ON ordering.pricing_request
    FOR EACH ROW EXECUTE FUNCTION platform.forbid_update_of('costs_reused_from_id', 'returned_at', 'returned_by',
        'returned_from', 'return_reason', 'cancelled_at', 'cancelled_by', 'cancel_reason', 'superseded_at',
        'superseded_by_id', 'route_reminded_at', 'route_overdue_notified_at', 'feasibility_confirmed_at',
        'feasibility_confirmed_by', 'feasibility_note', 'fingerprint');

-- The coordinator's note is written with the confirmation or never: once confirmed, a NULL note stays NULL.
CREATE TRIGGER tg_pricing_request_feasibility_note BEFORE UPDATE OF feasibility_note ON ordering.pricing_request
    FOR EACH ROW WHEN (OLD.feasibility_confirmed_at IS NOT NULL)
    EXECUTE FUNCTION ordering.forbid_any_update_of('feasibility_note');

CREATE TABLE ordering.pricing_request_status_transition (
    from_status VARCHAR(16) NOT NULL,
    to_status   VARCHAR(16) NOT NULL,
    CONSTRAINT pk_pricing_request_status_transition PRIMARY KEY (from_status, to_status),
    CONSTRAINT ck_pricing_request_status_transition_change CHECK (from_status <> to_status)
);
INSERT INTO ordering.pricing_request_status_transition (from_status, to_status)
VALUES ('AWAITING_ROUTE', 'AWAITING_COST'),
       ('AWAITING_ROUTE', 'RETURNED'),
       ('AWAITING_ROUTE', 'CANCELLED'),
       ('AWAITING_ROUTE', 'SUPERSEDED'),
       ('AWAITING_COST', 'COSTED'),
       ('AWAITING_COST', 'RETURNED'),
       ('AWAITING_COST', 'CANCELLED'),
       ('AWAITING_COST', 'SUPERSEDED'),
       ('COSTED', 'QUOTED'),
       ('COSTED', 'CANCELLED'),
       ('COSTED', 'SUPERSEDED'),
       ('QUOTED', 'COSTED'),
       ('QUOTED', 'SUPERSEDED'),
       ('RETURNED', 'CANCELLED'),
       ('RETURNED', 'SUPERSEDED');
-- The reuse of costs (D13) moves a request AWAITING_ROUTE -> AWAITING_COST -> COSTED in one transaction (the
-- coordinator's confirmation), written as one update: the composed edge is allowed for that path only
-- (costs_reused_from_id set).
INSERT INTO ordering.pricing_request_status_transition (from_status, to_status) VALUES ('AWAITING_ROUTE', 'COSTED');

COMMENT ON TABLE ordering.pricing_request_status_transition IS 'The edges of PricingRequest (THIET-KE-BE §1.1); tg_pricing_request_transition refuses any other change of status. AWAITING_ROUTE -> COSTED only for costs reused at the feasibility confirmation (D13).';

CREATE FUNCTION ordering.enforce_pricing_request_transition() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'AWAITING_ROUTE' THEN
            RAISE EXCEPTION 'pricing request %: it is born AWAITING_ROUTE, not %', NEW.request_number, NEW.status
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_transition';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.status = OLD.status THEN
        RETURN NEW;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM ordering.pricing_request_status_transition t
                    WHERE t.from_status = OLD.status AND t.to_status = NEW.status) THEN
        RAISE EXCEPTION 'pricing request % cannot move from % to %', OLD.request_number, OLD.status, NEW.status
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_transition';
    END IF;
    IF OLD.status = 'AWAITING_ROUTE' AND NEW.status = 'COSTED' AND NEW.costs_reused_from_id IS NULL THEN
        RAISE EXCEPTION 'pricing request %: costed at its feasibility confirmation only with costs reused',
            OLD.request_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_transition';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_pricing_request_transition BEFORE INSERT OR UPDATE OF status ON ordering.pricing_request
    FOR EACH ROW EXECUTE FUNCTION ordering.enforce_pricing_request_transition();

-- A revision has the root, number and customer of the one it revises, the next revision number, and the same source
-- (with the same references) - or MERGE, a revision absorbing another design request into the deal; the one revised
-- is SUPERSEDED by it in the same transaction (at commit).
CREATE FUNCTION ordering.check_pricing_request_revision() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    revised ordering.pricing_request%ROWTYPE;
BEGIN
    SELECT * INTO revised FROM ordering.pricing_request r WHERE r.id = NEW.revision_of_id;
    IF NOT FOUND THEN
        RETURN NULL; -- fk_pricing_request_revision_of reports it
    END IF;
    IF NEW.root_id <> revised.root_id OR NEW.request_number <> revised.request_number
       OR NEW.customer_id <> revised.customer_id OR NEW.revision_no <> revised.revision_no + 1 THEN
        RAISE EXCEPTION 'pricing request % revision %: not the next revision of the same root, number and customer',
            NEW.request_number, NEW.revision_no
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_revision_same_root';
    END IF;
    IF NEW.source <> 'MERGE' AND (NEW.source <> revised.source
            OR NEW.source_quote_request_id IS DISTINCT FROM revised.source_quote_request_id
            OR NEW.requoted_from_quote_id IS DISTINCT FROM revised.requoted_from_quote_id
            OR NEW.requoted_from_order_id IS DISTINCT FROM revised.requoted_from_order_id
            OR NEW.amends_order_id IS DISTINCT FROM revised.amends_order_id) THEN
        RAISE EXCEPTION 'pricing request % revision %: a revision keeps the source of the one it revises, or merges',
            NEW.request_number, NEW.revision_no
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_revision_same_root';
    END IF;
    IF revised.status <> 'SUPERSEDED' OR revised.superseded_by_id IS DISTINCT FROM NEW.id THEN
        RAISE EXCEPTION 'pricing request % revision %: the revision it revises is not superseded by it',
            NEW.request_number, NEW.revision_no
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_revision_same_root';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_pricing_request_revision_same_root AFTER INSERT ON ordering.pricing_request
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.revision_of_id IS NOT NULL)
    EXECUTE FUNCTION ordering.check_pricing_request_revision();

-- A request superseded is superseded by its own next revision.
CREATE FUNCTION ordering.check_pricing_request_superseded_by() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM ordering.pricing_request r
                    WHERE r.id = NEW.superseded_by_id AND r.revision_of_id = NEW.id) THEN
        RAISE EXCEPTION 'pricing request % revision %: superseded by %, which does not revise it', NEW.request_number,
            NEW.revision_no, NEW.superseded_by_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_revision_same_root';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_pricing_request_superseded_by AFTER UPDATE OF superseded_by_id ON ordering.pricing_request
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.superseded_by_id IS NOT NULL)
    EXECUTE FUNCTION ordering.check_pricing_request_superseded_by();

-- 4. Every line can be printed ---------------------------------------------------------------------------------------

-- When the coordinator confirms (AWAITING_ROUTE -> AWAITING_COST, or straight to COSTED with costs reused), each line's
-- print method is printed by at least one ACTIVE producer: one declaring no method prints every method, as
-- ProducerPrintCapability reads it, and a snapshot with no method is printed by any. PricingRequest.confirmFeasibility
-- refuses it first (PRICING_REQUEST_NO_PRODUCER). Nothing is recorded about which producer: that is chosen on the
-- order's production orders.
CREATE FUNCTION ordering.check_pricing_request_producible() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    unprintable RECORD;
BEGIN
    SELECT l.line_no, l.sku, s.print_method_code INTO unprintable
      FROM ordering.pricing_request_line l
      JOIN design.design_snapshot s ON s.id = l.design_snapshot_id
     WHERE l.pricing_request_id = NEW.id
       AND s.print_method_code IS NOT NULL
       AND NOT EXISTS (
            SELECT 1 FROM ordering.producer p
             WHERE p.status = 'ACTIVE'
               AND (NOT EXISTS (SELECT 1 FROM ordering.producer_print_method m WHERE m.producer_id = p.id)
                    OR EXISTS (SELECT 1 FROM ordering.producer_print_method m
                                 JOIN product.print_methods pm ON pm.id = m.print_method_id
                                WHERE m.producer_id = p.id AND pm.code = s.print_method_code)))
     ORDER BY l.line_no
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'pricing request %: no active producer prints method % of line % (SKU %)', NEW.request_number,
            unprintable.print_method_code, unprintable.line_no, unprintable.sku
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_producible';
    END IF;
    RETURN NEW;
END
$$;

COMMENT ON FUNCTION ordering.check_pricing_request_producible() IS 'Owner 20/12: a pricing request is confirmed feasible only while every line''s print method is printed by an ACTIVE producer; PricingRequest.confirmFeasibility states it in Java.';

CREATE TRIGGER tg_pricing_request_producible BEFORE UPDATE OF status ON ordering.pricing_request
    FOR EACH ROW WHEN (OLD.status = 'AWAITING_ROUTE' AND NEW.status IN ('AWAITING_COST', 'COSTED'))
    EXECUTE FUNCTION ordering.check_pricing_request_producible();
