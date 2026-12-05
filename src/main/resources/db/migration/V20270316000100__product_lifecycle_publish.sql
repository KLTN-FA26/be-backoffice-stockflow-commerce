-- =============================================================================
-- The product lifecycle without approval (kltn-docs 01 §5, 13 BR-19, 12 BR-02; chốt lại 2026-12-04, vòng đời mới).
--
-- A product is DRAFT, PUBLISHED, UNPUBLISHED or DISCONTINUED. Submitting, approving, rejecting, the four-eyes rule on
-- approval, suspending and resuming are gone: a DRAFT is published straight away, a PUBLISHED product is unpublished
-- with a reason and republished, and any of the three is discontinued. A variant is DRAFT, PUBLISHED, UNPUBLISHED or
-- OBSOLETE: PUBLISHED replaces both ACTIVE and the storefront mark of V20270312000100, UNPUBLISHED replaces BLOCKED and
-- the unmarking, and an UNPUBLISHED variant records why (unpublished_cause): PRODUCT when its product's unpublication
-- took it down - republishing the product brings it back - or OWN when it was unpublished by itself.
--
-- Rows (the VPS database is rebuilt on deploy, QD-1; this keeps every row anyway):
--   products  DRAFT, PENDING_APPROVAL         -> DRAFT
--             APPROVED, ACTIVE, INACTIVE      -> UNPUBLISHED, unpublished_at = suspended_at or now, reason = the
--                                                suspension's or a fixed note (approved but never published)
--             PUBLISHED, DISCONTINUED         kept
--   variants  ACTIVE marked (published_at) of a PUBLISHED product   -> PUBLISHED
--             ACTIVE of a product that is not PUBLISHED             -> UNPUBLISHED (PRODUCT), unmarked: it was on
--                                                                     sale and is off only because of its product
--                                                                     (V20270312000100 had unmarked every one of
--                                                                     them), so republishing the product brings it
--                                                                     back as resuming would have
--             ACTIVE not marked of a PUBLISHED product, BLOCKED     -> UNPUBLISHED (OWN), unmarked
--             DRAFT, OBSOLETE                                       kept
--
-- Columns: suspended_at / suspend_reason are renamed unpublished_at / unpublish_reason; submitted_*, approved_*,
-- self_approved and rejection_reason are dropped with their CHECKs and foreign keys. variants.unpublished_cause is new.
--
-- Stated twice (CLAUDE.md §7), in the aggregates and here:
--   ck_products_status, ck_products_unpublished (UNPUBLISHED has when and why), ck_products_unpublished_pair;
--   ck_variants_status, ck_variants_published (PUBLISHED exactly while published_at is set; ck_variants_publication
--   keeps published_by with it), ck_variants_unpublished_cause (a cause exactly while UNPUBLISHED);
--   tg_variants_published_product / tg_products_published_variants: a PUBLISHED variant's product is PUBLISHED,
--   checked at commit, because unpublishing writes the product and its variants in one transaction in either order.
-- No CHECK asks a PUBLISHED product for a brand or a tax class: a brand's foreign key is ON DELETE SET NULL, and the
-- products published before WF-05 D-8 had no tax class; publishing checks both in Product.publish.
--
-- V20270312000100's trigger that unmarked the variants of a product leaving PUBLISHED is dropped with its function:
-- the service unpublishes them itself, with history, and keeps the cause the trigger could not.
--
-- Roles (01 §5, chốt lại 2026-12-04): only the Sales Manager and the administrator write products and variants. Sales
-- Staff lose product-products:CREATE/UPDATE and product-variants:CREATE/UPDATE (READ and VIEW_PAGE stay: they quote
-- from the catalogue); blocking a customer's SKU is product-variants:UPDATE, so they lose that too. product-lifecycle
-- (discontinuing, SYSTEM_ADMIN only) is retired: discontinuing is product-products:APPROVE, as publishing is. Every grant
-- is deleted before the permission row, and every role that lost one advances app_role.version (ADR-0008).
-- =============================================================================

-- ---------------------------------------------------------------- products: CHECKs that name the old columns/statuses
ALTER TABLE product.products
    DROP CONSTRAINT IF EXISTS ck_products_status,
    DROP CONSTRAINT IF EXISTS ck_products_approved,
    DROP CONSTRAINT IF EXISTS ck_products_approver_not_submitter,
    DROP CONSTRAINT IF EXISTS ck_products_self_approved,
    DROP CONSTRAINT IF EXISTS ck_products_submitted,
    DROP CONSTRAINT IF EXISTS ck_products_brand_on_submit,
    DROP CONSTRAINT IF EXISTS ck_products_inactive,
    DROP CONSTRAINT IF EXISTS ck_products_suspended_pair,
    DROP CONSTRAINT IF EXISTS fk_products_approved_by,
    DROP CONSTRAINT IF EXISTS fk_products_submitted_by;

DROP TRIGGER IF EXISTS tg_products_unmark_variants ON product.products;
DROP FUNCTION IF EXISTS product.unmark_variants_of_unpublished_product();

