-- =============================================================================
-- The warehouse prints; there is no producer any more (owner decision 2026-12-22, ADR-0023; design
-- docs/superpowers/specs/2026-12-22-warehouse-prints-and-handover-design.md §5, §8). Modules: order (identity: the
-- permissions).
--
-- The Production Coordinator chooses ONE warehouse for an order: it prints what the order lacks and ships it. So who
-- prints is no longer a record of its own - it is the production order's receiving warehouse - and the warehouse says
-- which print methods it can print:
--
--   warehouse_print_profile   a warehouse's standard lead time. Written when the coordinator declares it; a warehouse
--                             with no row has the default lead time and prints nothing.
--   warehouse_print_method    the methods it prints, each with the minimum order quantity and lead time it states.
--
-- The rule changed with the owner: a warehouse prints ONLY what it declares (a producer declaring nothing printed every
-- method). A line whose design was approved before methods existed is printed anywhere, as before.
--
-- Rows: every warehouse there is declares every active method and every one an approved design was frozen on, so no order
-- under way is stopped by the new rule. A plate set is kept by the warehouse of the production order that made or moved
-- it last, else of the last one printed with it, else by the first active warehouse. Two live sets of a SKU that come to
-- stand in one warehouse (one per producer until now) become one: the set of more SKUs is kept - a shared set is not
-- given up for one of its SKUs - then the later made; the other is retired, and a set built on it is built on the one
-- kept. Production orders lose their producer; the slips already drawn keep its name on paper.
--
-- Stated in the database: tg_pricing_request_producible (one ACTIVE warehouse prints every line of a request confirmed
-- feasible) and tg_production_order_printable (a production order is sent only to an ACTIVE warehouse that prints its lines);
-- WarehousePrintCapability states both, and refuses the choice of a warehouse that cannot print an order's lines.
-- =============================================================================

-- 1. What a warehouse prints -----------------------------------------------------------------------------------------------

CREATE TABLE ordering.warehouse_print_profile (
    warehouse_id       UUID         NOT NULL,
    standard_lead_days INTEGER      NOT NULL DEFAULT 14,
    version            BIGINT       NOT NULL DEFAULT 0,
    created_at         TIMESTAMPTZ  NOT NULL,
    created_by         VARCHAR(100),
    last_modified_at   TIMESTAMPTZ,
    last_modified_by   VARCHAR(100),
    CONSTRAINT pk_warehouse_print_profile PRIMARY KEY (warehouse_id),
    CONSTRAINT fk_warehouse_print_profile_warehouse FOREIGN KEY (warehouse_id) REFERENCES warehouse.warehouse (id),
    CONSTRAINT ck_warehouse_print_profile_lead_days CHECK (standard_lead_days BETWEEN 1 AND 365)
);

COMMENT ON TABLE ordering.warehouse_print_profile IS 'How a warehouse prints (owner 2026-12-22): kept by the Production Coordinator. A warehouse with no row has the default lead time and prints no method.';
COMMENT ON COLUMN ordering.warehouse_print_profile.standard_lead_days IS 'Days from sending a production order to the goods in stock; the late warnings measure against it (17 §4.12, B44).';

CREATE TABLE ordering.warehouse_print_method (
    warehouse_id       UUID    NOT NULL,
    print_method_id    UUID    NOT NULL,
    min_order_quantity INTEGER,
    lead_time_days     INTEGER,
    CONSTRAINT pk_warehouse_print_method PRIMARY KEY (warehouse_id, print_method_id),
    CONSTRAINT fk_warehouse_print_method_profile FOREIGN KEY (warehouse_id)
        REFERENCES ordering.warehouse_print_profile (warehouse_id) ON DELETE CASCADE,
    CONSTRAINT fk_warehouse_print_method_method FOREIGN KEY (print_method_id)
        REFERENCES product.print_methods (id) ON DELETE RESTRICT,
    CONSTRAINT ck_warehouse_print_method_min_order_quantity
        CHECK (min_order_quantity IS NULL OR min_order_quantity > 0),
    CONSTRAINT ck_warehouse_print_method_lead_time_days
        CHECK (lead_time_days IS NULL OR lead_time_days BETWEEN 1 AND 365)
);

CREATE INDEX ix_warehouse_print_method_method ON ordering.warehouse_print_method (print_method_id);

COMMENT ON TABLE ordering.warehouse_print_method IS 'The print methods a warehouse prints; one not listed is not printed there (owner 2026-12-22).';
COMMENT ON COLUMN ordering.warehouse_print_method.min_order_quantity IS 'The warehouse''s own minimum for the method, units; NULL = the method''s default. Shown, never a refusal.';
COMMENT ON COLUMN ordering.warehouse_print_method.lead_time_days IS 'The warehouse''s own working days for the method, 1-365; NULL = the method''s default. Shown, never a refusal.';

INSERT INTO ordering.warehouse_print_profile (warehouse_id, created_at, created_by)
SELECT w.id, now(), 'flyway' FROM warehouse.warehouse w;

INSERT INTO ordering.warehouse_print_method (warehouse_id, print_method_id)
SELECT w.id, m.id FROM warehouse.warehouse w CROSS JOIN product.print_methods m
 WHERE m.status = 'ACTIVE' OR EXISTS (SELECT 1 FROM design.design_snapshot s WHERE s.print_method_code = m.code);

