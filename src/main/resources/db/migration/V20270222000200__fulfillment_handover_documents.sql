-- =============================================================================
-- Handing a vehicle over by documents, not by scanning (owner decisions 04/12/2026, XUAT-PACK-THUTU / XUAT4-TICK /
-- XUAT4-XEP; kltn-docs 09 §4.2 steps 7-8, BR-18, BR-37):
--
--   * fulfillment.dispatch_load_document_print - one row each time the warehouse prints a vehicle's handover document
--     pack (phiếu xuất kho 02-VT per order, biên bản bàn giao, biên bản giao nhận per shipment, sơ đồ xếp xe): who,
--     when, the load's status then, and the SHA-256 of what the pack said (shipments, the parcels placed on the
--     vehicle, delivery addresses, driver, plate, waybill number). A pack is current while that hash still matches the
--     load; the handover confirms the latest print only.
--   * fulfillment.dispatch_load_document_print_item - the documents of one print, in page order, each with a stable key
--     (ISSUE_VOUCHER:<orderId>, MANIFEST, DELIVERY_NOTE:<shipmentId>, LOADING_SHEET) and the code the screen names it by.
--   * fulfillment.dispatch_load_document_confirmation - the ticks: who confirmed which document of which print, once.
--     Written with the handover, one row per document.
--   All three are append-only (platform.append_only), as the load's other history tables are.
--
--   * ck_dispatch_load_dispatched is relaxed. Nobody signs for the carrier in the system any more (the signatures are on
--     the paper), so a DISPATCHED load no longer needs carrier_representative; the plate, who dispatched it, at least
--     one shipment and one parcel stay required. package_count used to follow the parcels SCANNED onto the vehicle;
--     with no scanning it is the parcels the plan placed on the vehicle, written by the handover.
--   ck_dispatch_load_loading stays: the handover of a booked vehicle sets loading_started_at / _by to the handover
--   itself (what the old "Bắt đầu xếp xe" step recorded), so the plan stays locked from the first handover on.
-- =============================================================================

CREATE TABLE fulfillment.dispatch_load_document_print
(
    id               UUID         NOT NULL,
    load_id          UUID         NOT NULL,
    printed_at       TIMESTAMPTZ  NOT NULL,
    printed_by       UUID         NOT NULL,
    -- The load's status when it was printed: VEHICLE_BOOKED (or a legacy LOADING), DISPATCHED for a copy.
    load_status      VARCHAR(16)  NOT NULL,
    -- SHA-256 in lower-case hex: exactly 64 characters (the CHECK), a VARCHAR as every text column of the schema is.
    content_hash     VARCHAR(64)  NOT NULL,

    version          BIGINT       NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    created_by       VARCHAR(100),
    last_modified_at TIMESTAMPTZ,
    last_modified_by VARCHAR(100),

    CONSTRAINT pk_dispatch_load_document_print PRIMARY KEY (id),
    CONSTRAINT fk_dispatch_load_document_print_load FOREIGN KEY (load_id) REFERENCES fulfillment.dispatch_load (id),
    CONSTRAINT fk_dispatch_load_document_print_by FOREIGN KEY (printed_by) REFERENCES identity.app_user (id),
    CONSTRAINT ck_dispatch_load_document_print_status CHECK (load_status IN ('VEHICLE_BOOKED', 'LOADING', 'DISPATCHED')),
    CONSTRAINT ck_dispatch_load_document_print_hash CHECK (content_hash ~ '^[0-9a-f]{64}$')
);

CREATE INDEX ix_dispatch_load_document_print_load ON fulfillment.dispatch_load_document_print (load_id, printed_at DESC, id DESC);
CREATE INDEX ix_dispatch_load_document_print_by ON fulfillment.dispatch_load_document_print (printed_by);

