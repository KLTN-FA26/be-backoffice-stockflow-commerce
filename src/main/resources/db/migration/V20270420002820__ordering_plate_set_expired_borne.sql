-- =============================================================================
-- ordering: the company bears the remake of expired plates only for a quote or order standing on them by their
-- keep-until day, named on the remake (SOAT-LUONG-A A2; SOAT-CODE-12 F3; LUONG-NGHIEP-VU table 4.3, line 289;
-- QUYET-DINH-16-12 C5). Module: order. Java says it first (PlateSet.requireExpiryBorne, PlateSetService.remake,
-- PlateUsageQuery.expiryStanding, which reads the function below - the one statement of the rule).
--
-- Plates made again because they wore out or passed their storage day are the customer's: the quote carries a plate
-- fee line, and only Sales waive it - a fee below the plates' cost the Sales Manager approves. Table 4.3 gives the
-- company one case: the plates expired after a quote was sent, or after the customer accepted it - a quote still
-- standing on these plates, or its order not yet in production. "Some quote of the SKU, once" was always met by the
-- very quote that made the plates (SOAT-CODE-12 F3), so the remake now names which quote or order it is borne for.
--
--   ordering.plate_set_keep_until(set)       PlateSet.keepUntil: none for plates made for every run, a method with no
--                                            idle limit or a set not made; else the later of (the last Vietnam day a
--                                            production order printed with it - or with a set built on it since it
--                                            was made - else the day it was made) + the method's idle months, and the
--                                            day it was extended to. The idle months are
--                                            product.print_methods.plate_idle_months, the column plate_set.method_code
--                                            references (fk_plate_set_method): an integrity read, like the plate
--                                            triggers' reads of product.customer_skus.
--   ordering.plate_set_expiry_standing(set, quote, order)
--                                            quote: SENT or ACCEPTED, a line of a SKU printing with the set (its own or
--                                            a live set built on it), sent on or before the keep-until day.
--                                            order: live, no production order of it started, never the order carrying
--                                            the set's making, a line of such a SKU, agreed on or before the keep-until
--                                            day (its quote sent then, else the order placed then). Vietnam days,
--                                            inclusive. False for a set with no keep-until day.
--   plate_set.borne_for_quote_id / borne_for_order_id
--                                            the quote or order named; written once, at birth.
--   ck_plate_set_expired_borne               a company-borne REMAKE_EXPIRED says why (note).
--   ck_plate_set_expiry_standing             it names exactly one quote or order; no other set names one.
--   tg_plate_set_expired_borne               at birth, the one named stands on the replaced set.
-- Existing rows: a company-borne REMAKE_EXPIRED with no note gets one saying the reason was not recorded. None names a
-- quote or order: a database built from the demo seed has no such remake (QD-1), and one that has is refused here
-- rather than kept unexplained.
-- =============================================================================

ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;
UPDATE ordering.plate_set SET note = 'Company-borne before SOAT-LUONG-A A2: no reason recorded', last_modified_by = 'flyway'
 WHERE company_borne AND cause = 'REMAKE_EXPIRED' AND note IS NULL;
ALTER TABLE ordering.plate_set ENABLE TRIGGER USER;

ALTER TABLE ordering.plate_set
    ADD COLUMN borne_for_quote_id UUID,
    ADD COLUMN borne_for_order_id UUID,
    ADD CONSTRAINT fk_plate_set_borne_for_quote FOREIGN KEY (borne_for_quote_id)
        REFERENCES ordering.quote (id) ON DELETE RESTRICT,
    ADD CONSTRAINT fk_plate_set_borne_for_order FOREIGN KEY (borne_for_order_id)
        REFERENCES ordering.customer_order (id) ON DELETE RESTRICT,
    ADD CONSTRAINT ck_plate_set_expired_borne
        CHECK (NOT (company_borne AND cause = 'REMAKE_EXPIRED') OR note IS NOT NULL),
    ADD CONSTRAINT ck_plate_set_expiry_standing
        CHECK (num_nonnulls(borne_for_quote_id, borne_for_order_id)
               = CASE WHEN company_borne AND cause = 'REMAKE_EXPIRED' THEN 1 ELSE 0 END);

COMMENT ON COLUMN ordering.plate_set.borne_for_quote_id IS 'SOAT-CODE-12 F3: a company-borne remake of expired plates - the quote (SENT or ACCEPTED by the keep-until day) the company bears it for. Written once.';
COMMENT ON COLUMN ordering.plate_set.borne_for_order_id IS 'SOAT-CODE-12 F3: a company-borne remake of expired plates - instead of a quote, the order (not yet in production, agreed by the keep-until day) the company bears it for. Written once.';

