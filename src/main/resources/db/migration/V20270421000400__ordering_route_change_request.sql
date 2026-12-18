-- =============================================================================
-- Route change requests (quote rework 2026-12-18; THIET-KE-BE §1.3, §1.4, §2 L0; owner decision QUYET-DINH step 8).
-- Module: order.
--
-- Changing a pricing request's route once it is costed is the exception: the Production Coordinator asks, with a
-- reason, for another warehouse and / or other producers of some lines; the Accountant costs every line the change
-- touches (each line whose producer changes; every line when the warehouse changes); when no line's cost rises the
-- change applies at once, otherwise the Sales Manager approves it (four eyes: not who asked, not who costed) or
-- rejects it. Applying writes a new route version (cause CHANGE) and the re-costed lines' sheets (ROUTE_CHANGE).
--
--   REQUESTED -> AWAITING_APPROVAL (a cost rose) -> APPLIED | REJECTED
--   REQUESTED -> APPLIED (costed, nothing rose)
--   REQUESTED | AWAITING_APPROVAL -> WITHDRAWN (by the coordinator)
--
-- At most one open (REQUESTED, AWAITING_APPROVAL) per pricing request. A line's current and proposed costs go from
-- nothing to a value once, at the costing; nothing else of a line changes.
-- =============================================================================