-- The one place SQL states the rule: a method frozen on no design (NULL) is printed anywhere.
CREATE FUNCTION ordering.warehouse_prints(warehouse UUID, method_code VARCHAR) RETURNS boolean
    LANGUAGE sql STABLE
    AS $$
    SELECT method_code IS NULL OR EXISTS (
        SELECT 1 FROM ordering.warehouse_print_method m
          JOIN product.print_methods pm ON pm.id = m.print_method_id
         WHERE m.warehouse_id = warehouse AND pm.code = method_code)
$$;

COMMENT ON FUNCTION ordering.warehouse_prints(UUID, VARCHAR) IS 'Whether a warehouse prints a method: only one it declares; a design with no method is printed anywhere. WarehousePrintProfile.prints states it in Java.';

-- 2. The plates are kept by a warehouse ------------------------------------------------------------------------------------

SET CONSTRAINTS ALL IMMEDIATE;

ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;
ALTER TABLE ordering.plate_set_change DISABLE TRIGGER USER;

ALTER TABLE ordering.plate_set DROP CONSTRAINT fk_plate_set_holder;
ALTER TABLE ordering.plate_set_change
    DROP CONSTRAINT fk_plate_set_change_holder_after,
    DROP CONSTRAINT fk_plate_set_change_holder_before;
ALTER TABLE ordering.plate_set RENAME COLUMN holder_producer_id TO holder_warehouse_id;

UPDATE ordering.plate_set s
   SET holder_warehouse_id = coalesce(
           (SELECT po.receiving_warehouse_id FROM ordering.plate_set_change c
              JOIN ordering.production_order po ON po.id = c.production_order_id
             WHERE c.plate_set_id = s.id AND c.action IN ('MADE', 'TRANSFERRED')
             ORDER BY c.changed_at DESC, c.id DESC LIMIT 1),
           (SELECT po.receiving_warehouse_id FROM ordering.production_order_line l
              JOIN ordering.production_order po ON po.id = l.production_order_id
             WHERE l.plate_set_id = s.id AND po.production_started_at IS NOT NULL
             ORDER BY po.production_started_at DESC, po.id DESC LIMIT 1),
           (SELECT w.id FROM warehouse.warehouse w ORDER BY (w.status = 'ACTIVE') DESC, w.prefix LIMIT 1))
 WHERE s.holder_warehouse_id IS NOT NULL;

-- The history names the same keeper: the warehouse of the production order it names, else the set's.
UPDATE ordering.plate_set_change c
   SET holder_after = CASE WHEN c.holder_after IS NOT NULL THEN coalesce((SELECT po.receiving_warehouse_id
                             FROM ordering.production_order po WHERE po.id = c.production_order_id), s.holder_warehouse_id) END,
       holder_before = CASE WHEN c.holder_before IS NOT NULL THEN s.holder_warehouse_id END
  FROM ordering.plate_set s
 WHERE s.id = c.plate_set_id AND num_nonnulls(c.holder_before, c.holder_after) > 0;

-- One live set per SKU and warehouse: the one of more SKUs stays, then the one made later (the greater id between two of
-- one day).
CREATE TEMP TABLE merged_plate_set ON COMMIT DROP AS
WITH live AS (
    SELECT s.id, s.holder_warehouse_id, s.made_on, array_agg(k.sku) AS skus
      FROM ordering.plate_set s JOIN ordering.plate_set_sku k ON k.plate_set_id = s.id
     WHERE s.status = 'IN_USE' AND s.holder_warehouse_id IS NOT NULL
     GROUP BY s.id
)
SELECT DISTINCT ON (s.id) s.id, o.id AS kept_id
  FROM live s JOIN live o ON o.id <> s.id AND o.holder_warehouse_id = s.holder_warehouse_id AND o.skus && s.skus
                         AND (cardinality(o.skus), o.made_on, o.id) > (cardinality(s.skus), s.made_on, s.id)
 ORDER BY s.id, cardinality(o.skus) DESC, o.made_on DESC, o.id DESC;

INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_at)
SELECT gen_random_uuid(), m.id, 'RETIRED', 'Hai bộ khuôn của cùng SKU nay ở cùng một kho: giữ một bộ', now()
  FROM merged_plate_set m;

UPDATE ordering.plate_set s
   SET status = 'RETIRED', retired_kind = 'REPLACED', retired_at = now(), version = version + 1,
       last_modified_at = now(), last_modified_by = 'flyway'
  FROM merged_plate_set m WHERE m.id = s.id;

-- A set completing a retired one's plates completes the kept one's, as it follows a remake.
UPDATE ordering.plate_set s
   SET base_set_id = m.kept_id, version = version + 1, last_modified_at = now(), last_modified_by = 'flyway'
  FROM merged_plate_set m
 WHERE s.base_set_id = m.id AND s.status <> 'RETIRED' AND s.id <> m.kept_id;

-- A line not in production yet prints with the set kept (PlateSetService.healLinesOf).
UPDATE ordering.production_order_line l
   SET plate_set_id = m.kept_id
  FROM merged_plate_set m
 WHERE l.plate_set_id = m.id
   AND EXISTS (SELECT 1 FROM ordering.plate_set_sku k WHERE k.plate_set_id = m.kept_id AND k.sku = l.sku)
   AND EXISTS (SELECT 1 FROM ordering.production_order o WHERE o.id = l.production_order_id
                AND o.production_started_at IS NULL AND o.status NOT IN ('CANCELLED', 'CLOSED'));

