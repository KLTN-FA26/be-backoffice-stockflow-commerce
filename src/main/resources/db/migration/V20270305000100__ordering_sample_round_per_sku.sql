-- =============================================================================
-- Print sample rounds approved per SKU (owner decision 2026-12-03, kltn-docs 17 §4.3 step 9, BR-24; 13 BR-13; D137).
--
-- Until now a round belonged to the whole production order: its photos were not tied to a SKU and the customer gave
-- one answer for the round. A production order is one per delivery batch and may print several SKUs, so:
--   - production_order_sample_round_line: the production-order lines (SKUs) a round shows, each answered once by the
--     customer - APPROVED, or REPRINT_REQUESTED with a note. Round 1 shows every line of the order; round N+1 exactly
--     the lines sent back in round N. A line is answered only once the round shows a photo or video of it.
--   - production_order_sample_media.production_order_line_id: the line a photo or video shows, required from now on.
--   - the round's own result stays, derived: set when every line is answered, APPROVED when all are, else
--     REPRINT_REQUESTED (reports and the earlier consumers read it as before).
--   - mass printing (IN_PRODUCTION) needs every line of the order approved in some round.
--   - last_reminded_on: the day the customer was last reminded of a round still waiting (once per day per round).
--
-- Rows already there (legacy): every round gets every line of its production order, with the round's answer copied
-- to each (a reprint note too). Their photos stay with no line ("chung": they show the whole round) and count as
-- showing every line of that round - except on a single-line order, where they are attached to that line. A NULL line
-- is refused for every photo added from now on (tg_production_order_sample_media), so it can only be a legacy row.
-- The table and its rows are written first and its triggers created after, so the backfill is not judged by the rules
-- for new answers (the customer's own account, a pending production order).
-- =============================================================================

CREATE TABLE ordering.production_order_sample_round_line (
    sample_round_id          uuid         NOT NULL,
    production_order_line_id uuid         NOT NULL,
    result                   varchar(20),
    customer_note            varchar(500),
    answered_by              uuid,
    answered_at              timestamptz,
    CONSTRAINT pk_production_order_sample_round_line PRIMARY KEY (sample_round_id, production_order_line_id),
    CONSTRAINT fk_production_order_sample_round_line_round FOREIGN KEY (sample_round_id)
        REFERENCES ordering.production_order_sample_round (id),
    CONSTRAINT fk_production_order_sample_round_line_line FOREIGN KEY (production_order_line_id)
        REFERENCES ordering.production_order_line (id),
    CONSTRAINT fk_production_order_sample_round_line_answered_by FOREIGN KEY (answered_by)
        REFERENCES identity.app_user (id),
    CONSTRAINT ck_production_order_sample_round_line_result
        CHECK (result IS NULL OR result IN ('APPROVED', 'REPRINT_REQUESTED')),
    CONSTRAINT ck_production_order_sample_round_line_answered
        CHECK ((result IS NULL) = (answered_at IS NULL) AND (result IS NULL) = (answered_by IS NULL)),
    CONSTRAINT ck_production_order_sample_round_line_note
        CHECK (COALESCE(result = 'REPRINT_REQUESTED', false) = (customer_note IS NOT NULL)
               AND (customer_note IS NULL OR btrim(customer_note) <> ''))
);

CREATE INDEX ix_production_order_sample_round_line_line
    ON ordering.production_order_sample_round_line (production_order_line_id);

COMMENT ON TABLE ordering.production_order_sample_round_line IS 'The SKUs (production-order lines) a print sample round shows, each answered once by the customer (owner decision 2026-12-03; 17 §4.3 step 9, BR-24; 13 BR-13).';

INSERT INTO ordering.production_order_sample_round_line (sample_round_id, production_order_line_id, result,
                                                         customer_note, answered_by, answered_at)
SELECT r.id, l.id, r.result, CASE WHEN r.result = 'REPRINT_REQUESTED' THEN r.customer_note END, r.answered_by,
       r.answered_at
  FROM ordering.production_order_sample_round r
  JOIN ordering.production_order_line l ON l.production_order_id = r.production_order_id;

ALTER TABLE ordering.production_order_sample_media ADD COLUMN production_order_line_id uuid;
ALTER TABLE ordering.production_order_sample_media
    ADD CONSTRAINT fk_production_order_sample_media_line FOREIGN KEY (production_order_line_id)
        REFERENCES ordering.production_order_line (id);
CREATE INDEX ix_production_order_sample_media_line
    ON ordering.production_order_sample_media (production_order_line_id);
COMMENT ON COLUMN ordering.production_order_sample_media.production_order_line_id IS 'The SKU (production-order line) the photo or video shows; NULL only on photos uploaded before V20270305000100, which show the whole round.';

-- A legacy photo of a single-line order shows that line: attached to it (the media trigger keeps rows as uploaded).
ALTER TABLE ordering.production_order_sample_media DISABLE TRIGGER tg_production_order_sample_media;
UPDATE ordering.production_order_sample_media m
   SET production_order_line_id = single.line_id
  FROM ordering.production_order_sample_round r
  JOIN (SELECT production_order_id, min(id::text)::uuid AS line_id
          FROM ordering.production_order_line GROUP BY production_order_id HAVING count(*) = 1) single
    ON single.production_order_id = r.production_order_id
 WHERE r.id = m.sample_round_id;
ALTER TABLE ordering.production_order_sample_media ENABLE TRIGGER tg_production_order_sample_media;

ALTER TABLE ordering.production_order_sample_round ADD COLUMN last_reminded_on date;
COMMENT ON COLUMN ordering.production_order_sample_round.last_reminded_on IS 'The day the customer was last reminded of the round while it waited (once per day per round).';

-- ---- a round's lines ------------------------------------------------------------------------------------------------

CREATE FUNCTION ordering.check_production_order_sample_round_line() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    rnd   RECORD;
    po    RECORD;
    owner UUID;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'sample round %: its SKUs are kept', OLD.sample_round_id USING ERRCODE = 'check_violation';
    END IF;
    SELECT r.production_order_id, r.round_no, r.result INTO rnd
      FROM ordering.production_order_sample_round r WHERE r.id = NEW.sample_round_id;
    SELECT p.code, p.status, p.customer_id INTO po FROM ordering.production_order p WHERE p.id = rnd.production_order_id;
    IF TG_OP = 'INSERT' THEN
        IF NOT EXISTS (SELECT 1 FROM ordering.production_order_line l
                        WHERE l.id = NEW.production_order_line_id AND l.production_order_id = rnd.production_order_id) THEN
            RAISE EXCEPTION 'production order %: a sample round shows lines of its own production order', po.code
                USING ERRCODE = 'check_violation';
        END IF;
        IF rnd.result IS NOT NULL OR NEW.result IS NOT NULL THEN
            RAISE EXCEPTION 'production order %: a SKU joins a round waiting for the customer, unanswered', po.code
                USING ERRCODE = 'check_violation';
        END IF;
        IF rnd.round_no > 1 AND NOT EXISTS (
                SELECT 1 FROM ordering.production_order_sample_round_line pl
                  JOIN ordering.production_order_sample_round pr ON pr.id = pl.sample_round_id
                 WHERE pr.production_order_id = rnd.production_order_id AND pr.round_no = rnd.round_no - 1
                   AND pl.production_order_line_id = NEW.production_order_line_id
                   AND pl.result = 'REPRINT_REQUESTED') THEN
            RAISE EXCEPTION 'production order %: round % shows only the SKUs sent back in the round before', po.code,
                rnd.round_no USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.sample_round_id IS DISTINCT FROM OLD.sample_round_id
        OR NEW.production_order_line_id IS DISTINCT FROM OLD.production_order_line_id THEN
        RAISE EXCEPTION 'production order %: which SKU a round shows does not change', po.code
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.result IS NOT NULL THEN
        IF NEW.result IS DISTINCT FROM OLD.result OR NEW.customer_note IS DISTINCT FROM OLD.customer_note
            OR NEW.answered_by IS DISTINCT FROM OLD.answered_by OR NEW.answered_at IS DISTINCT FROM OLD.answered_at THEN
            RAISE EXCEPTION 'production order %: a SKU of a sample round is answered once (13 BR-13)', po.code
                USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.result IS NOT NULL THEN
        IF po.status <> 'SAMPLE_PENDING' THEN
            RAISE EXCEPTION 'production order %: its sample is answered while it is pending (13 BR-13)', po.code
                USING ERRCODE = 'check_violation';
        END IF;
        SELECT c.user_id INTO owner FROM customer.customer c WHERE c.id = po.customer_id;
        IF owner IS NULL OR NEW.answered_by IS DISTINCT FROM owner THEN
            RAISE EXCEPTION 'production order %: its sample is answered by the customer who owns it (13 BR-13)',
                po.code USING ERRCODE = 'check_violation';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM ordering.production_order_sample_media m
                        WHERE m.sample_round_id = NEW.sample_round_id
                          AND (m.production_order_line_id = NEW.production_order_line_id
                               OR m.production_order_line_id IS NULL)) THEN
            RAISE EXCEPTION 'production order %: a SKU is answered once the round shows a photo or video of it',
                po.code USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER tg_production_order_sample_round_line BEFORE INSERT OR DELETE OR UPDATE
    ON ordering.production_order_sample_round_line FOR EACH ROW
    EXECUTE FUNCTION ordering.check_production_order_sample_round_line();