CREATE TABLE ordering.route_change_request (
    id                  UUID          NOT NULL,
    pricing_request_id  UUID          NOT NULL,
    status              VARCHAR(20)   NOT NULL,
    from_route_id       UUID          NOT NULL,
    warehouse_id        UUID,
    reason              VARCHAR(1000) NOT NULL,
    requested_by        UUID          NOT NULL,
    requested_at        TIMESTAMPTZ   NOT NULL,
    costed_by           UUID,
    costed_at           TIMESTAMPTZ,
    cost_valid_until    DATE,
    cost_note           VARCHAR(500),
    cost_rose           BOOLEAN,
    decided_by          UUID,
    decided_at          TIMESTAMPTZ,
    decision_note       VARCHAR(500),
    applied_route_id    UUID,
    withdrawn_by        UUID,
    withdrawn_at        TIMESTAMPTZ,
    withdraw_reason     VARCHAR(500),
    version             BIGINT        NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    created_by          VARCHAR(100),
    last_modified_at    TIMESTAMPTZ,
    last_modified_by    VARCHAR(100),
    CONSTRAINT pk_route_change_request PRIMARY KEY (id),
    CONSTRAINT ck_route_change_request_status CHECK (status IN ('REQUESTED', 'AWAITING_APPROVAL', 'APPLIED',
        'REJECTED', 'WITHDRAWN')),
    CONSTRAINT ck_route_change_request_reason CHECK (btrim(reason) <> ''),
    -- Costed: every status after the costing; a change withdrawn may have been costed or not.
    CONSTRAINT ck_route_change_request_costed CHECK (
        (costed_at IS NULL) = (costed_by IS NULL) AND (costed_at IS NULL) = (cost_valid_until IS NULL)
        AND (costed_at IS NULL) = (cost_rose IS NULL)
        AND (status NOT IN ('AWAITING_APPROVAL', 'APPLIED', 'REJECTED') OR costed_at IS NOT NULL)
        AND (status <> 'REQUESTED' OR costed_at IS NULL)
        AND (cost_note IS NULL OR (costed_at IS NOT NULL AND btrim(cost_note) <> ''))),
    CONSTRAINT ck_route_change_request_awaiting CHECK (status <> 'AWAITING_APPROVAL' OR cost_rose),
    -- Decided by the Sales Manager: a rejection, or an applied change whose cost rose; one applied with nothing risen
    -- has no decider.
    CONSTRAINT ck_route_change_request_decided CHECK (
        (decided_at IS NULL) = (decided_by IS NULL)
        AND (decided_at IS NOT NULL) = (status = 'REJECTED' OR (status = 'APPLIED' AND cost_rose IS TRUE))
        AND (decision_note IS NULL OR (decided_at IS NOT NULL AND btrim(decision_note) <> ''))),
    CONSTRAINT ck_route_change_request_four_eyes CHECK (decided_by IS NULL
        OR (decided_by <> requested_by AND decided_by IS DISTINCT FROM costed_by)),
    CONSTRAINT ck_route_change_request_applied CHECK ((status = 'APPLIED') = (applied_route_id IS NOT NULL)),
    CONSTRAINT ck_route_change_request_rose_needs_approval CHECK (status <> 'APPLIED' OR cost_rose = false
        OR decided_by IS NOT NULL),
    CONSTRAINT ck_route_change_request_withdrawn CHECK ((status = 'WITHDRAWN') = (withdrawn_at IS NOT NULL)
        AND (withdrawn_at IS NULL) = (withdrawn_by IS NULL)
        AND (withdrawn_at IS NULL) = (withdraw_reason IS NULL)
        AND (withdraw_reason IS NULL OR btrim(withdraw_reason) <> '')),
    -- One open change per pricing request.
    CONSTRAINT uk_route_change_request_open EXCLUDE USING btree (pricing_request_id WITH =)
        WHERE (status IN ('REQUESTED', 'AWAITING_APPROVAL')),
    CONSTRAINT fk_route_change_request_request FOREIGN KEY (pricing_request_id)
        REFERENCES ordering.pricing_request (id),
    CONSTRAINT fk_route_change_request_from_route FOREIGN KEY (from_route_id)
        REFERENCES ordering.pricing_request_route (id),
    CONSTRAINT fk_route_change_request_warehouse FOREIGN KEY (warehouse_id) REFERENCES warehouse.warehouse (id),
    CONSTRAINT fk_route_change_request_applied_route FOREIGN KEY (applied_route_id)
        REFERENCES ordering.pricing_request_route (id),
    CONSTRAINT fk_route_change_request_requested_by FOREIGN KEY (requested_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_route_change_request_costed_by FOREIGN KEY (costed_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_route_change_request_decided_by FOREIGN KEY (decided_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_route_change_request_withdrawn_by FOREIGN KEY (withdrawn_by) REFERENCES identity.app_user (id)
);
CREATE INDEX ix_route_change_request_request ON ordering.route_change_request (pricing_request_id, requested_at DESC);
CREATE INDEX ix_route_change_request_status ON ordering.route_change_request (status, requested_at DESC);
CREATE INDEX ix_route_change_request_from_route ON ordering.route_change_request (from_route_id);
CREATE INDEX ix_route_change_request_applied_route ON ordering.route_change_request (applied_route_id)
    WHERE applied_route_id IS NOT NULL;

COMMENT ON TABLE ordering.route_change_request IS 'Quote rework 18/12 (THIET-KE-BE §1.3): the coordinator''s request to change a costed pricing request''s route, costed by the Accountant, approved by the Sales Manager when a cost rose; applying it writes a new route version and the re-costed lines'' sheets.';
COMMENT ON COLUMN ordering.route_change_request.warehouse_id IS 'The warehouse asked for; NULL when the warehouse stays.';
COMMENT ON COLUMN ordering.route_change_request.cost_rose IS 'Whether any line''s proposed cost is above its current cost (tg_route_change_request_rose): the Sales Manager approves such a change.';

CREATE TABLE ordering.route_change_request_line (
    route_change_request_id  UUID          NOT NULL,
    pricing_request_line_id  UUID          NOT NULL,
    producer_id              UUID,
    current_unit_cost        NUMERIC(19,0),
    proposed_unit_cost       NUMERIC(19,0),
    CONSTRAINT pk_route_change_request_line PRIMARY KEY (route_change_request_id, pricing_request_line_id),
    CONSTRAINT ck_route_change_request_line_costs CHECK ((current_unit_cost IS NULL) = (proposed_unit_cost IS NULL)
        AND (current_unit_cost IS NULL OR current_unit_cost > 0) AND (proposed_unit_cost IS NULL OR proposed_unit_cost > 0)),
    CONSTRAINT fk_route_change_request_line_request FOREIGN KEY (route_change_request_id)
        REFERENCES ordering.route_change_request (id) ON DELETE CASCADE,
    CONSTRAINT fk_route_change_request_line_line FOREIGN KEY (pricing_request_line_id)
        REFERENCES ordering.pricing_request_line (id),
    CONSTRAINT fk_route_change_request_line_producer FOREIGN KEY (producer_id) REFERENCES ordering.producer (id)
);
CREATE INDEX ix_route_change_request_line_line ON ordering.route_change_request_line (pricing_request_line_id);
CREATE INDEX ix_route_change_request_line_producer ON ordering.route_change_request_line (producer_id)
    WHERE producer_id IS NOT NULL;

COMMENT ON TABLE ordering.route_change_request_line IS 'A line a route change touches: the producer asked for (NULL: unchanged, the warehouse changes) and, from the costing on, the line''s cost now and the cost proposed.';

ALTER TABLE ordering.pricing_request_route
    ADD CONSTRAINT fk_pricing_request_route_change FOREIGN KEY (route_change_request_id)
        REFERENCES ordering.route_change_request (id);
CREATE INDEX ix_pricing_request_route_change ON ordering.pricing_request_route (route_change_request_id)
    WHERE route_change_request_id IS NOT NULL;

CREATE TRIGGER tg_route_change_request_immutable BEFORE UPDATE ON ordering.route_change_request
    FOR EACH ROW EXECUTE FUNCTION platform.forbid_update_of('pricing_request_id', 'from_route_id', 'warehouse_id',
        'reason', 'requested_by', 'requested_at', 'costed_by', 'costed_at', 'cost_valid_until', 'cost_note',
        'cost_rose', 'decided_by', 'decided_at', 'decision_note', 'applied_route_id', 'withdrawn_by', 'withdrawn_at',
        'withdraw_reason');

-- Born REQUESTED; then only along the edges above. The route it changes is a route of its request; an applied change
-- names the CHANGE route version it wrote, of the same request.
CREATE FUNCTION ordering.enforce_route_change_request() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'REQUESTED' THEN
            RAISE EXCEPTION 'route change request %: it is born REQUESTED, not %', NEW.id, NEW.status
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_route_change_request_transition';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM ordering.pricing_request_route r
                        WHERE r.id = NEW.from_route_id AND r.pricing_request_id = NEW.pricing_request_id) THEN
            RAISE EXCEPTION 'route change request %: route % is not a route of its pricing request', NEW.id,
                NEW.from_route_id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_route_change_request_transition';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.status <> OLD.status AND NOT (
            (OLD.status = 'REQUESTED' AND NEW.status IN ('AWAITING_APPROVAL', 'APPLIED', 'WITHDRAWN'))
            OR (OLD.status = 'AWAITING_APPROVAL' AND NEW.status IN ('APPLIED', 'REJECTED', 'WITHDRAWN'))) THEN
        RAISE EXCEPTION 'route change request % cannot move from % to %', OLD.id, OLD.status, NEW.status
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_route_change_request_transition';
    END IF;
    IF NEW.applied_route_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM ordering.pricing_request_route r
             WHERE r.id = NEW.applied_route_id AND r.pricing_request_id = NEW.pricing_request_id
               AND r.cause = 'CHANGE' AND r.route_change_request_id = NEW.id) THEN
        RAISE EXCEPTION 'route change request %: route % is not the route version it wrote', NEW.id,
            NEW.applied_route_id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_route_change_request_transition';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_route_change_request_transition BEFORE INSERT OR UPDATE ON ordering.route_change_request
    FOR EACH ROW EXECUTE FUNCTION ordering.enforce_route_change_request();