CREATE FUNCTION ordering.plate_set_keep_until(set_id uuid) RETURNS date
    LANGUAGE sql STABLE
    AS $$
    SELECT CASE
             WHEN s.plate_reuse = 'PER_RUN' OR m.plate_idle_months IS NULL OR s.status = 'NOT_MADE' THEN NULL
             WHEN coalesce(u.last_used, s.made_on) IS NULL THEN s.extended_until
             ELSE greatest((coalesce(u.last_used, s.made_on) + make_interval(months => m.plate_idle_months))::date,
                           s.extended_until)
           END
      FROM ordering.plate_set s
      JOIN product.print_methods m ON m.code = s.method_code
      LEFT JOIN LATERAL (
            SELECT max((o.production_started_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date) AS last_used
              FROM ordering.plate_set t
              JOIN ordering.production_order_line l ON l.plate_set_id = t.id
              JOIN ordering.production_order o ON o.id = l.production_order_id
             WHERE (t.id = s.id OR t.base_set_id = s.id)
               AND o.production_started_at IS NOT NULL AND o.status <> 'CANCELLED'
               AND (t.id = s.id OR (o.production_started_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date >= s.made_on)) u
        ON TRUE
     WHERE s.id = set_id
$$;

COMMENT ON FUNCTION ordering.plate_set_keep_until(uuid) IS 'PlateSet.keepUntil in SQL (PlateUsageQuery.USAGE for the last use): the Vietnam day a kept set in use is kept until; NULL when it has none. Change both or neither.';

CREATE FUNCTION ordering.plate_set_expiry_standing(set_id uuid, quote_id uuid, order_id uuid) RETURNS boolean
    LANGUAGE sql STABLE
    AS $$
    WITH kept AS (SELECT ordering.plate_set_keep_until(set_id) AS until),
         printing AS (
            SELECT p.sku FROM ordering.plate_set_sku p WHERE p.plate_set_id = set_id
            UNION
            SELECT p.sku FROM ordering.plate_set b JOIN ordering.plate_set_sku p ON p.plate_set_id = b.id
             WHERE b.base_set_id = set_id AND b.status <> 'RETIRED')
    SELECT coalesce((SELECT k.until IS NOT NULL FROM kept k), FALSE)
       AND num_nonnulls(quote_id, order_id) = 1
       AND (quote_id IS NULL OR EXISTS (
            SELECT 1 FROM ordering.quote q, kept k
             WHERE q.id = quote_id AND q.status IN ('SENT', 'ACCEPTED') AND q.sent_at IS NOT NULL
               AND (q.sent_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date <= k.until
               AND EXISTS (SELECT 1 FROM ordering.quote_line l JOIN printing p ON p.sku = l.sku
                            WHERE l.quote_id = q.id)))
       AND (order_id IS NULL OR EXISTS (
            SELECT 1 FROM ordering.customer_order o, kept k, ordering.plate_set s
             WHERE o.id = order_id AND s.id = set_id
               AND o.id IS DISTINCT FROM s.fee_order_id
               AND o.status NOT IN ('DELIVERED', 'RETURNED', 'REFUNDED', 'PARTIALLY_REFUNDED', 'COMPLETED', 'CANCELLED',
                                    'CLOSED')
               AND NOT EXISTS (SELECT 1 FROM ordering.production_order po
                                WHERE po.sales_order_id = o.id AND po.production_started_at IS NOT NULL
                                  AND po.status <> 'CANCELLED')
               AND EXISTS (SELECT 1 FROM ordering.order_line l JOIN printing p ON p.sku = l.sku
                            WHERE l.order_id = o.id)
               AND coalesce((SELECT min((q.sent_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date) FROM ordering.quote q
                              WHERE q.converted_order_id = o.id AND q.sent_at IS NOT NULL),
                            (o.created_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date) <= k.until))
$$;

COMMENT ON FUNCTION ordering.plate_set_expiry_standing(uuid, uuid, uuid) IS 'SOAT-LUONG-A A2, SOAT-CODE-12 F3: the quote (SENT or ACCEPTED, sent by the keep-until day) or the order (live, not yet in production, not the one carrying the making, agreed by the keep-until day) named stands on expired set set_id through a SKU printing with it. Read by PlateUsageQuery.expiryStanding and tg_plate_set_expired_borne.';

CREATE FUNCTION ordering.check_plate_set_expired_borne() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NOT ordering.plate_set_expiry_standing(NEW.based_on_set_id, NEW.borne_for_quote_id, NEW.borne_for_order_id) THEN
        RAISE EXCEPTION 'plate set %: the company bears a remake of expired plates only for the quote or order named, standing on them by their keep-until day % (the customer pays; a waiver is the Sales Manager''s)',
            NEW.id, ordering.plate_set_keep_until(NEW.based_on_set_id)
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_expired_borne';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_plate_set_expired_borne BEFORE INSERT ON ordering.plate_set
    FOR EACH ROW WHEN (NEW.company_borne AND NEW.cause = 'REMAKE_EXPIRED')
    EXECUTE FUNCTION ordering.check_plate_set_expired_borne();

COMMENT ON CONSTRAINT ck_plate_set_expired_borne ON ordering.plate_set IS 'SOAT-LUONG-A A2: the company bears expired plates made again only with a reason recorded.';
COMMENT ON CONSTRAINT ck_plate_set_expiry_standing ON ordering.plate_set IS 'SOAT-CODE-12 F3: a company-borne remake of expired plates names exactly one quote or order it is borne for (tg_plate_set_expired_borne checks it stands on the plates); no other set names one.';