SET CONSTRAINTS ALL IMMEDIATE;

ALTER TABLE ordering.plate_set
    ADD CONSTRAINT fk_plate_set_holder FOREIGN KEY (holder_warehouse_id) REFERENCES warehouse.warehouse (id) ON DELETE RESTRICT;
ALTER TABLE ordering.plate_set_change
    ADD CONSTRAINT fk_plate_set_change_holder_after FOREIGN KEY (holder_after) REFERENCES warehouse.warehouse (id),
    ADD CONSTRAINT fk_plate_set_change_holder_before FOREIGN KEY (holder_before) REFERENCES warehouse.warehouse (id);

ALTER TABLE ordering.plate_set_change ENABLE TRIGGER USER;
ALTER TABLE ordering.plate_set ENABLE TRIGGER USER;

COMMENT ON COLUMN ordering.plate_set.holder_warehouse_id IS 'The warehouse of the first production order printing with the set that went into production; changed only by a transfer. Null while NOT_MADE and for a PER_RUN set.';
COMMENT ON COLUMN ordering.plate_set.base_set_id IS 'The set whose other plates this one prints with: a PARTIAL set''s base (its parent SKU''s set), kept by every set made from it - a remake, new plates at another warehouse. NULL for a whole set, the full set included. Changes only to that base''s remake (owner decision D3, tg_plate_set_base_adopted).';
COMMENT ON COLUMN ordering.plate_set.cause IS 'Why the set was made. REMAKE_PRODUCER keeps its old name: made again at another warehouse than the one keeping the set, borne by the company.';
COMMENT ON CONSTRAINT ck_plate_set_company_borne ON ordering.plate_set IS 'The company bears the workshop''s and another warehouse''s remakes (REMAKE_WORKSHOP, REMAKE_PRODUCER), may bear an expired set''s remake, and bears any other set only after the order carrying its making was cancelled keeping nothing (borne_reason, SOAT-CODE-14 M3).';

-- 3. A production order is printed where it is received ---------------------------------------------------------------------

ALTER TABLE ordering.production_order DROP COLUMN producer_id;

COMMENT ON TABLE ordering.production_order IS 'What a warehouse prints for one delivery batch of a confirmed order of a contract (kltn-docs 17 §4.3, §5.3): drawn up and sent by the Production Coordinator, printed at and received into the order''s shipping warehouse. approved_*, submitted_at and PENDING_APPROVAL are history from before 2026-11-20.';
COMMENT ON COLUMN ordering.production_order.receiving_warehouse_id IS 'The order''s shipping warehouse: it prints the goods and receives them (owner 2026-12-22).';
COMMENT ON COLUMN ordering.production_order.expected_completion_date IS 'The day the goods are expected printed (17 §4.3 step 8), from ACCEPTED on; AT_RISK when after need_by_date.';
COMMENT ON COLUMN ordering.production_order.sent_by IS 'Who sent it to be printed (17 §4.3 step 7); set exactly when sent_at is. For the orders sent before 2026-11-20, the Sales Manager who approved it.';
COMMENT ON COLUMN ordering.production_order.acceptance_note IS 'What the coordinator noted with the acceptance (optional, 17 §4.3 step 8), from ACCEPTED on; written once.';
COMMENT ON COLUMN ordering.production_order_line.plate_set_id IS 'KE-HOACH 3.11: the plate set the line prints with, chosen when the line is drawn up (the set kept at the order''s warehouse first); changed only until the order goes into production.';

-- 4. The functions that named a producer -------------------------------------------------------------------------------------