-- A line is written with its change and names a line of the change's request; afterwards only its two costs go from
-- nothing to a value, once.
CREATE FUNCTION ordering.check_route_change_request_line() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    change_status VARCHAR(20);
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF EXISTS (SELECT 1 FROM ordering.route_change_request c WHERE c.id = OLD.route_change_request_id) THEN
            RAISE EXCEPTION 'route change request %: its lines leave only with it', OLD.route_change_request_id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_route_change_request_line_append';
        END IF;
        RETURN OLD;                                     -- cascading from its change
    END IF;
    IF TG_OP = 'INSERT' THEN
        SELECT c.status INTO change_status FROM ordering.route_change_request c WHERE c.id = NEW.route_change_request_id;
        IF change_status IS DISTINCT FROM 'REQUESTED' OR NEW.current_unit_cost IS NOT NULL THEN
            RAISE EXCEPTION 'route change request %: its lines are written with it, before any cost',
                NEW.route_change_request_id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_route_change_request_line_append';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM ordering.route_change_request c
                         JOIN ordering.pricing_request_line l ON l.pricing_request_id = c.pricing_request_id
                        WHERE c.id = NEW.route_change_request_id AND l.id = NEW.pricing_request_line_id) THEN
            RAISE EXCEPTION 'route change request %: line % is not a line of its pricing request',
                NEW.route_change_request_id, NEW.pricing_request_line_id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_route_change_request_line_append';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.route_change_request_id <> OLD.route_change_request_id
       OR NEW.pricing_request_line_id <> OLD.pricing_request_line_id
       OR NEW.producer_id IS DISTINCT FROM OLD.producer_id
       OR (OLD.current_unit_cost IS NOT NULL AND NEW.current_unit_cost IS DISTINCT FROM OLD.current_unit_cost)
       OR (OLD.proposed_unit_cost IS NOT NULL AND NEW.proposed_unit_cost IS DISTINCT FROM OLD.proposed_unit_cost) THEN
        RAISE EXCEPTION 'route change request %: a line changes only by its costs, set once', OLD.route_change_request_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_route_change_request_line_append';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_route_change_request_line_append BEFORE INSERT OR UPDATE OR DELETE
    ON ordering.route_change_request_line
    FOR EACH ROW EXECUTE FUNCTION ordering.check_route_change_request_line();

