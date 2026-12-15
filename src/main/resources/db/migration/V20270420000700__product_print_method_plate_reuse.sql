-- =============================================================================
-- product: how a print method's plates live (quote rework 2026-12-15, KE-HOACH 3.11.2; THIET-KE-DU-LIEU c.12, migration
-- 7b). Module: product.
--
-- A plate set (ordering.plate_set, the next migration) is either kept to print again (REUSABLE: flexo plates, dry offset
-- plates) or made again for every run (PER_RUN: screens are washed after the job, offset plates are rarely kept). A
-- REUSABLE method may limit how long a set is kept after its last production (plate_idle_months) and how many pieces it
-- prints (plate_life_units); either NULL = no such limit, the set lasts until someone marks it worn. A PER_RUN method has
-- neither: it never expires.
--
-- Read when a plate set is read: a change applies to every set of the method at once, as a company rule does (c.12). Not
-- print rules: not part of the fingerprint nor of a snapshot's frozen print_rule, so a change never makes a rendered
-- file stale. Edited by the Production Coordinator through PUT /print-methods/{id}, written to print_rule_changes with
-- the rest of the method.
--
-- Stated twice (CLAUDE.md §7): PrintMethodSpec refuses what the two CHECKs refuse.
--
-- Seed (P15, suggestions from the survey, edited on the screen): FLEXO REUSABLE / 18 months / no piece limit;
-- DRY_OFFSET REUSABLE / no limit; SCREEN and OFFSET PER_RUN. Configuration, not demo data, like the seed it completes
-- (V20270410000200); no print_rule_changes row, for the reason that seed gives.
-- =============================================================================

ALTER TABLE product.print_methods
    ADD COLUMN plate_reuse       varchar(16) NOT NULL DEFAULT 'REUSABLE',
    ADD COLUMN plate_idle_months smallint,
    ADD COLUMN plate_life_units  bigint,
    ADD CONSTRAINT ck_print_methods_plate_reuse CHECK (plate_reuse IN ('REUSABLE', 'PER_RUN')),
    ADD CONSTRAINT ck_print_methods_plate_limits CHECK (
        (plate_idle_months IS NULL OR plate_idle_months BETWEEN 1 AND 120)
        AND (plate_life_units IS NULL OR plate_life_units >= 1)
        AND (plate_reuse = 'REUSABLE' OR (plate_idle_months IS NULL AND plate_life_units IS NULL)));

-- Every row has its value now; a new method states it (PrintMethodService defaults to REUSABLE with no limit).
ALTER TABLE product.print_methods ALTER COLUMN plate_reuse DROP DEFAULT;

COMMENT ON COLUMN product.print_methods.plate_reuse IS 'REUSABLE: a plate set is kept to print again; PER_RUN: plates are made for every run, a set never expires.';
COMMENT ON COLUMN product.print_methods.plate_idle_months IS 'REUSABLE only: months a set is kept after its last production, 1-120; NULL = no limit.';
COMMENT ON COLUMN product.print_methods.plate_life_units IS 'REUSABLE only: pieces a set prints before it is worn out, >= 1; NULL = no limit.';

UPDATE product.print_methods m
   SET plate_reuse       = v.plate_reuse,
       plate_idle_months = v.plate_idle_months
  FROM (VALUES ('FLEXO',      'REUSABLE', 18::smallint),
               ('DRY_OFFSET', 'REUSABLE', NULL::smallint),
               ('SCREEN',     'PER_RUN',  NULL::smallint),
               ('OFFSET',     'PER_RUN',  NULL::smallint)) AS v (code, plate_reuse, plate_idle_months)
 WHERE m.code = v.code;