CREATE OR REPLACE FUNCTION ordering.check_production_order() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    sales_order RECORD;
    batch_order UUID;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'production order %: production orders are kept', OLD.code USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' AND NEW.status <> 'DRAFT' THEN
        RAISE EXCEPTION 'production order %: drawn up as a draft (17 §5.3)', NEW.code USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'UPDATE' THEN
        IF NEW.code IS DISTINCT FROM OLD.code OR NEW.sales_order_id IS DISTINCT FROM OLD.sales_order_id
            OR NEW.delivery_batch_id IS DISTINCT FROM OLD.delivery_batch_id
            OR NEW.customer_id IS DISTINCT FROM OLD.customer_id OR NEW.drawn_up_by IS DISTINCT FROM OLD.drawn_up_by
            OR NEW.kind IS DISTINCT FROM OLD.kind
            OR NEW.replaces_production_order_id IS DISTINCT FROM OLD.replaces_production_order_id THEN
            RAISE EXCEPTION 'production order %: what it is for does not change', OLD.code
                USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.status <> OLD.status AND NOT EXISTS (SELECT 1 FROM ordering.production_order_status_transition t
                                                     WHERE t.from_status = OLD.status AND t.to_status = NEW.status) THEN
            RAISE EXCEPTION 'production order %: % -> % is not a transition (17 §5.3)', OLD.code, OLD.status,
                NEW.status USING ERRCODE = 'check_violation';
        END IF;
        -- What the coordinator edits is settled once it is sent (B33; the warehouse moves with the order's
        -- shipping warehouse while it is not yet sent).
        IF OLD.status NOT IN ('DRAFT') AND (NEW.need_by_date IS DISTINCT FROM OLD.need_by_date
            OR NEW.sample_approval_required IS DISTINCT FROM OLD.sample_approval_required
            OR NEW.sample_waiver_reason IS DISTINCT FROM OLD.sample_waiver_reason
            OR NEW.note IS DISTINCT FROM OLD.note) THEN
            RAISE EXCEPTION 'production order %: a % production order is not edited', OLD.code, OLD.status
                USING ERRCODE = 'check_violation';
        END IF;
        -- Who sent it, and when, is written once (BR-23).
        IF OLD.sent_at IS NOT NULL AND (NEW.sent_by IS DISTINCT FROM OLD.sent_by
            OR NEW.sent_at IS DISTINCT FROM OLD.sent_at) THEN
            RAISE EXCEPTION 'production order %: its sending is kept as written', OLD.code
                USING ERRCODE = 'check_violation';
        END IF;
        -- An approval from before 2026-11-20 is history, kept as written.
        IF OLD.approved_at IS NOT NULL AND (NEW.approved_by IS DISTINCT FROM OLD.approved_by
            OR NEW.approved_at IS DISTINCT FROM OLD.approved_at
            OR NEW.submitted_at IS DISTINCT FROM OLD.submitted_at) THEN
            RAISE EXCEPTION 'production order %: its approval is kept as written', OLD.code
                USING ERRCODE = 'check_violation';
        END IF;
        -- The acceptance note is written once.
        IF OLD.acceptance_note IS NOT NULL AND NEW.acceptance_note IS DISTINCT FROM OLD.acceptance_note THEN
            RAISE EXCEPTION 'production order %: its acceptance note is kept as written', OLD.code
                USING ERRCODE = 'check_violation';
        END IF;
        IF OLD.status NOT IN ('DRAFT', 'PENDING_APPROVAL')
            AND NEW.receiving_warehouse_id IS DISTINCT FROM OLD.receiving_warehouse_id THEN
            RAISE EXCEPTION 'production order %: sent, it is received where it was sent to', OLD.code
                USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    -- A replacement makes up the damaged cartons of a production order of the same sales order (17 BR-31).
    IF TG_OP = 'INSERT' AND NEW.replaces_production_order_id IS NOT NULL
        AND NOT EXISTS (SELECT 1 FROM ordering.production_order r
                         WHERE r.id = NEW.replaces_production_order_id AND r.sales_order_id = NEW.sales_order_id) THEN
        RAISE EXCEPTION 'production order %: it replaces a production order of the same sales order (17 BR-31)',
            NEW.code USING ERRCODE = 'check_violation';
    END IF;
    SELECT o.customer_id, o.shipping_warehouse_id, o.contract_signed_at INTO sales_order
      FROM ordering.customer_order o WHERE o.id = NEW.sales_order_id;
    SELECT c.order_id INTO batch_order
      FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
     WHERE b.id = NEW.delivery_batch_id;
    IF sales_order.contract_signed_at IS NULL OR batch_order IS DISTINCT FROM NEW.sales_order_id THEN
        RAISE EXCEPTION 'production order %: for a delivery batch of a signed order''s contract (17 BR-05)', NEW.code
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.customer_id IS DISTINCT FROM sales_order.customer_id THEN
        RAISE EXCEPTION 'production order %: for its order''s customer', NEW.code USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.status IN ('DRAFT', 'PENDING_APPROVAL')
        AND NEW.receiving_warehouse_id IS DISTINCT FROM sales_order.shipping_warehouse_id THEN
        RAISE EXCEPTION 'production order %: received at its order''s shipping warehouse (17 BR-22)', NEW.code
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION ordering.check_production_order_sample_round() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    po       RECORD;
    previous TEXT;
    owner    UUID;
    derived  TEXT;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'sample round %: rounds are kept', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    SELECT p.code, p.status, p.sample_approval_required, p.customer_id INTO po
      FROM ordering.production_order p WHERE p.id = NEW.production_order_id;
    IF TG_OP = 'INSERT' THEN
        IF NOT po.sample_approval_required THEN
            RAISE EXCEPTION 'production order %: it has no print sample to approve (BR-24)', po.code
                USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.result IS NOT NULL THEN
            RAISE EXCEPTION 'production order %: a round opens waiting for the customer', po.code
                USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.round_no = 1 AND po.status <> 'ACCEPTED' THEN
            RAISE EXCEPTION 'production order %: round 1 is uploaded once it was accepted (17 §5.3)', po.code
                USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.round_no > 1 THEN
            IF po.status <> 'SAMPLE_PENDING' THEN
                RAISE EXCEPTION 'production order %: a new round is opened while its sample is pending', po.code
                    USING ERRCODE = 'check_violation';
            END IF;
            SELECT r.result INTO previous FROM ordering.production_order_sample_round r
             WHERE r.production_order_id = NEW.production_order_id AND r.round_no = NEW.round_no - 1;
            IF previous IS DISTINCT FROM 'REPRINT_REQUESTED' THEN
                RAISE EXCEPTION 'production order %: round % follows a reprint request of the round before', po.code,
                    NEW.round_no USING ERRCODE = 'check_violation';
            END IF;
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id OR NEW.production_order_id IS DISTINCT FROM OLD.production_order_id
        OR NEW.round_no IS DISTINCT FROM OLD.round_no OR NEW.reprint_reason IS DISTINCT FROM OLD.reprint_reason
        OR NEW.opened_by IS DISTINCT FROM OLD.opened_by OR NEW.opened_at IS DISTINCT FROM OLD.opened_at THEN
        RAISE EXCEPTION 'production order %: what a sample round is does not change', po.code
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.result IS NOT NULL AND (NEW.result IS DISTINCT FROM OLD.result
        OR NEW.customer_note IS DISTINCT FROM OLD.customer_note OR NEW.answered_by IS DISTINCT FROM OLD.answered_by
        OR NEW.answered_at IS DISTINCT FROM OLD.answered_at
        OR NEW.physical_sample_sent_on IS DISTINCT FROM OLD.physical_sample_sent_on) THEN
        RAISE EXCEPTION 'production order %: round % is answered, once (13 BR-13)', po.code, OLD.round_no
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.result IS NULL AND NEW.physical_sample_sent_on IS DISTINCT FROM OLD.physical_sample_sent_on
        AND po.status <> 'SAMPLE_PENDING' THEN
        RAISE EXCEPTION 'production order %: a physical sample is recorded while its sample is pending', po.code
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.result IS NULL AND NEW.result IS NOT NULL THEN
        IF po.status <> 'SAMPLE_PENDING' THEN
            RAISE EXCEPTION 'production order %: its sample is answered while it is pending (13 BR-13)', po.code
                USING ERRCODE = 'check_violation';
        END IF;
        SELECT c.user_id INTO owner FROM customer.customer c WHERE c.id = po.customer_id;
        IF owner IS NULL OR NEW.answered_by IS DISTINCT FROM owner THEN
            RAISE EXCEPTION 'production order %: its sample is answered by the customer who owns it (13 BR-13)',
                po.code USING ERRCODE = 'check_violation';
        END IF;
        -- Owner decision 2026-12-03: a round closes when every SKU in it is answered, and its result is theirs.
        IF EXISTS (SELECT 1 FROM ordering.production_order_sample_round_line rl
                    WHERE rl.sample_round_id = NEW.id AND rl.result IS NULL) THEN
            RAISE EXCEPTION 'production order %: round % closes once every SKU in it is answered', po.code,
                NEW.round_no USING ERRCODE = 'check_violation';
        END IF;
        SELECT CASE WHEN bool_and(rl.result = 'APPROVED') THEN 'APPROVED' ELSE 'REPRINT_REQUESTED' END INTO derived
          FROM ordering.production_order_sample_round_line rl WHERE rl.sample_round_id = NEW.id;
        IF derived IS DISTINCT FROM NEW.result THEN
            RAISE EXCEPTION 'production order %: round % is approved when every SKU in it is, else printed again',
                po.code, NEW.round_no USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION ordering.check_plate_set_sku_live(sku_code character varying) RETURNS void
    LANGUAGE plpgsql
    AS $$