CREATE TABLE fulfillment.dispatch_load_document_print_item
(
    id               UUID         NOT NULL,
    print_id         UUID         NOT NULL,
    -- 1.. in page order: the vouchers by order number, the manifest, the delivery notes, the loading sheet.
    seq              INTEGER      NOT NULL,
    doc_key          VARCHAR(80)  NOT NULL,
    kind             VARCHAR(16)  NOT NULL,
    -- What the screen calls the document: the voucher's number, the load code, the shipment code, the plan and vehicle.
    ref_code         VARCHAR(80)  NOT NULL,

    version          BIGINT       NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    created_by       VARCHAR(100),
    last_modified_at TIMESTAMPTZ,
    last_modified_by VARCHAR(100),

    CONSTRAINT pk_dispatch_load_document_print_item PRIMARY KEY (id),
    CONSTRAINT fk_dispatch_load_document_print_item_print FOREIGN KEY (print_id)
        REFERENCES fulfillment.dispatch_load_document_print (id),
    CONSTRAINT uk_dispatch_load_document_print_item_seq UNIQUE (print_id, seq),
    CONSTRAINT uk_dispatch_load_document_print_item_key UNIQUE (print_id, doc_key),
    CONSTRAINT ck_dispatch_load_document_print_item_seq CHECK (seq >= 1),
    CONSTRAINT ck_dispatch_load_document_print_item_kind
        CHECK (kind IN ('ISSUE_VOUCHER', 'MANIFEST', 'DELIVERY_NOTE', 'LOADING_SHEET')),
    -- The key says what kind it is: "MANIFEST", or "<KIND>:<id>".
    CONSTRAINT ck_dispatch_load_document_print_item_doc_key CHECK (doc_key = kind OR doc_key LIKE kind || ':%'),
    CONSTRAINT ck_dispatch_load_document_print_item_ref CHECK (btrim(ref_code) <> '')
);

CREATE TABLE fulfillment.dispatch_load_document_confirmation
(
    id               UUID         NOT NULL,
    print_id         UUID         NOT NULL,
    doc_key          VARCHAR(80)  NOT NULL,
    confirmed_by     UUID         NOT NULL,
    confirmed_at     TIMESTAMPTZ  NOT NULL,

    version          BIGINT       NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    created_by       VARCHAR(100),
    last_modified_at TIMESTAMPTZ,
    last_modified_by VARCHAR(100),

    CONSTRAINT pk_dispatch_load_document_confirmation PRIMARY KEY (id),
    CONSTRAINT uk_dispatch_load_document_confirmation UNIQUE (print_id, doc_key),
    -- A tick names a document that print really holds.
    CONSTRAINT fk_dispatch_load_document_confirmation_item FOREIGN KEY (print_id, doc_key)
        REFERENCES fulfillment.dispatch_load_document_print_item (print_id, doc_key),
    CONSTRAINT fk_dispatch_load_document_confirmation_by FOREIGN KEY (confirmed_by) REFERENCES identity.app_user (id)
);

CREATE INDEX ix_dispatch_load_document_confirmation_by ON fulfillment.dispatch_load_document_confirmation (confirmed_by);

CREATE TRIGGER trg_dispatch_load_document_print_append_only
    BEFORE UPDATE OR DELETE ON fulfillment.dispatch_load_document_print
    FOR EACH ROW EXECUTE FUNCTION platform.append_only();
CREATE TRIGGER trg_dispatch_load_document_print_item_append_only
    BEFORE UPDATE OR DELETE ON fulfillment.dispatch_load_document_print_item
    FOR EACH ROW EXECUTE FUNCTION platform.append_only();
CREATE TRIGGER trg_dispatch_load_document_confirmation_append_only
    BEFORE UPDATE OR DELETE ON fulfillment.dispatch_load_document_confirmation
    FOR EACH ROW EXECUTE FUNCTION platform.append_only();

-- Nobody signs for the carrier in the system any more: DISPATCHED keeps who dispatched, the plate, a shipment and a parcel.
ALTER TABLE fulfillment.dispatch_load DROP CONSTRAINT ck_dispatch_load_dispatched;
ALTER TABLE fulfillment.dispatch_load ADD CONSTRAINT ck_dispatch_load_dispatched CHECK (
    ((status = 'DISPATCHED') = (dispatched_at IS NOT NULL))
    AND (status <> 'DISPATCHED' OR (dispatched_by IS NOT NULL AND vehicle_plate IS NOT NULL
                                    AND shipment_count > 0 AND package_count > 0)));
