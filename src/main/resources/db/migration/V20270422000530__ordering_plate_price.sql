-- =============================================================================
-- The plate price list, kept by the Sales Manager (owner decision 2026-12-23). Module: order.
--
-- A plate set costs what the list says one plate costs, times the plates made. The price is by print method
-- (print_product_type_id NULL: every print product type), and may be set for one print product type of a method too:
-- that row then wins over the general one. A NULL type is a value of its own, so the unique index reads it as one.
--
-- Each create, change and removal is one row of plate_price_change, append-only; that log names the method and the type
-- itself and has no key to the price, so a removed price keeps its history. No price is seeded: the owner has not set
-- any (the demo ones are in db/demo).
-- =============================================================================

CREATE TABLE ordering.plate_price (
    id                    UUID          NOT NULL,
    method_code           VARCHAR(32)   NOT NULL,
    print_product_type_id UUID,
    unit_price            NUMERIC(19,0) NOT NULL,
    updated_by            UUID          NOT NULL,
    version               BIGINT        NOT NULL DEFAULT 0,
    created_at            TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    created_by            VARCHAR(100),
    last_modified_at      TIMESTAMPTZ,
    last_modified_by      VARCHAR(100),
    CONSTRAINT pk_plate_price PRIMARY KEY (id),
    -- The ceiling keeps 99 plates of it well inside plate_set.cost.
    CONSTRAINT ck_plate_price_unit_price CHECK (unit_price > 0 AND unit_price <= 1000000000000),
    CONSTRAINT fk_plate_price_method FOREIGN KEY (method_code)
        REFERENCES product.print_methods (code) ON DELETE RESTRICT,
    CONSTRAINT fk_plate_price_type FOREIGN KEY (print_product_type_id)
        REFERENCES product.print_product_types (id) ON DELETE RESTRICT,
    CONSTRAINT fk_plate_price_updated_by FOREIGN KEY (updated_by) REFERENCES identity.app_user (id)
);
CREATE UNIQUE INDEX uk_plate_price_key ON ordering.plate_price
    (method_code, COALESCE(print_product_type_id, '00000000-0000-0000-0000-000000000000'::uuid));
CREATE INDEX ix_plate_price_type ON ordering.plate_price (print_product_type_id);

-- platform.forbid_update_of lets a NULL become a value, which would turn a general price into one type's.
CREATE FUNCTION ordering.check_plate_price_key() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NEW.method_code IS DISTINCT FROM OLD.method_code
       OR NEW.print_product_type_id IS DISTINCT FROM OLD.print_product_type_id THEN
        RAISE EXCEPTION 'plate price %: what it is for never changes', OLD.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_price_key_frozen';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER tg_plate_price_key_frozen BEFORE UPDATE ON ordering.plate_price
    FOR EACH ROW EXECUTE FUNCTION ordering.check_plate_price_key();

COMMENT ON TABLE ordering.plate_price IS 'The price of ONE printing plate by print method, for every print product type (NULL) or for one, which wins over the general row. Kept by the Sales Manager (sales-plate-prices:UPDATE); a plate set born later costs it times its plates.';
COMMENT ON COLUMN ordering.plate_price.unit_price IS 'Whole dong excl. VAT for one plate, above 0; no price is no row, never 0.';

CREATE TABLE ordering.plate_price_change (
    id                    UUID          NOT NULL,
    plate_price_id        UUID          NOT NULL,
    action                VARCHAR(8)    NOT NULL,
    method_code           VARCHAR(32)   NOT NULL,
    print_product_type_id UUID,
    unit_price_before     NUMERIC(19,0),
    unit_price_after      NUMERIC(19,0),
    note                  VARCHAR(500),
    changed_by            UUID          NOT NULL,
    changed_at            TIMESTAMPTZ   NOT NULL,
    created_at            TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_plate_price_change PRIMARY KEY (id),
    CONSTRAINT ck_plate_price_change_action CHECK (action IN ('CREATE', 'UPDATE', 'DELETE')),
    CONSTRAINT ck_plate_price_change_shape CHECK (
        (action = 'CREATE' AND unit_price_before IS NULL AND unit_price_after IS NOT NULL)
        OR (action = 'DELETE' AND unit_price_before IS NOT NULL AND unit_price_after IS NULL)
        OR (action = 'UPDATE' AND unit_price_before IS NOT NULL AND unit_price_after IS NOT NULL
            AND unit_price_before <> unit_price_after)),
    CONSTRAINT ck_plate_price_change_values CHECK ((unit_price_before IS NULL OR unit_price_before > 0)
        AND (unit_price_after IS NULL OR unit_price_after > 0)),
    CONSTRAINT ck_plate_price_change_note CHECK (note IS NULL OR btrim(note) <> ''),
    CONSTRAINT fk_plate_price_change_method FOREIGN KEY (method_code)
        REFERENCES product.print_methods (code) ON DELETE RESTRICT,
    CONSTRAINT fk_plate_price_change_type FOREIGN KEY (print_product_type_id)
        REFERENCES product.print_product_types (id) ON DELETE RESTRICT,
    CONSTRAINT fk_plate_price_change_by FOREIGN KEY (changed_by) REFERENCES identity.app_user (id)
);
CREATE INDEX ix_plate_price_change_at ON ordering.plate_price_change (changed_at DESC, id DESC);
CREATE INDEX ix_plate_price_change_method ON ordering.plate_price_change (method_code, changed_at DESC);
CREATE TRIGGER tg_plate_price_change_append_only BEFORE DELETE OR UPDATE
    ON ordering.plate_price_change FOR EACH ROW EXECUTE FUNCTION platform.append_only();

COMMENT ON TABLE ordering.plate_price_change IS 'Every create, change and removal of a plate price, with who and why. No key to the price row, so a removed price keeps its history. Append-only.';