ALTER TABLE product.products RENAME COLUMN suspended_at TO unpublished_at;
ALTER TABLE product.products RENAME COLUMN suspend_reason TO unpublish_reason;

-- ---------------------------------------------------------------- variants: rows first, while the product is as it was
ALTER TABLE product.variants
    DROP CONSTRAINT IF EXISTS ck_variants_status,
    DROP CONSTRAINT IF EXISTS ck_variants_obsolete_unpublished,
    ADD COLUMN unpublished_cause varchar(16);

UPDATE product.variants v
   SET status = 'PUBLISHED'
  FROM product.products p
 WHERE p.id = v.product_id
   AND v.status = 'ACTIVE' AND v.published_at IS NOT NULL AND p.status = 'PUBLISHED';

UPDATE product.variants v
   SET status = 'UNPUBLISHED', unpublished_cause = 'PRODUCT', published_at = NULL, published_by = NULL
  FROM product.products p
 WHERE p.id = v.product_id
   AND v.status = 'ACTIVE' AND p.status <> 'PUBLISHED';

UPDATE product.variants
   SET status = 'UNPUBLISHED', unpublished_cause = 'OWN', published_at = NULL, published_by = NULL
 WHERE status IN ('ACTIVE', 'BLOCKED');

-- A DRAFT or OBSOLETE variant was never marked under the old CHECKs either; cleared defensively, as nothing reads it.
UPDATE product.variants
   SET published_at = NULL, published_by = NULL
 WHERE status IN ('DRAFT', 'OBSOLETE') AND published_at IS NOT NULL;

-- ---------------------------------------------------------------- products: rows
UPDATE product.products SET status = 'DRAFT' WHERE status IN ('DRAFT', 'PENDING_APPROVAL');

UPDATE product.products
   SET status           = 'UNPUBLISHED',
       unpublished_at   = coalesce(unpublished_at, now()),
       unpublish_reason = coalesce(nullif(btrim(unpublish_reason), ''),
                                   'Chuyển từ trạng thái cũ (đã duyệt, chưa xuất bản)')
 WHERE status IN ('APPROVED', 'ACTIVE', 'INACTIVE');

-- What only the old flow wrote.
ALTER TABLE product.products
    DROP COLUMN submitted_by,
    DROP COLUMN submitted_at,
    DROP COLUMN approved_by,
    DROP COLUMN approved_at,
    DROP COLUMN self_approved,
    DROP COLUMN rejection_reason;

ALTER TABLE product.products
    ADD CONSTRAINT ck_products_status
        CHECK (status IN ('DRAFT', 'PUBLISHED', 'UNPUBLISHED', 'DISCONTINUED')),
    ADD CONSTRAINT ck_products_unpublished
        CHECK (status <> 'UNPUBLISHED'
               OR (unpublished_at IS NOT NULL AND unpublish_reason IS NOT NULL AND btrim(unpublish_reason) <> '')),
    ADD CONSTRAINT ck_products_unpublished_pair
        CHECK ((unpublished_at IS NULL) = (unpublish_reason IS NULL));

ALTER TABLE product.variants
    ADD CONSTRAINT ck_variants_status
        CHECK (status IN ('DRAFT', 'PUBLISHED', 'UNPUBLISHED', 'OBSOLETE')),
    ADD CONSTRAINT ck_variants_published
        CHECK ((status = 'PUBLISHED') = (published_at IS NOT NULL)),
    ADD CONSTRAINT ck_variants_unpublished_cause
        CHECK ((status = 'UNPUBLISHED') = (unpublished_cause IS NOT NULL)
               AND (unpublished_cause IS NULL OR unpublished_cause IN ('PRODUCT', 'OWN')));

COMMENT ON COLUMN product.variants.unpublished_cause IS
    'Why an UNPUBLISHED variant is: PRODUCT (its product was unpublished; republishing it brings the variant back) or '
    'OWN (unpublished by itself). Set exactly while UNPUBLISHED (kltn-docs 01 §5, chốt lại 2026-12-04).';
COMMENT ON COLUMN product.products.unpublished_at IS 'When the product was last unpublished; set while UNPUBLISHED.';
COMMENT ON COLUMN product.products.unpublish_reason IS 'Why it was unpublished (required, at most 500 characters).';

-- ---------------------------------------------------------------- a PUBLISHED variant's product is PUBLISHED
-- Deferred to commit: unpublishing the product and its variants, and republishing both, happen in one transaction, and
-- Hibernate's flush order between the two tables is not the service's. Each side reads the rows as they are at commit.
CREATE FUNCTION product.check_published_variant_product() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_TABLE_NAME = 'variants' THEN
        IF EXISTS (SELECT 1
                     FROM product.variants v JOIN product.products p ON p.id = v.product_id
                    WHERE v.id = NEW.id AND v.status = 'PUBLISHED' AND p.status <> 'PUBLISHED') THEN
            RAISE EXCEPTION 'variant %: a PUBLISHED variant needs its product PUBLISHED (kltn-docs 01 §5)', NEW.sku
                USING ERRCODE = 'check_violation';
        END IF;
    ELSE
        IF EXISTS (SELECT 1
                     FROM product.products p JOIN product.variants v ON v.product_id = p.id
                    WHERE p.id = NEW.id AND p.status <> 'PUBLISHED' AND v.status = 'PUBLISHED') THEN
            RAISE EXCEPTION 'product %: it is % while a variant of it is PUBLISHED (kltn-docs 01 §5)', NEW.code,
                NEW.status USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_variants_published_product
    AFTER INSERT OR UPDATE OF status, product_id ON product.variants
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION product.check_published_variant_product();