DECLARE
    keeper UUID;
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended('plate-set:' || sku_code, 0));
    SELECT s.holder_warehouse_id INTO keeper
      FROM ordering.plate_set_sku p JOIN ordering.plate_set s ON s.id = p.plate_set_id
     WHERE p.sku = sku_code AND s.status <> 'RETIRED' AND s.holder_warehouse_id IS NOT NULL
     GROUP BY s.holder_warehouse_id HAVING count(*) > 1 LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'SKU %: two live plate sets kept at warehouse %', sku_code, keeper
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_sku_unique_live';
    END IF;
    IF (SELECT count(*) FROM ordering.plate_set_sku p JOIN ordering.plate_set s ON s.id = p.plate_set_id
         WHERE p.sku = sku_code AND s.status = 'NOT_MADE') > 1 THEN
        RAISE EXCEPTION 'SKU %: two plate sets not made yet', sku_code
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_sku_unique_live';
    END IF;
    IF (SELECT count(*) FROM ordering.plate_set_sku p JOIN ordering.plate_set s ON s.id = p.plate_set_id
         WHERE p.sku = sku_code AND s.status <> 'RETIRED' AND s.plate_reuse = 'PER_RUN') > 1 THEN
        RAISE EXCEPTION 'SKU %: two live plate sets made for every run', sku_code
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_sku_unique_live';
    END IF;
END
$$;

CREATE OR REPLACE FUNCTION ordering.check_plate_set_transition() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    order_status VARCHAR(32);
    covered NUMERIC;
    kept NUMERIC;
    -- SOAT-CODE-14 M3: the company takes over a made set's making from the order cancelled after it, keeping nothing.
    borne_after BOOLEAN := OLD.borne_reason IS NULL AND NEW.borne_reason IS NOT NULL;
