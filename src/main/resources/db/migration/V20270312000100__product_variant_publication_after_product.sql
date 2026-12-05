-- kltn-docs 13 BR-19, chốt lại 2026-12-04: a product is published first, then its variants are marked for the
-- storefront; a product that leaves PUBLISHED (unpublished, suspended or discontinued) has every variant unmarked.
-- A variant marked while its product is not PUBLISHED meant nothing to a customer and only confused the back office.

-- 1. The data marked out of order until now: unmarked. first_published_at stays (the slug stays frozen, Q15).
UPDATE product.variants v
   SET published_at = NULL,
       published_by = NULL
  FROM product.products p
 WHERE p.id = v.product_id
   AND p.status <> 'PUBLISHED'
   AND v.published_at IS NOT NULL;

-- 2. From now on: whatever path takes a product off PUBLISHED, its variants are unmarked in the same transaction.
CREATE FUNCTION product.unmark_variants_of_unpublished_product() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF OLD.status = 'PUBLISHED' AND NEW.status <> 'PUBLISHED' THEN
        UPDATE product.variants
           SET published_at = NULL,
               published_by = NULL
         WHERE product_id = NEW.id
           AND published_at IS NOT NULL;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER tg_products_unmark_variants AFTER UPDATE OF status ON product.products
    FOR EACH ROW EXECUTE FUNCTION product.unmark_variants_of_unpublished_product();

COMMENT ON FUNCTION product.unmark_variants_of_unpublished_product() IS
    'kltn-docs 13 BR-19 (2026-12-04): a product leaving PUBLISHED unmarks its variants; they are marked again by hand.';