CREATE CONSTRAINT TRIGGER tg_products_published_variants
    AFTER UPDATE OF status ON product.products
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION product.check_published_variant_product();

-- ---------------------------------------------------------------- history: the new change types and statuses
-- SUBMITTED, APPROVED, REJECTED, SUSPENDED, RESUMED and the old statuses stay readable on the rows that carry them.
ALTER TABLE product.product_change_log
    DROP CONSTRAINT ck_product_change_log_type,
    DROP CONSTRAINT ck_product_change_log_status,
    DROP CONSTRAINT ck_product_change_log_reason_required;

ALTER TABLE product.product_change_log
    ADD CONSTRAINT ck_product_change_log_type CHECK (
        (subject_type = 'PRODUCT' AND change_type IN ('CREATED', 'UPDATED', 'PUBLISHED', 'UNPUBLISHED', 'DISCONTINUED',
                                                      'SUBMITTED', 'APPROVED', 'REJECTED', 'SUSPENDED', 'RESUMED'))
        OR (subject_type = 'VARIANT' AND change_type IN ('VARIANT_ADDED', 'VARIANT_UPDATED', 'VARIANT_STATUS'))
        OR (subject_type = 'MEDIA' AND change_type = 'MEDIA')
        OR (subject_type = 'LOGISTICS' AND change_type = 'LOGISTICS')
        OR (subject_type = 'INVENTORY_CONTROL' AND change_type = 'INVENTORY_CONTROL')
        OR (subject_type = 'PURCHASING' AND change_type = 'PURCHASING')
        OR (subject_type = 'UOM_CONVERSION' AND change_type = 'UOM_CONVERSION')
        OR (subject_type = 'SALES_UNIT' AND change_type = 'SALES_UNIT')),
    -- A customer's own SKU is recorded under VARIANT too: ACTIVE and BLOCKED are its statuses as well as history.
    ADD CONSTRAINT ck_product_change_log_status CHECK (
        (subject_type = 'PRODUCT'
            AND (from_status IS NULL OR from_status IN ('DRAFT', 'PUBLISHED', 'UNPUBLISHED', 'DISCONTINUED',
                                                        'PENDING_APPROVAL', 'APPROVED', 'INACTIVE'))
            AND (to_status IS NULL OR to_status IN ('DRAFT', 'PUBLISHED', 'UNPUBLISHED', 'DISCONTINUED',
                                                    'PENDING_APPROVAL', 'APPROVED', 'INACTIVE')))
        OR (subject_type = 'VARIANT'
            AND (from_status IS NULL OR from_status IN ('DRAFT', 'PUBLISHED', 'UNPUBLISHED', 'OBSOLETE', 'ACTIVE',
                                                        'BLOCKED'))
            AND (to_status IS NULL OR to_status IN ('DRAFT', 'PUBLISHED', 'UNPUBLISHED', 'OBSOLETE', 'ACTIVE',
                                                    'BLOCKED')))
        OR (subject_type NOT IN ('PRODUCT', 'VARIANT') AND from_status IS NULL AND to_status IS NULL)),
    ADD CONSTRAINT ck_product_change_log_reason_required
        CHECK (change_type NOT IN ('SUSPENDED', 'UNPUBLISHED', 'DISCONTINUED') OR reason IS NOT NULL);

-- ---------------------------------------------------------------- permissions
WITH staff_revoked AS (
    DELETE FROM identity.role_permission rp
     USING identity.app_role r, identity.permission p
     WHERE rp.role_id = r.id AND rp.permission_id = p.id
       AND r.code = 'SALES_STAFF'
       AND p.code IN ('product-products:CREATE', 'product-products:UPDATE',
                      'product-variants:CREATE', 'product-variants:UPDATE')
    RETURNING rp.role_id
),
lifecycle_retired AS (
    DELETE FROM identity.role_permission rp
     USING identity.permission p
     WHERE rp.permission_id = p.id AND p.code = 'product-lifecycle:APPROVE'
    RETURNING rp.role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT role_id FROM staff_revoked UNION SELECT role_id FROM lifecycle_retired);

DELETE FROM identity.permission WHERE code = 'product-lifecycle:APPROVE';

UPDATE identity.app_role
   SET description = 'Product data and publication, internal prices per customer, print setup, told of production orders sent',
       last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE code = 'SALES_MANAGER'
   AND description = 'Product data and approval, internal prices per customer, print setup, told of production orders sent';