BEGIN
    IF borne_after THEN
        SELECT o.status INTO order_status FROM ordering.customer_order o WHERE o.id = OLD.fee_order_id;
        IF OLD.company_borne OR NOT NEW.company_borne OR OLD.fee_state <> 'CARRIED' OR NEW.fee_state <> 'BORNE'
           OR NEW.fee_order_id IS NOT NULL OR NEW.borne_after_order_id IS DISTINCT FROM OLD.fee_order_id
           OR OLD.made_on IS NULL OR order_status IS DISTINCT FROM 'CANCELLED' THEN
            RAISE EXCEPTION 'plate set %: the company bears a making after its order only when that order, carrying '
                'it, was cancelled after the plates were made', NEW.id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_borne_after';
        END IF;
        -- SOAT-CODE-15 P1/P2: the company bears what the cancellation fee did not cover. What the fee covered of the
        -- order's sets borne so far, this one included, never exceeds the fee the customer was charged (0 with no
        -- settlement); read once, here - a later change of the settlement does not rewrite the amount.
        SELECT coalesce(sum(x.cost - x.borne_amount), 0) INTO covered FROM ordering.plate_set x
         WHERE x.borne_after_order_id = OLD.fee_order_id AND x.id <> NEW.id;
        SELECT coalesce(sum(st.fee_amount), 0) INTO kept FROM payment.order_settlement st
         WHERE st.order_id = OLD.fee_order_id AND st.kind = 'ORDER_CANCELLED';
        IF covered + (OLD.cost - NEW.borne_amount) > kept THEN
            RAISE EXCEPTION 'plate set %: the company bears % of it, but the cancellation fee kept (%) covers only % '
                'of the order''s plates', NEW.id, NEW.borne_amount, kept, kept - covered
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_borne_after';
        END IF;
    END IF;
    IF NEW.status IS DISTINCT FROM OLD.status
       AND NOT ((OLD.status = 'NOT_MADE' AND NEW.status IN ('IN_USE', 'RETIRED'))
                OR (OLD.status = 'IN_USE' AND NEW.status = 'RETIRED')) THEN
        RAISE EXCEPTION 'plate set %: % -> % is not a move of a plate set', NEW.id, OLD.status, NEW.status
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_transition';
    END IF;
    IF NEW.method_code IS DISTINCT FROM OLD.method_code OR NEW.plate_reuse IS DISTINCT FROM OLD.plate_reuse
       OR NEW.plate_count IS DISTINCT FROM OLD.plate_count OR NEW.cause IS DISTINCT FROM OLD.cause
       OR (NEW.company_borne IS DISTINCT FROM OLD.company_borne AND NOT borne_after)
       -- SOAT-CODE-14 M3, SOAT-CODE-15 P1: why the company bears it after an order, which order, how much and when,
       -- written once.
       OR (OLD.borne_reason IS NOT NULL AND (NEW.borne_reason IS DISTINCT FROM OLD.borne_reason
           OR NEW.borne_after_order_id IS DISTINCT FROM OLD.borne_after_order_id
           OR NEW.borne_amount IS DISTINCT FROM OLD.borne_amount OR NEW.borne_at IS DISTINCT FROM OLD.borne_at))
       OR NEW.origin_snapshot_id IS DISTINCT FROM OLD.origin_snapshot_id
       OR NEW.based_on_set_id IS DISTINCT FROM OLD.based_on_set_id
       -- SOAT-CODE-13 N4: the quote or order a company-borne remake of expired plates names is its reason (F3).
       OR NEW.borne_for_quote_id IS DISTINCT FROM OLD.borne_for_quote_id
       OR NEW.borne_for_order_id IS DISTINCT FROM OLD.borne_for_order_id
       -- D3: a set built on a base adopts that base's remake (tg_plate_set_base_adopted says when); a whole set never
       -- gets a base, nor a set built on one loses it.
       OR (NEW.base_set_id IS DISTINCT FROM OLD.base_set_id AND (OLD.base_set_id IS NULL OR NEW.base_set_id IS NULL))
       OR NEW.entered_by IS DISTINCT FROM OLD.entered_by OR NEW.entered_at IS DISTINCT FROM OLD.entered_at
       OR (OLD.made_on IS NOT NULL AND NEW.made_on IS DISTINCT FROM OLD.made_on)
       OR (OLD.status = 'RETIRED' AND (NEW.retired_kind IS DISTINCT FROM OLD.retired_kind
           OR NEW.retired_reason IS DISTINCT FROM OLD.retired_reason OR NEW.retired_by IS DISTINCT FROM OLD.retired_by
           OR NEW.retired_at IS DISTINCT FROM OLD.retired_at)) THEN
        RAISE EXCEPTION 'plate set %: what a set is, and when it was made or retired, never changes', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_transition';
    END IF;
    -- SOAT-CODE-8 #3: a backfilled set nobody entered a cost for gets its first one in any state but retired.
    IF NEW.cost IS DISTINCT FROM OLD.cost
       AND (OLD.status = 'RETIRED' OR NEW.cost IS NULL
            OR NOT (OLD.status = 'NOT_MADE' OR OLD.plate_reuse = 'PER_RUN' OR OLD.cost IS NULL)) THEN
        RAISE EXCEPTION 'plate set %: the cost is corrected only while NOT_MADE or made for every run, or entered for '
            'the first time', NEW.id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_transition';
    END IF;
    IF NEW.holder_warehouse_id IS DISTINCT FROM OLD.holder_warehouse_id
       AND NOT (OLD.status = 'IN_USE' AND NEW.status = 'IN_USE')
       AND NOT (OLD.status = 'NOT_MADE' AND NEW.status = 'IN_USE') THEN
        RAISE EXCEPTION 'plate set %: the keeper changes when the set is made or transferred while in use', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_transition';
    END IF;
    IF (NEW.extended_until IS DISTINCT FROM OLD.extended_until OR NEW.extended_units IS DISTINCT FROM OLD.extended_units)
       AND NOT (OLD.status = 'IN_USE' AND NEW.status = 'IN_USE' AND OLD.plate_reuse = 'REUSABLE') THEN
        RAISE EXCEPTION 'plate set %: only a kept set in use is extended', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_transition';
    END IF;
    -- C5: who pays for a making moves only with its carrier - OWED -> CARRIED when the order charging it is made,
    -- CARRIED -> OWED when that order is cancelled before the set is made (the rules on fee_order_id below say when).
    IF NEW.fee_state IS DISTINCT FROM OLD.fee_state AND NOT borne_after
       AND (OLD.fee_state, NEW.fee_state) NOT IN (('OWED', 'CARRIED'), ('CARRIED', 'OWED')) THEN
        RAISE EXCEPTION 'plate set %: its fee moves only between owed and carried, not % -> %', NEW.id, OLD.fee_state,
            NEW.fee_state USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_fee_state';
    END IF;
    IF NEW.fee_order_id IS DISTINCT FROM OLD.fee_order_id THEN
        IF OLD.fee_order_id IS NOT NULL AND NEW.fee_order_id IS NOT NULL THEN
            RAISE EXCEPTION 'plate set %: its fee order is never moved to another order', NEW.id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_fee_order';
        END IF;
        -- SOAT-CODE-8 #5: a retired set is never made (again): its remake carries the fee.
        IF NEW.fee_order_id IS NOT NULL AND (OLD.status = 'RETIRED' OR NEW.status = 'RETIRED') THEN
            RAISE EXCEPTION 'plate set %: a retired set carries no new plate fee', NEW.id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_fee_order';
        END IF;
        -- A making follows the order that pays for it until the plates exist (QUYET-DINH-16-12 C6): it is given back
        -- only while never made - its order cancelled; or, that order still a DRAFT, a supplement took off every SKU
        -- of it printing with the set (SOAT-CODE-13 N1; tg_plate_set_fee_given_back checks the order at the commit);
        -- or, retired never made, the set made again in its place carries the same order now (N2).
        IF NEW.fee_order_id IS NULL AND NOT borne_after THEN
            SELECT o.status INTO order_status FROM ordering.customer_order o WHERE o.id = OLD.fee_order_id;
            IF OLD.made_on IS NOT NULL OR NEW.made_on IS NOT NULL
               OR NOT ((NEW.status = 'NOT_MADE' AND order_status IN ('CANCELLED', 'DRAFT'))
                       OR (NEW.status = 'RETIRED' AND EXISTS (SELECT 1 FROM ordering.plate_set r
                                                               WHERE r.based_on_set_id = NEW.id
                                                                 AND r.fee_order_id = OLD.fee_order_id))) THEN
                RAISE EXCEPTION 'plate set %: its fee order is released only before the set was made - that order '
                    'cancelled, or a supplement took the set off it, or the set made again in its place carries it',
                    NEW.id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_fee_order';
            END IF;
        END IF;
    END IF;
    RETURN NEW;