-- At commit: round 1 shows every line of its order, a later round exactly those sent back in the round before.
CREATE FUNCTION ordering.check_production_order_sample_round_lines() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    expected uuid[];
    shown    uuid[];
BEGIN
    IF NEW.round_no = 1 THEN
        SELECT coalesce(array_agg(l.id ORDER BY l.id), '{}') INTO expected
          FROM ordering.production_order_line l WHERE l.production_order_id = NEW.production_order_id;
    ELSE
        SELECT coalesce(array_agg(pl.production_order_line_id ORDER BY pl.production_order_line_id), '{}') INTO expected
          FROM ordering.production_order_sample_round_line pl
          JOIN ordering.production_order_sample_round pr ON pr.id = pl.sample_round_id
         WHERE pr.production_order_id = NEW.production_order_id AND pr.round_no = NEW.round_no - 1
           AND pl.result = 'REPRINT_REQUESTED';
    END IF;
    SELECT coalesce(array_agg(rl.production_order_line_id ORDER BY rl.production_order_line_id), '{}') INTO shown
      FROM ordering.production_order_sample_round_line rl WHERE rl.sample_round_id = NEW.id;
    IF cardinality(shown) = 0 OR shown <> expected THEN
        RAISE EXCEPTION 'sample round %: round 1 shows every SKU of its order, a later one exactly those sent back',
            NEW.id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER tg_production_order_sample_round_lines AFTER INSERT
    ON ordering.production_order_sample_round DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    EXECUTE FUNCTION ordering.check_production_order_sample_round_lines();

