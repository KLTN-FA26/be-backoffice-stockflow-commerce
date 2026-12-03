-- A descriptive attribute's value belongs to a variant (quy cách), not to its product (owner decision 2026-12-04,
-- kltn-docs 13 chốt lại 2026-12-04): two variants of one cup differ in what they say of themselves (paper weight,
-- coating), and the storefront shows each variant's own page. The product still declares WHICH descriptive attributes
-- it has (product.product_attributes, role DESCRIPTIVE); the values move here, one set per variant.
--
-- Every value a product held is copied to each of its variants, then the product-level table is dropped. The rules of
-- check_descriptive_value hold unchanged, scoped to the variant, plus the one the old table never needed: the value's
-- variant and its declared attribute belong to the same product.

CREATE TABLE product.variant_descriptive_values (
    id                   uuid          NOT NULL,
    variant_id           uuid          NOT NULL,
    product_attribute_id uuid          NOT NULL,
    attribute_value_id   uuid,
    value_text           text,
    value_number         numeric(18,4),
    value_boolean        boolean,
    version              bigint        DEFAULT 0 NOT NULL,
    created_at           timestamp with time zone DEFAULT now() NOT NULL,
    created_by           character varying(100),
    last_modified_at     timestamp with time zone,
    last_modified_by     character varying(100),
    CONSTRAINT pk_variant_descriptive_values PRIMARY KEY (id),
    CONSTRAINT ck_variant_descriptive_values_one
        CHECK (num_nonnulls(attribute_value_id, value_text, value_number, value_boolean) = 1),
    CONSTRAINT uk_variant_descriptive_values_pair UNIQUE (variant_id, product_attribute_id, attribute_value_id),
    CONSTRAINT fk_variant_descriptive_values_variant FOREIGN KEY (variant_id)
        REFERENCES product.variants(id) ON DELETE CASCADE,
    CONSTRAINT fk_variant_descriptive_values_attr FOREIGN KEY (product_attribute_id)
        REFERENCES product.product_attributes(id) ON DELETE CASCADE,
    CONSTRAINT fk_variant_descriptive_values_value FOREIGN KEY (attribute_value_id)
        REFERENCES product.attribute_values(id) ON DELETE RESTRICT
);

CREATE UNIQUE INDEX uk_variant_descriptive_values_scalar
    ON product.variant_descriptive_values (variant_id, product_attribute_id) WHERE attribute_value_id IS NULL;
CREATE INDEX ix_variant_descriptive_values_attr ON product.variant_descriptive_values (product_attribute_id);
CREATE INDEX ix_variant_descriptive_values_value ON product.variant_descriptive_values (attribute_value_id);

CREATE OR REPLACE FUNCTION product.check_descriptive_value() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    pa        product.product_attributes%ROWTYPE;
    data_type TEXT;
BEGIN
    SELECT * INTO pa FROM product.product_attributes WHERE id = NEW.product_attribute_id;
    SELECT a.data_type INTO data_type FROM product.attributes a WHERE a.id = pa.attribute_id;

    IF pa.role <> 'DESCRIPTIVE' THEN
        RAISE EXCEPTION 'descriptive values exist only for DESCRIPTIVE attributes'
            USING ERRCODE = 'check_violation';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM product.variants v WHERE v.id = NEW.variant_id AND v.product_id = pa.product_id) THEN
        RAISE EXCEPTION 'a variant takes values only of its own product''s descriptive attributes'
            USING ERRCODE = 'check_violation';
    END IF;

    IF data_type IN ('SELECT', 'MULTISELECT', 'COLOR') THEN
        IF NEW.attribute_value_id IS NULL OR NOT EXISTS (
            SELECT 1 FROM product.attribute_values v
             WHERE v.id = NEW.attribute_value_id AND v.attribute_id = pa.attribute_id) THEN
            RAISE EXCEPTION 'a % attribute takes a value of its own dictionary', data_type
                USING ERRCODE = 'check_violation';
        END IF;
        IF data_type <> 'MULTISELECT' AND EXISTS (
            SELECT 1 FROM product.variant_descriptive_values d
             WHERE d.variant_id = NEW.variant_id AND d.product_attribute_id = NEW.product_attribute_id
               AND d.id <> NEW.id) THEN
            RAISE EXCEPTION 'a % attribute holds one value; only MULTISELECT holds several', data_type
                USING ERRCODE = 'check_violation';
        END IF;
    ELSIF (data_type = 'TEXT' AND NEW.value_text IS NULL)
       OR (data_type = 'NUMBER' AND NEW.value_number IS NULL)
       OR (data_type = 'BOOLEAN' AND NEW.value_boolean IS NULL) THEN
        RAISE EXCEPTION 'a % attribute takes its value in the matching value_* column', data_type
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_variant_descriptive_values_check BEFORE INSERT OR UPDATE ON product.variant_descriptive_values
    FOR EACH ROW EXECUTE FUNCTION product.check_descriptive_value();

-- Each variant of a product gets its own copy of the product's values.
INSERT INTO product.variant_descriptive_values (id, variant_id, product_attribute_id, attribute_value_id, value_text,
                                               value_number, value_boolean, created_at, created_by)
SELECT gen_random_uuid(), v.id, d.product_attribute_id, d.attribute_value_id, d.value_text, d.value_number,
       d.value_boolean, d.created_at, d.created_by
  FROM product.product_descriptive_values d
  JOIN product.product_attributes pa ON pa.id = d.product_attribute_id
  JOIN product.variants v ON v.product_id = pa.product_id;

DROP TABLE product.product_descriptive_values;

-- Its message named the dropped table.
CREATE OR REPLACE FUNCTION product.check_product_attribute_option() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    pa product.product_attributes%ROWTYPE;
BEGIN
    SELECT * INTO pa FROM product.product_attributes WHERE id = NEW.product_attribute_id;
    IF pa.role <> 'VARIANT_AXIS' THEN
        RAISE EXCEPTION 'options exist only for VARIANT_AXIS attributes; use variant_descriptive_values'
            USING ERRCODE = 'check_violation';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM product.attribute_values v
                    WHERE v.id = NEW.attribute_value_id AND v.attribute_id = pa.attribute_id) THEN
        RAISE EXCEPTION 'attribute value % does not belong to the attribute of this axis', NEW.attribute_value_id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
