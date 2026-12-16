-- =============================================================================
-- ordering: the company bears an expired set's remake only for a quote agreed by the set's keep-until day - in the
-- database too (SOAT-LUONG-A A2, review round 2). Module: order.
--
-- V20270420002820 checked a standing quote "sent by now": the keep-until day was Java's alone. It is stated here the
-- way the aggregate works it out, so both refuse the same rows:
--
--   ordering.plate_set_keep_until(set)   PlateSet.keepUntil: none for plates made for every run, a method with no idle
--                                        limit or a set not made; else the later of (the last Vietnam day a production
--                                        order printed with it - or with a set built on it since it was made - else
--                                        the day it was made) + the method's idle months, and the day it was extended
--                                        to. The idle months are product.print_methods.plate_idle_months, the column
--                                        plate_set.method_code already references (fk_plate_set_method): an integrity
--                                        read, like the plate triggers' reads of product.customer_skus.
--   tg_plate_set_expired_borne           a company-borne REMAKE_EXPIRED needs a quote (SENT, ACCEPTED or CONVERTED)
--                                        of a SKU of the set it replaces, sent on or before that set's keep-until day
--                                        (Vietnam day, inclusive - PlateUsageQuery.quoteAgreedBy); a set with no
--                                        keep-until day never qualifies.
-- =============================================================================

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

CREATE OR REPLACE FUNCTION ordering.check_plate_set_expired_borne() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    keep_until date := ordering.plate_set_keep_until(NEW.based_on_set_id);
BEGIN
    IF keep_until IS NULL OR NOT EXISTS (
            SELECT 1 FROM ordering.quote q
              JOIN ordering.quote_line l ON l.quote_id = q.id
              JOIN ordering.plate_set_sku p ON p.sku = l.sku AND p.plate_set_id = NEW.based_on_set_id
             WHERE q.status IN ('SENT', 'ACCEPTED', 'CONVERTED') AND q.sent_at IS NOT NULL
               AND (q.sent_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date <= keep_until) THEN
        RAISE EXCEPTION 'plate set %: the company bears a remake of expired plates only for a quote agreed by their keep-until day % (the customer pays; a waiver is the Sales Manager''s)',
            NEW.id, keep_until USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_expired_borne';
    END IF;
    RETURN NEW;
END
$$;

COMMENT ON FUNCTION ordering.check_plate_set_expired_borne() IS 'SOAT-LUONG-A A2: a company-borne REMAKE_EXPIRED needs a standing quote of a SKU of the replaced set sent on or before its keep-until day (ordering.plate_set_keep_until, Vietnam day, inclusive).';