END
$$;

CREATE OR REPLACE FUNCTION ordering.check_plate_set_change_recorded() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    noted TEXT := coalesce(current_setting('stockflow.plate_set_changes', true), '') || ',';
    wanted TEXT[] := ARRAY[]::TEXT[];
    action TEXT;
BEGIN
    IF OLD.status = 'NOT_MADE' AND NEW.status = 'IN_USE' THEN
        wanted := wanted || 'MADE'::TEXT;
    END IF;
    IF NEW.status = 'RETIRED' AND OLD.status <> 'RETIRED' THEN
        wanted := wanted || 'RETIRED'::TEXT;
    END IF;
    IF OLD.status = 'IN_USE' AND NEW.holder_warehouse_id IS DISTINCT FROM OLD.holder_warehouse_id THEN
        wanted := wanted || 'TRANSFERRED'::TEXT;
    END IF;
    IF NEW.cost IS DISTINCT FROM OLD.cost THEN
        wanted := wanted || 'COST_CORRECTED'::TEXT;
    END IF;
    IF NEW.extended_until IS DISTINCT FROM OLD.extended_until OR NEW.extended_units IS DISTINCT FROM OLD.extended_units THEN
        wanted := wanted || 'EXTENDED'::TEXT;
    END IF;
    IF OLD.fee_order_id IS NULL AND NEW.fee_order_id IS NOT NULL THEN
        wanted := wanted || 'FEE_RECORDED'::TEXT;
    END IF;
    IF OLD.fee_order_id IS NOT NULL AND NEW.fee_order_id IS NULL THEN
        wanted := wanted || 'FEE_RELEASED'::TEXT;
    END IF;
    IF NEW.base_set_id IS DISTINCT FROM OLD.base_set_id THEN
        wanted := wanted || 'BASE_ADOPTED'::TEXT;
    END IF;
    FOREACH action IN ARRAY wanted LOOP
        IF position(',' || NEW.id::text || ':' || action || ',' IN noted) = 0 THEN
            RAISE EXCEPTION 'plate set %: % without its history row in the same transaction', NEW.id, action
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_change_recorded';
        END IF;
    END LOOP;
    RETURN NULL;
END
$$;

