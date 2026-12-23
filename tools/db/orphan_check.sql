-- =============================================================================
-- Orphan report for the final schema: how many rows point at nothing through a reference that has NO foreign key.
-- Read-only. Run it on any database, after the demo seed or real data:
--
--   docker exec -i stockflow-postgres psql -U stockflow -d stockflow < tools/db/orphan_check.sql
--
-- Since ADR-0007 and the contract steps C1-C4 almost every cross-module reference is a real foreign key, and a key
-- cannot be orphaned, so this file no longer counts those (the old "live" and "C1".."C4" rows were vacuous: they counted
-- rows the database already refuses). What is left is the references that carry a value without a key.
--
--   section 1  value references (SKU, order number, LPN) and ids whose column has no key: every row is
--              the number of children whose target is missing, and every row must be 0.
--   section 2  foreign keys and CHECKs the database holds NOT VALID (empty = nothing to clean).
--   section 3  reference-looking columns (uuid / text named *_id, *_by, *_code, *_number, *_no, sku, lpn) with neither a key nor an entry
--              in the reviewed list. A row here is a new reference nobody decided about: give it a key, count it in
--              section 1, or list it as reviewed with the reason. Empty = every such column is accounted for.
-- =============================================================================

WITH checks(reference, orphans) AS (
    VALUES
    ('catalog.catalog_entry.product_id -> product.products.id',
        (SELECT count(*) FROM catalog.catalog_entry c WHERE c.product_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM product.products p WHERE p.id = c.product_id))),
    ('design.design_draft.sku -> product.variants.sku',
        (SELECT count(*) FROM design.design_draft c WHERE c.sku IS NOT NULL AND NOT EXISTS (SELECT 1 FROM product.variants p WHERE p.sku = c.sku))),
    ('ordering.production_order_line.sku -> product.customer_skus.sku',
        (SELECT count(*) FROM ordering.production_order_line c WHERE c.sku IS NOT NULL AND NOT EXISTS (SELECT 1 FROM product.customer_skus p WHERE p.sku = c.sku))),
    ('ordering.production_order_write_off.sku -> inventory.stock_adjustment.sku',
        (SELECT count(*) FROM ordering.production_order_write_off c WHERE NOT EXISTS (SELECT 1 FROM inventory.stock_adjustment p WHERE p.id = c.stock_adjustment_id AND p.sku = c.sku))),
    ('ordering.return_request_discrepancy.sku -> product.customer_skus.sku',
        (SELECT count(*) FROM ordering.return_request_discrepancy c WHERE c.sku IS NOT NULL AND NOT EXISTS (SELECT 1 FROM product.customer_skus p WHERE p.sku = c.sku))),
    ('procurement.goods_receipt_return_cartons.sku -> product.customer_skus.sku',
        (SELECT count(*) FROM procurement.goods_receipt_return_cartons c WHERE c.sku IS NOT NULL AND NOT EXISTS (SELECT 1 FROM product.customer_skus p WHERE p.sku = c.sku))),
    ('procurement.goods_receipt_return_cartons.lpn -> inventory.stock_package.lpn',
        (SELECT count(*) FROM procurement.goods_receipt_return_cartons c WHERE c.lpn IS NOT NULL AND NOT EXISTS (SELECT 1 FROM inventory.stock_package p WHERE p.lpn = c.lpn))),
    ('ordering.delivery_failure_case.receipt_number -> procurement.goods_receipts.receipt_number',
        (SELECT count(*) FROM ordering.delivery_failure_case c WHERE NOT EXISTS (SELECT 1 FROM procurement.goods_receipts p WHERE p.id = c.receipt_id AND p.receipt_number = c.receipt_number))),
    ('ordering.return_request_receipt.receipt_number -> procurement.goods_receipts.receipt_number',
        (SELECT count(*) FROM ordering.return_request_receipt c WHERE NOT EXISTS (SELECT 1 FROM procurement.goods_receipts p WHERE p.id = c.goods_receipt_id AND p.receipt_number = c.receipt_number))),
    ('ordering.delivery_failure_case_carton.sku -> product.customer_skus.sku',
        (SELECT count(*) FROM ordering.delivery_failure_case_carton c WHERE NOT EXISTS (SELECT 1 FROM product.customer_skus p WHERE p.sku = c.sku))),
    ('ordering.delivery_failure_case_carton.lpn -> inventory.stock_package.lpn',
        (SELECT count(*) FROM ordering.delivery_failure_case_carton c WHERE NOT EXISTS (SELECT 1 FROM inventory.stock_package p WHERE p.lpn = c.lpn))),
    ('ordering.delivery_shortfall_card_line.sku -> product.customer_skus.sku',
        (SELECT count(*) FROM ordering.delivery_shortfall_card_line c WHERE NOT EXISTS (SELECT 1 FROM product.customer_skus p WHERE p.sku = c.sku))),
    ('fulfillment.pick.order_number -> ordering.customer_order.order_number',
        (SELECT count(*) FROM fulfillment.pick c WHERE c.order_number IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.customer_order p WHERE p.order_number = c.order_number))),
    ('inventory.stock_movement.order_number -> ordering.customer_order.order_number',
        (SELECT count(*) FROM inventory.stock_movement c WHERE c.order_number IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.customer_order p WHERE p.order_number = c.order_number))),
    ('inventory.stock_reservation.order_number -> ordering.customer_order.order_number',
        (SELECT count(*) FROM inventory.stock_reservation c WHERE c.order_number IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.customer_order p WHERE p.order_number = c.order_number))),
    ('payment.installment.order_number -> ordering.customer_order.order_number',
        (SELECT count(*) FROM payment.installment c WHERE c.order_number IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.customer_order p WHERE p.order_number = c.order_number))),
    ('payment.order_settlement.order_number -> ordering.customer_order.order_number',
        (SELECT count(*) FROM payment.order_settlement c WHERE c.order_number IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.customer_order p WHERE p.order_number = c.order_number))),
    ('payment.refund_record.order_number -> ordering.customer_order.order_number',
        (SELECT count(*) FROM payment.refund_record c WHERE c.order_number IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.customer_order p WHERE p.order_number = c.order_number))),
    ('payment.customer_payable.order_number -> ordering.customer_order.order_number',
        (SELECT count(*) FROM payment.customer_payable c WHERE c.order_number IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.customer_order p WHERE p.order_number = c.order_number))),
    ('payment.customer_credit.source_order_number -> ordering.customer_order.order_number',
        (SELECT count(*) FROM payment.customer_credit c WHERE c.source_order_number IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.customer_order p WHERE p.order_number = c.source_order_number))),
    ('ordering.return_request.order_number -> ordering.customer_order.order_number',
        (SELECT count(*) FROM ordering.return_request c WHERE c.order_number IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.customer_order p WHERE p.order_number = c.order_number))),
    ('reporting.processed_order_events.order_id -> ordering.customer_order.id',
        (SELECT count(*) FROM reporting.processed_order_events c WHERE c.order_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.customer_order p WHERE p.id = c.order_id))),
    ('reporting.processed_return_events.order_id -> ordering.customer_order.id',
        (SELECT count(*) FROM reporting.processed_return_events c WHERE c.order_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.customer_order p WHERE p.id = c.order_id))),
    ('reporting.processed_return_events.return_request_id -> ordering.return_request.id',
        (SELECT count(*) FROM reporting.processed_return_events c WHERE c.return_request_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.return_request p WHERE p.id = c.return_request_id))),
    ('reporting.processed_order_closures.order_id -> ordering.customer_order.id',
        (SELECT count(*) FROM reporting.processed_order_closures c WHERE c.order_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.customer_order p WHERE p.id = c.order_id))),
    ('design.design_draft.template_code -> product.customization_templates.code',
        (SELECT count(*) FROM design.design_draft c WHERE c.template_code IS NOT NULL AND NOT EXISTS (SELECT 1 FROM product.customization_templates p WHERE p.code = c.template_code))),
    ('fulfillment.shipment.code -> fulfillment.shipment.code',
        (SELECT count(*) FROM fulfillment.shipment c WHERE c.code IS NOT NULL AND NOT EXISTS (SELECT 1 FROM fulfillment.shipment p WHERE p.code = c.code))),
    ('ordering.order_shipment.shipment_code -> fulfillment.shipment.code',
        (SELECT count(*) FROM ordering.order_shipment c WHERE c.shipment_code IS NOT NULL AND NOT EXISTS (SELECT 1 FROM fulfillment.shipment p WHERE p.code = c.shipment_code))),
    ('inventory.stock_lot.production_order_code -> ordering.production_order.code',
        (SELECT count(*) FROM inventory.stock_lot c WHERE c.production_order_code IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.production_order p WHERE p.code = c.production_order_code))),
    ('payment.installment.contract_number -> ordering.sales_contract.contract_number',
        (SELECT count(*) FROM payment.installment c WHERE c.contract_number IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.sales_contract p WHERE p.contract_number = c.contract_number))),
    ('payment.order_settlement.contract_number -> ordering.sales_contract.contract_number',
        (SELECT count(*) FROM payment.order_settlement c WHERE c.contract_number IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.sales_contract p WHERE p.contract_number = c.contract_number)))
)
SELECT 'values' AS section, reference, orphans, CASE WHEN orphans = 0 THEN 'ok' ELSE 'FIX' END AS status
FROM checks
ORDER BY orphans DESC, reference;