-- ---- photos and videos: each shows a SKU of its round still waiting -------------------------------------------------

CREATE OR REPLACE FUNCTION ordering.check_production_order_sample_media() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    answered TEXT;
    po_status TEXT;
    line_result TEXT;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'sample media %: kept as uploaded', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    SELECT r.result, p.status INTO answered, po_status
      FROM ordering.production_order_sample_round r JOIN ordering.production_order p ON p.id = r.production_order_id
     WHERE r.id = NEW.sample_round_id;
    -- Round 1's photos come with it, while the production order is still ACCEPTED; later ones while it is pending.
    IF po_status NOT IN ('ACCEPTED', 'SAMPLE_PENDING') THEN
        RAISE EXCEPTION 'sample round %: photos and videos are added while its sample is pending', NEW.sample_round_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF answered IS NOT NULL THEN
        RAISE EXCEPTION 'sample round %: answered, its photos and videos are those the customer saw',
            NEW.sample_round_id USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.production_order_line_id IS NULL THEN
        RAISE EXCEPTION 'sample round %: a photo or video names the SKU it shows', NEW.sample_round_id
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT rl.result INTO line_result FROM ordering.production_order_sample_round_line rl
     WHERE rl.sample_round_id = NEW.sample_round_id AND rl.production_order_line_id = NEW.production_order_line_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'sample round %: a photo or video shows a SKU of the round', NEW.sample_round_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF line_result IS NOT NULL THEN
        RAISE EXCEPTION 'sample round %: the SKU is answered, its photos and videos are those the customer saw',
            NEW.sample_round_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

-- ---- the round: its result is its SKUs' -----------------------------------------------------------------------------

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
            RAISE EXCEPTION 'production order %: round 1 is uploaded once the producer accepted it (17 §5.3)', po.code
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

-- ---- the production order: mass printing once every SKU is approved ------------------------------------------------

CREATE OR REPLACE FUNCTION ordering.check_production_order_sample() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NEW.status IS NOT DISTINCT FROM OLD.status THEN
        RETURN NEW;
    END IF;
    IF NEW.status = 'SAMPLE_PENDING' AND NOT EXISTS (SELECT 1 FROM ordering.production_order_sample_round r
                                                      WHERE r.production_order_id = NEW.id AND r.round_no = 1) THEN
        RAISE EXCEPTION 'production order %: its sample is pending once round 1 is uploaded (17 §4.3 step 9)', NEW.code
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.status = 'IN_PRODUCTION' AND NEW.sample_approval_required THEN
        IF OLD.status <> 'SAMPLE_PENDING' THEN
            RAISE EXCEPTION 'production order %: with a print sample to approve, mass printing starts when the customer approves it (BR-24)',
                NEW.code USING ERRCODE = 'check_violation';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM ordering.production_order_sample_round r
                        WHERE r.production_order_id = NEW.id AND r.result = 'APPROVED') THEN
            RAISE EXCEPTION 'production order %: no round of its print sample is approved (BR-24)', NEW.code
                USING ERRCODE = 'check_violation';
        END IF;
        IF EXISTS (SELECT 1 FROM ordering.production_order_line l
                    WHERE l.production_order_id = NEW.id
                      AND NOT EXISTS (SELECT 1 FROM ordering.production_order_sample_round_line rl
                                       WHERE rl.production_order_line_id = l.id AND rl.result = 'APPROVED')) THEN
            RAISE EXCEPTION 'production order %: mass printing starts once every SKU of its sample is approved (BR-24)',
                NEW.code USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