-- One ACTIVE warehouse prints every line: the whole order is printed at one place (owner 2026-12-22).
CREATE OR REPLACE FUNCTION ordering.check_pricing_request_producible() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM warehouse.warehouse w
         WHERE w.status = 'ACTIVE'
           AND NOT EXISTS (
                SELECT 1 FROM ordering.pricing_request_line l
                  JOIN design.design_snapshot s ON s.id = l.design_snapshot_id
                 WHERE l.pricing_request_id = NEW.id AND NOT ordering.warehouse_prints(w.id, s.print_method_code))) THEN
        RAISE EXCEPTION 'pricing request %: no active warehouse prints every line of it', NEW.request_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_pricing_request_producible';
    END IF;
    RETURN NEW;
END
$$;

COMMENT ON FUNCTION ordering.check_pricing_request_producible() IS 'Owner 2026-12-22: a pricing request is confirmed feasible only while one ACTIVE warehouse prints every line of it; PricingRequest.confirmFeasibility states it in Java.';
COMMENT ON COLUMN ordering.pricing_request_line.design_snapshot_id IS 'The SKU''s approved design snapshot: its print method is one the warehouse printing the order must print (tg_pricing_request_producible).';
COMMENT ON COLUMN ordering.pricing_request.feasibility_confirmed_at IS 'Owner 20/12: when the Production Coordinator confirmed the delivery schedule can be met (AWAITING_ROUTE -> AWAITING_COST); no warehouse is recorded.';
COMMENT ON TABLE ordering.pricing_request IS 'Quote rework 18/12 (THIET-KE-BE §1.1): what Sales confirmed a customer asked to be priced - lines in cartons, delivery batches, the delivery address - frozen at creation; confirmed feasible by the Production Coordinator (20/12: no warehouse chosen), costed by the Accountant (one base unit cost per line, freight included), then drawn into a quote. A change is a new revision superseding it.';

CREATE FUNCTION ordering.check_production_order_printable() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    unprintable RECORD;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM warehouse.warehouse w
                    WHERE w.id = NEW.receiving_warehouse_id AND w.status = 'ACTIVE') THEN
        RAISE EXCEPTION 'production order %: its warehouse is not active', NEW.code
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_production_order_printable';
    END IF;
    SELECT l.sku, s.print_method_code INTO unprintable
      FROM ordering.production_order_line l
      JOIN design.design_snapshot s ON s.id = l.design_snapshot_id
     WHERE l.production_order_id = NEW.id
       AND NOT ordering.warehouse_prints(NEW.receiving_warehouse_id, s.print_method_code)
     ORDER BY l.sku LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'production order %: its warehouse does not print method % of SKU %', NEW.code,
            unprintable.print_method_code, unprintable.sku
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_production_order_printable';
    END IF;
    RETURN NEW;
END
$$;

COMMENT ON FUNCTION ordering.check_production_order_printable() IS 'A production order is sent only to an ACTIVE warehouse that prints every line of it (owner 2026-12-22); ProductionOrderService.send refuses it first (WAREHOUSE_CANNOT_PRINT).';

CREATE TRIGGER tg_production_order_printable BEFORE UPDATE OF status ON ordering.production_order
    FOR EACH ROW WHEN (OLD.status = 'DRAFT' AND NEW.status = 'SENT')
    EXECUTE FUNCTION ordering.check_production_order_printable();

-- 5. The producers go ---------------------------------------------------------------------------------------------------------

DROP TABLE ordering.producer_print_method;
DROP TABLE ordering.producer;

-- 6. Permissions: sales-producers becomes warehouse-print-profiles --------------------------------------------------------------
--
-- READ and UPDATE keep their holders under the new name. There is nothing to create (the list is the warehouses) and no
-- screen of its own to open, so CREATE and VIEW_PAGE go. address-suggestions:READ was given to the Production Coordinator
-- only to enter a producer's address (V20270421009500): taken back from every role that enters no address.

UPDATE identity.app_role r
   SET version = r.version + 1, last_modified_at = now(), last_modified_by = 'flyway'
 WHERE EXISTS (SELECT 1 FROM identity.role_permission rp JOIN identity.permission p ON p.id = rp.permission_id
                WHERE rp.role_id = r.id AND p.resource = 'sales-producers');

DELETE FROM identity.role_permission rp
 USING identity.permission p
 WHERE p.id = rp.permission_id AND p.code = 'address-suggestions:READ'
   AND EXISTS (SELECT 1 FROM identity.role_permission o JOIN identity.permission q ON q.id = o.permission_id
                WHERE o.role_id = rp.role_id AND q.code IN ('sales-producers:CREATE', 'sales-producers:UPDATE'))
   AND NOT EXISTS (SELECT 1 FROM identity.role_permission o JOIN identity.permission q ON q.id = o.permission_id
                    WHERE o.role_id = rp.role_id
                      AND (q.code IN ('customer-addresses:CREATE', 'customer-addresses:UPDATE',
                                      'sales-order-addresses:UPDATE')
                           OR q.resource = 'warehouses' AND q.action IN ('CREATE', 'UPDATE')));

DELETE FROM identity.permission WHERE code IN ('sales-producers:CREATE', 'sales-producers:VIEW_PAGE');

UPDATE identity.permission
   SET code = 'warehouse-print-profiles:' || action, resource = 'warehouse-print-profiles',
       description = CASE action WHEN 'READ' THEN 'See which print methods each warehouse prints and its lead time'
                                 ELSE 'Declare which print methods a warehouse prints and its lead time' END,
       last_modified_at = now(), last_modified_by = 'flyway'
 WHERE resource = 'sales-producers';