-- At commit, on the change: it changes something - the warehouse, or a line's producer - against the route it changes,
-- touches every line of its request when the warehouse changes, and, once costed, has every line costed and says
-- whether a cost rose as its lines say.
CREATE FUNCTION ordering.check_route_change_request_lines() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    from_warehouse UUID;
    changed_producers INTEGER;
    touched INTEGER;
    request_lines INTEGER;
    uncosted INTEGER;
    rose BOOLEAN;
BEGIN
    SELECT r.warehouse_id INTO from_warehouse FROM ordering.pricing_request_route r WHERE r.id = NEW.from_route_id;
    SELECT count(*) FILTER (WHERE cl.producer_id IS NOT NULL AND cl.producer_id IS DISTINCT FROM rl.producer_id),
           count(*), count(*) FILTER (WHERE cl.proposed_unit_cost IS NULL),
           coalesce(bool_or(cl.proposed_unit_cost > cl.current_unit_cost), false)
      INTO changed_producers, touched, uncosted, rose
      FROM ordering.route_change_request_line cl
      LEFT JOIN ordering.pricing_request_route_line rl
             ON rl.route_id = NEW.from_route_id AND rl.pricing_request_line_id = cl.pricing_request_line_id
     WHERE cl.route_change_request_id = NEW.id;
    IF NOT ((NEW.warehouse_id IS NOT NULL AND NEW.warehouse_id IS DISTINCT FROM from_warehouse)
            OR changed_producers > 0) THEN
        RAISE EXCEPTION 'route change request %: it changes neither the warehouse nor a producer', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_route_change_request_something_changes';
    END IF;
    IF NEW.warehouse_id IS NOT NULL AND NEW.warehouse_id IS DISTINCT FROM from_warehouse THEN
        SELECT count(*) INTO request_lines FROM ordering.pricing_request_line l
         WHERE l.pricing_request_id = NEW.pricing_request_id;
        IF touched <> request_lines THEN
            RAISE EXCEPTION 'route change request %: another warehouse re-costs every line (% of %)', NEW.id, touched,
                request_lines USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_route_change_request_something_changes';
        END IF;
    END IF;
    IF NEW.costed_at IS NOT NULL THEN
        IF uncosted > 0 THEN
            RAISE EXCEPTION 'route change request %: % line(s) not costed', NEW.id, uncosted
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_route_change_request_rose';
        END IF;
        IF NEW.cost_rose IS DISTINCT FROM rose THEN
            RAISE EXCEPTION 'route change request %: cost_rose is %, its lines say %', NEW.id, NEW.cost_rose, rose
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_route_change_request_rose';
        END IF;
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_route_change_request_something_changes AFTER INSERT OR UPDATE
    ON ordering.route_change_request DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    EXECUTE FUNCTION ordering.check_route_change_request_lines();
