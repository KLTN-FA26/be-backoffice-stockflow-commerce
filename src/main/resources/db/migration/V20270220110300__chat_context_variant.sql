-- =============================================================================
-- chat: a conversation may be about a catalogue variant (kltn-docs 16 §3, 13 chốt lại 2026-12-02; owner decision
-- Q12 of 2026-12-02). The storefront shows one page per variant, so "Chat với Sale" there names that variant, and
-- Sales see which quy cách the customer looks at. PRODUCT stays for the conversations that already name a product.
--
-- 1. variant_id: the variant a context of kind VARIANT names (product.variants), with its index.
-- 2. ck_conversation_context_kind and ck_conversation_context_reference take VARIANT and its column.
-- 3. chat.check_conversation_context_owner: a variant, like a product, is anyone's to ask about; the column joins
--    the ones a context never changes.
-- =============================================================================

ALTER TABLE chat.conversation_context
    ADD COLUMN variant_id uuid,
    ADD CONSTRAINT fk_conversation_context_variant FOREIGN KEY (variant_id)
        REFERENCES product.variants (id) ON DELETE RESTRICT;

CREATE INDEX ix_conversation_context_variant ON chat.conversation_context (variant_id) WHERE variant_id IS NOT NULL;

COMMENT ON COLUMN chat.conversation_context.variant_id IS
    'The catalogue variant a context of kind VARIANT names (kltn-docs 16, 13 chốt lại 2026-12-02).';

ALTER TABLE chat.conversation_context
    DROP CONSTRAINT ck_conversation_context_kind,
    ADD CONSTRAINT ck_conversation_context_kind CHECK (kind IN ('PRODUCT', 'CUSTOMER_SKU', 'DESIGN', 'DESIGN_PROJECT',
        'QUOTE', 'ORDER', 'CONTRACT', 'PRODUCTION_ORDER', 'EINVOICE', 'VARIANT')),
    DROP CONSTRAINT ck_conversation_context_reference,
    -- Exactly the reference of its kind, and no other.
    ADD CONSTRAINT ck_conversation_context_reference CHECK (num_nonnulls(product_id, customer_sku_id, design_id,
        design_project_id, quote_id, order_id, contract_id, production_order_id, einvoice_id, variant_id) = 1
        AND (kind <> 'PRODUCT' OR product_id IS NOT NULL)
        AND (kind <> 'CUSTOMER_SKU' OR customer_sku_id IS NOT NULL)
        AND (kind <> 'DESIGN' OR design_id IS NOT NULL)
        AND (kind <> 'DESIGN_PROJECT' OR design_project_id IS NOT NULL)
        AND (kind <> 'QUOTE' OR quote_id IS NOT NULL)
        AND (kind <> 'ORDER' OR order_id IS NOT NULL)
        AND (kind <> 'CONTRACT' OR contract_id IS NOT NULL)
        AND (kind <> 'PRODUCTION_ORDER' OR production_order_id IS NOT NULL)
        AND (kind <> 'EINVOICE' OR einvoice_id IS NOT NULL)
        AND (kind <> 'VARIANT' OR variant_id IS NOT NULL));

CREATE OR REPLACE FUNCTION chat.check_conversation_context_owner() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    conversation_customer UUID;
    owner                 UUID;
    reference             UUID;
BEGIN
    IF TG_OP = 'UPDATE' AND (NEW.conversation_id, NEW.kind, NEW.product_id, NEW.customer_sku_id, NEW.design_id,
            NEW.design_project_id, NEW.quote_id, NEW.order_id, NEW.contract_id, NEW.production_order_id,
            NEW.einvoice_id, NEW.variant_id, NEW.attached_by, NEW.attached_at)
        IS DISTINCT FROM (OLD.conversation_id, OLD.kind, OLD.product_id, OLD.customer_sku_id, OLD.design_id,
            OLD.design_project_id, OLD.quote_id, OLD.order_id, OLD.contract_id, OLD.production_order_id,
            OLD.einvoice_id, OLD.variant_id, OLD.attached_by, OLD.attached_at) THEN
        RAISE EXCEPTION 'conversation context %: a context names one document of one conversation for good', OLD.id
            USING ERRCODE = 'check_violation';
    END IF;
    -- A row without the reference of its kind (or of a kind the chat does not know) is ck_conversation_context_*'s to
    -- refuse, with its own name.
    reference := CASE NEW.kind
           WHEN 'PRODUCT' THEN NEW.product_id WHEN 'CUSTOMER_SKU' THEN NEW.customer_sku_id
           WHEN 'DESIGN' THEN NEW.design_id WHEN 'DESIGN_PROJECT' THEN NEW.design_project_id
           WHEN 'QUOTE' THEN NEW.quote_id WHEN 'ORDER' THEN NEW.order_id WHEN 'CONTRACT' THEN NEW.contract_id
           WHEN 'PRODUCTION_ORDER' THEN NEW.production_order_id WHEN 'EINVOICE' THEN NEW.einvoice_id
           WHEN 'VARIANT' THEN NEW.variant_id END;
    IF reference IS NULL THEN
        RETURN NEW;
    END IF;
    SELECT c.customer_id INTO conversation_customer FROM chat.conversation c WHERE c.id = NEW.conversation_id;
    owner := CASE NEW.kind
        WHEN 'PRODUCT' THEN conversation_customer
        -- A catalogue variant is anyone's to ask about, like a product.
        WHEN 'VARIANT' THEN conversation_customer
        WHEN 'CUSTOMER_SKU' THEN (SELECT s.customer_id FROM product.customer_skus s WHERE s.id = NEW.customer_sku_id)
        WHEN 'DESIGN' THEN (SELECT d.customer_id FROM design.design_draft d WHERE d.id = NEW.design_id)
        WHEN 'DESIGN_PROJECT' THEN (SELECT p.customer_id FROM design.design_project p
                                     WHERE p.id = NEW.design_project_id)
        WHEN 'QUOTE' THEN (SELECT q.customer_id FROM ordering.quote q WHERE q.id = NEW.quote_id)
        WHEN 'ORDER' THEN (SELECT o.customer_id FROM ordering.customer_order o WHERE o.id = NEW.order_id)
        WHEN 'CONTRACT' THEN (SELECT o.customer_id FROM ordering.sales_contract k
                                JOIN ordering.customer_order o ON o.id = k.order_id WHERE k.id = NEW.contract_id)
        WHEN 'PRODUCTION_ORDER' THEN (SELECT p.customer_id FROM ordering.production_order p
                                       WHERE p.id = NEW.production_order_id)
        WHEN 'EINVOICE' THEN (SELECT e.customer_id FROM invoicing.einvoice e WHERE e.id = NEW.einvoice_id)
    END;
    IF owner IS DISTINCT FROM conversation_customer THEN
        RAISE EXCEPTION 'conversation %: the % is not the conversation''s customer''s (16 BR-02)', NEW.conversation_id,
            NEW.kind USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
