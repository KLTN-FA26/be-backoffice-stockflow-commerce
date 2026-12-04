-- =============================================================================
-- Sample approval cards in the shape of rounds approved per SKU (V20270305000100, D134).
--
-- The demo chat (V20261124000500) wrote its print sample card with "skus" as a list of SKU codes, the shape of a round
-- answered as a whole. The card is now drawn per SKU (SampleRoundCards.Card): each SKU an object - its production-order
-- line, code, name, photos, answer and note - and the clients read those objects. A card in the old shape is redrawn
-- here into the new one, from what it says itself:
--   productionOrderLineId  the production order's line of that SKU, when the production order exists; else null
--   sku                    the code the card listed
--   name                   null (the card never named it; the clients show the code)
--   media                  every photo of the card: a round's photos from before V20270305000100 show the whole
--                          round ("chung"), so each SKU shows them all, as the backfill of that migration reads them
--   answer                 the card's own result when it was answered (APPROVED / REPRINT_REQUESTED), else null
--   note                   null
-- Every card whose "skus" holds only strings is converted, wherever it came from; a card already in the new shape is not
-- touched, so the statement is a no-op on a database seeded after the change.
-- =============================================================================

UPDATE chat.message m
   SET card_payload = jsonb_set(m.card_payload, '{skus}', (
           SELECT coalesce(jsonb_agg(jsonb_build_object(
                      'productionOrderLineId', (SELECT l.id FROM ordering.production_order_line l
                                                 WHERE l.production_order_id::text = m.card_payload ->> 'productionOrderId'
                                                   AND l.sku = s.code
                                                 ORDER BY l.id LIMIT 1),
                      'sku', s.code,
                      'name', NULL,
                      'media', coalesce(m.card_payload -> 'media', '[]'::jsonb),
                      'answer', CASE WHEN m.card_payload ->> 'status' IN ('APPROVED', 'REPRINT_REQUESTED')
                                     THEN m.card_payload ->> 'status' END,
                      'note', NULL) ORDER BY s.n), '[]'::jsonb)
             FROM jsonb_array_elements_text(m.card_payload -> 'skus') WITH ORDINALITY AS s(code, n))),
       version = m.version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE m.card_kind = 'SAMPLE_APPROVAL'
   AND m.deleted_at IS NULL
   AND jsonb_typeof(m.card_payload -> 'skus') = 'array'
   AND jsonb_array_length(m.card_payload -> 'skus') > 0
   AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements(m.card_payload -> 'skus') e WHERE jsonb_typeof(e) <> 'string');