-- Section 2: foreign keys and CHECKs left NOT VALID on this database (a NOT VALID CHECK guards new rows only; old rows may still break it, VALIDATE CONSTRAINT says which).
SELECT conrelid::regclass AS table_name, conname AS not_valid_constraint, contype
FROM pg_constraint WHERE contype IN ('f', 'c') AND NOT convalidated ORDER BY 1, 2;

-- Section 3: reviewed means polymorphic (the target table depends on another column), an idempotency or correlation id,
-- an external system's id, the row's own identifier, or counted in section 1.
WITH reviewed(col, why) AS (
    VALUES
    ('catalog.catalog_entry.product_id', 'counted in section 1'),
    ('design.design_draft.sku', 'counted in section 1'),
    ('ordering.production_order_line.sku', 'counted in section 1'),
    ('ordering.production_order_write_off.sku', 'counted in section 1'),
    ('ordering.return_request_discrepancy.sku', 'counted in section 1'),
    ('procurement.goods_receipt_return_cartons.sku', 'counted in section 1'),
    ('procurement.goods_receipt_return_cartons.lpn', 'counted in section 1'),
    ('ordering.delivery_failure_case.receipt_number', 'counted in section 1'),
    ('ordering.return_request_receipt.receipt_number', 'counted in section 1'),
    ('ordering.delivery_failure_case_carton.sku', 'counted in section 1'),
    ('ordering.delivery_failure_case_carton.lpn', 'counted in section 1'),
    ('ordering.delivery_shortfall_card_line.sku', 'counted in section 1'),
    ('ordering.order_reduction.source_id', 'polymorphic: source names the table (SHORTFALL_CARD a delivery_shortfall_card, CLAIM a claim); tg_order_reduction checks a card''s on insert'),
    ('ordering.order_carton_removal.package_id', 'history row: the removed package''s id as a correlation key, no foreign key by design (WF4-F2C)'),
    ('ordering.order_carton_removal.lpn', 'history row: the removed carton''s LPN as it was, kept even if the stock row goes (WF4-F2C)'),
    ('fulfillment.pick.order_number', 'counted in section 1'),
    ('inventory.stock_movement.order_number', 'counted in section 1'),
    ('inventory.stock_reservation.order_number', 'counted in section 1'),
    ('payment.installment.order_number', 'counted in section 1'),
    ('payment.order_settlement.order_number', 'counted in section 1'),
    ('payment.refund_record.order_number', 'counted in section 1'),
    ('payment.customer_payable.order_number', 'counted in section 1'),
    ('payment.customer_credit.source_order_number', 'counted in section 1'),
    ('ordering.return_request.order_number', 'counted in section 1'),
    ('reporting.processed_order_events.order_id', 'counted in section 1'),
    ('reporting.processed_return_events.order_id', 'counted in section 1'),
    ('reporting.processed_return_events.return_request_id', 'counted in section 1'),
    ('reporting.processed_order_closures.order_id', 'counted in section 1'),
    ('design.design_draft.template_code', 'counted in section 1'),
    ('fulfillment.shipment.code', 'counted in section 1'),
    ('ordering.order_shipment.shipment_code', 'counted in section 1'),
    ('inventory.stock_lot.production_order_code', 'counted in section 1'),
    ('payment.installment.contract_number', 'counted in section 1'),
    ('payment.order_settlement.contract_number', 'counted in section 1'),
    ('notification.delivery_log.template_code', 'a plain code naming the e-mail the application composed: there is no template table (V20261228000100)'),
    ('chat.message.client_message_id', 'the sending client''s own id of the message: idempotency key of a retried send'),
    ('fulfillment.dispatch_load.request_id', 'idempotency key'),
    ('fulfillment.dispatch_load_package.scan_id', 'idempotency key of the scan'),
    ('fulfillment.load_plan.request_id', 'idempotency key'),
    ('fulfillment.shipment.request_id', 'idempotency key'),
    ('inventory.stock_lot.purchase_order_id', 'purchase orders are gone; historical id only'),
    ('inventory.stock_lot.supplier_id', 'suppliers are gone; historical id only'),
    ('inventory.stock_movement.reference_id', 'polymorphic: reference_type names the table'),
    ('inventory.stock_reservation.request_id', 'idempotency key'),
    ('inventory.stock_reservation.root_request_id', 'idempotency key'),
    ('notification.delivery_log.provider_message_id', 'the provider''s own id'),
    ('notification.user_notification.source_id', 'polymorphic: the source type names the table'),
    ('ordering.customer_order.order_number', 'the order''s own number'),
    ('fulfillment.pick.task_number', 'the pick task''s own number (V20261228000200)'),
    ('ordering.customer_order.request_id', 'idempotency key'),
    ('ordering.delay_alert.subject_id', 'redundant copy of production_order_id / delivery_batch_id, kept consistent by ck_delay_alert_subject'),
    ('ordering.quote.request_id', 'idempotency key'),
    ('customer.sales_owner_transfer_batch.request_id', 'idempotency key of a bulk transfer (V20270128000100)'),
    ('ordering.return_request.request_id', 'idempotency key'),
    ('payment.order_settlement.source_id', 'polymorphic: kind names the table'),
    ('product.product_change_log.subject_id', 'polymorphic: subject_type names the table'),
    ('product.variants.sku', 'the SKU''s own definition'),
    ('product.customer_skus.sku', 'the customer''s SKU''s own definition (V20270105000100)'),
    ('inventory.stock_package.lpn', 'the carton''s own LPN'),
    ('warehouse.storage_location.location_code', 'the location''s own code'),
    ('ordering.quote_shipping_estimate.freight_band_code', 'the band of the policy version the row names, copied as the customer read it: append-only, kept after the version is replaced (pricing plan 2026-12-03 section 2)'),
    ('reporting.processed_order_closures.closure_id', 'the closure event''s own id'),
    ('ordering.order_remainder_closure.closure_id', 'the closure''s own key (unique); payment settles the closure under the same id'),
    ('ordering.order_shipment_loss_closure.closure_id', 'the lost shipment''s closure key (unique, WF-05 Q-12); payment settles it under the same id'),
    ('inventory.stock_lot.purchase_order_number', 'purchase orders are gone; historical text only'),
    ('fulfillment.waybill_import_row.load_code', 'text from an uploaded file; an unmatched row is the point'),
    ('customer.customer_legal_profile.bank_account_number', 'the customer''s bank account at its bank, free text'),
    ('payment.refund_record.payee_account_number', 'snapshot of the account a refund was paid to, free text (audit r3 RAD-6)'),
    ('invoicing.einvoice.agreement_number', 'the number the two parties gave their written agreement, free text'),
    ('invoicing.einvoice.contract_number', 'copy printed on the invoice, which reaches its order by a keyed id; an issued invoice never changes'),
    ('invoicing.einvoice.order_number', 'copy printed on the invoice, which reaches its order by a keyed id; an issued invoice never changes'),
    ('invoicing.einvoice.shipment_code', 'copy printed on the invoice, which reaches its shipment by id; an issued invoice never changes'),
    ('invoicing.einvoice_line.sku', 'copy of the SKU as it was invoiced; an issued invoice never changes'),
    ('invoicing.einvoice.lookup_code', 'the provider''s look-up code of the issued invoice'),
    ('invoicing.einvoice.tax_authority_code', 'the code the tax authority gave the invoice'),
    ('invoicing.einvoice.rejection_code', 'the provider''s own error vocabulary'),
    ('invoicing.einvoice_error_notice.response_code', 'the provider''s own answer vocabulary'),
    ('invoicing.einvoice_provider_call.error_code', 'the provider''s own error vocabulary'),
    ('invoicing.einvoice.template_code', 'the invoice template (Mẫu số) of the series it was issued under, checked by a CHECK'),
    ('invoicing.einvoice_series.template_code', 'the invoice template (Mẫu số), checked by a CHECK'),
    ('invoicing.einvoice_series.provider_template_code', 'the provider''s own name for the template'),
    ('invoicing.einvoice_error_notice.form_code', 'the form''s identifier, checked by a CHECK'),
    ('invoicing.einvoice.transaction_id', 'correlation id of a submission to the provider'),
    ('invoicing.einvoice_provider_call.transaction_id', 'correlation id of a submission to the provider'),
    ('invoicing.einvoice_sending.transaction_id', 'correlation id of a submission to the provider, checked against the invoice''s by a trigger'),
    ('invoicing.einvoice_stuck_notice.transaction_id', 'correlation id of a submission to the provider'),
    ('invoicing.einvoice_transaction_watch.transaction_id', 'correlation id of a submission let go and watched (WF-05 BE-07)'),
    ('invoicing.einvoice_transaction_watch.found_template_code', 'the template the provider says it issued the watched transaction under'),
    ('invoicing.einvoice_transaction_watch.found_tax_authority_code', 'the code the tax authority gave the watched transaction'),
    ('invoicing.einvoice_pending_return.rma_number', 'copy for the accountants'' notice; the row reaches its return by a keyed id'),
    ('invoicing.einvoice_pending_return.order_number', 'copy for the accountants'' notice; the row reaches its order by a keyed id'),
    ('invoicing.sandbox_issuance.transaction_id', 'the sandbox provider''s side of the correlation id'),
    ('invoicing.sandbox_issuance.lookup_code', 'the sandbox provider''s own ledger: it stands in for a system outside the database'),
    ('invoicing.sandbox_issuance.original_template_code', 'the sandbox provider''s own ledger: it stands in for a system outside the database'),
    ('invoicing.sandbox_issuance.rejection_code', 'the sandbox provider''s own ledger: it stands in for a system outside the database'),
    ('invoicing.sandbox_issuance.tax_authority_code', 'the sandbox provider''s own ledger: it stands in for a system outside the database'),
    ('invoicing.sandbox_issuance.template_code', 'the sandbox provider''s own ledger: it stands in for a system outside the database'),
    ('invoicing.sandbox_number.template_code', 'the sandbox provider''s own ledger: it stands in for a system outside the database'),
    ('inventory.cycle_count.count_number', 'the row''s own business number'),
    ('inventory.stock_adjustment.adjustment_number', 'the row''s own business number'),
    ('procurement.goods_receipts.receipt_number', 'the row''s own business number'),
    ('ordering.production_order_receipt.receipt_number', 'the row''s own business number'),
    ('ordering.quote.quote_number', 'the row''s own business number'),
    ('ordering.pricing_request.request_number', 'the row''s own business number, shared by its revisions (quote rework 18/12)'),
    ('ordering.return_request.rma_number', 'the row''s own business number'),
    ('ordering.sales_contract.contract_number', 'the row''s own business number'),
    ('warehouse.move_task.task_number', 'the row''s own business number'),
    ('assistant.tool_call.call_id', 'the language model''s own id for one call in its turn, pairing the call with its result'),
    ('payment.bank_transaction.provider_transaction_id', 'an external system''s id: SePay''s, for one transfer'),
    ('payment.bank_transaction.account_number', 'the bank account SePay reported, kept verbatim'),
    ('payment.bank_opening_balance.account_number', 'the company bank account the balance is of, as configured (BANK_FEED_ACCOUNT_NUMBER), kept without spaces'),
    ('payment.bank_transaction.payment_code', 'what SePay read out of the transfer''s content, kept verbatim'),
    ('ordering.sales_contract.verification_code', 'the contract''s own public lookup code (unique, printed on its certificate page)'),
    ('product.variants.published_by', 'who marked the variant for the storefront: a user id kept as text, like created_by (kltn-docs 13 BR-19)'),
    ('fulfillment.dispatch_load_document_print_item.ref_code', 'what the screen calls a printed document (a voucher number, a load, shipment or plan code), kept as printed; the document itself is the row''s doc_key'),
    ('product.print_rule_changes.change_set_id', 'groups the history rows of one save; names no row of another table'),
    ('product.print_rule_changes.print_method_id', 'the history of the print configuration outlives the row it names: a removed matrix cell or exception is logged, so no FK (design-3d-print data design c7)'),
    ('product.print_rule_changes.print_product_type_id', 'the history keeps the print product type a removed cell named (design-3d-print data design c7)'),
    ('product.print_rule_changes.print_material_id', 'the history keeps the print material it names; a material is never deleted, but the log names it by id with no FK like every other tier (print materials, 2026-12-20)'),
    ('product.print_rule_changes.variant_id', 'the history keeps the variant a removed exception or manual type named, even once the variant is gone (design-3d-print data design c7)'),
    ('design.design_decision_issue.element_id', 'an element of the layout document the decision was taken on, inside its JSON; names no row'),
    ('design.design_decision_issue.surface_code', 'a surface of the template the decision was taken on, inside its frozen model; names no row'),
    ('ordering.margin_policy_change.print_product_type_id', 'the margin history outlives the print product type layer it names: back to the default deletes the layer row, logged first (ADR-0021, quote rework data design c.6)'),
    ('ordering.margin_policy_change.cost_sheet_id', 'the margin history keeps the cost sheet a SKU band was set on, as a log does (ADR-0021, data design c.6)'),
    ('ordering.sku_cost_sheet_change.cost_sheet_id', 'the cost sheet history names the sheet as a log, like the other change logs (ADR-0021, data design c.7)'),
    ('ordering.plate_price_change.plate_price_id', 'the history of the plate price list names the price as a log, append-only, and outlives a removed price (owner decision 2026-12-23)'),
    ('ordering.plate_set_change.plate_set_id', 'the plate set history names the set as a log, append-only like sku_cost_sheet_change (B2.0, data design c.12)'),
    ('ordering.plate_set_change.production_order_id', 'a plate set history line naming the production order the set was made or moved with, a log like the set it names (B2.0, data design c.12)'),
    ('ordering.quote_price_review_line.sku', 'what the Sales Manager was shown when the quote was sent for review, a snapshot of the line (a plate fee line names its plate set label), append-only (B2.3, data design c.10)')
), reviewed_pattern(pat, why) AS (
    VALUES
    ('%reason_code', 'enumeration code, checked by a CHECK'),    ('%province_code', 'address code'),    ('%ward_code', 'address code'),    ('%postal_code', 'address code'),    ('%country_code', 'address code'),    ('%tax_code', 'tax identifier of a party'),    ('lot_number', 'copy of the lot, which the row reaches by a keyed lot id or the lot table itself'),    ('%waybill_no', 'the carrier''s waybill number, free text'),    ('tracking_number', 'the carrier''s tracking number'),    ('scanned_code', 'what a scanner read, kept verbatim'),    ('scanned_location_code', 'what a scanner read, kept verbatim'),    ('label_code', 'the carton''s own label'),    ('vehicle_code', 'snapshot of the vehicle type''s code')
)
SELECT 'unreviewed' AS section, c.table_schema || '.' || c.table_name || '.' || c.column_name AS reference
FROM information_schema.columns c
JOIN information_schema.tables t USING (table_schema, table_name)
WHERE t.table_type = 'BASE TABLE'
  AND c.table_schema NOT IN ('pg_catalog', 'information_schema', 'public', 'platform')
  AND c.data_type IN ('uuid', 'character varying', 'text')
  AND (c.column_name LIKE '%\_id' OR c.column_name LIKE '%\_by'
       OR c.column_name LIKE '%\_code' OR c.column_name LIKE '%\_number' OR c.column_name LIKE '%\_no'
       OR c.column_name IN ('sku', 'lpn'))
  AND c.column_name NOT IN ('id', 'created_by', 'last_modified_by')
  AND NOT EXISTS (SELECT 1 FROM pg_constraint k
                    JOIN pg_attribute a ON a.attrelid = k.conrelid AND a.attnum = ANY (k.conkey)
                   WHERE k.contype = 'f'
                     AND k.conrelid = (quote_ident(c.table_schema) || '.' || quote_ident(c.table_name))::regclass
                     AND a.attname = c.column_name)
  AND NOT EXISTS (SELECT 1 FROM reviewed_pattern rp WHERE c.column_name LIKE rp.pat)
  AND NOT EXISTS (SELECT 1 FROM reviewed r WHERE r.col = c.table_schema || '.' || c.table_name || '.' || c.column_name)
ORDER BY 2;
