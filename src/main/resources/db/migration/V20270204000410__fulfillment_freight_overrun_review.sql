-- =============================================================================
-- Requests to book a vehicle at a price at or above its trip's budget plus the threshold (VC-11, VC-12;
-- HOP-DONG-API §1.10, §2.3, §3.4 F5-F10). The dispatcher asks with a note; the Sales Manager (a holder of
-- fulfillment-freight-overruns:APPROVE) approves or rejects it, never their own request (four eyes); the dispatcher may
-- withdraw it while it waits. An APPROVED review lets a booking of the same load, carrier and budget through at a price
-- up to the approved one, also after a booking is cancelled (O-11); the goods on the vehicle changing (another budget),
-- another carrier or a higher price needs a new request.
--
-- Each rule is stated twice: in the aggregate (FreightOverrunReview, FreightOverrunRule) and here. At most one request
-- waits per load (uk_freight_overrun_review_pending), the last defence behind the service's check under the load's lock.
-- =============================================================================

CREATE TABLE fulfillment.freight_overrun_review (
    id                UUID          NOT NULL,
    request_id        UUID          NOT NULL,
    load_id           UUID          NOT NULL,
    carrier_id        UUID          NOT NULL,
    status            VARCHAR(16)   NOT NULL,
    price_excl_vat    NUMERIC(19,4) NOT NULL,
    price_source      VARCHAR(24)   NOT NULL,
    service_code      VARCHAR(64),
    pickup_at         TIMESTAMPTZ,
    freight_budget    NUMERIC(19,4) NOT NULL,
    budget_status     VARCHAR(8)    NOT NULL,
    threshold_percent NUMERIC(5,2)  NOT NULL,
    overrun_percent   NUMERIC(9,2),
    request_note      VARCHAR(500)  NOT NULL,
    requested_by      UUID          NOT NULL,
    requested_at      TIMESTAMPTZ   NOT NULL,
    decided_by        UUID,
    decided_at        TIMESTAMPTZ,
    decision_note     VARCHAR(500),
    version           BIGINT        NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    created_by        VARCHAR(100),
    last_modified_at  TIMESTAMPTZ,
    last_modified_by  VARCHAR(100),
    CONSTRAINT pk_freight_overrun_review PRIMARY KEY (id),
    CONSTRAINT uk_freight_overrun_review_request UNIQUE (request_id),
    CONSTRAINT fk_freight_overrun_review_load FOREIGN KEY (load_id) REFERENCES fulfillment.dispatch_load (id),
    CONSTRAINT fk_freight_overrun_review_carrier FOREIGN KEY (carrier_id) REFERENCES fulfillment.carrier (id),
    CONSTRAINT fk_freight_overrun_review_requested_by FOREIGN KEY (requested_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_freight_overrun_review_decided_by FOREIGN KEY (decided_by) REFERENCES identity.app_user (id),
    CONSTRAINT ck_freight_overrun_review_status CHECK (status IN ('REQUESTED', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT ck_freight_overrun_review_source CHECK (price_source IN ('CARRIER_ESTIMATE', 'DISPATCHER')),
    CONSTRAINT ck_freight_overrun_review_service CHECK ((price_source = 'CARRIER_ESTIMATE') = (service_code IS NOT NULL)),
    CONSTRAINT ck_freight_overrun_review_amounts CHECK (price_excl_vat > 0 AND freight_budget >= 0
        AND threshold_percent BETWEEN 0 AND 100),
    CONSTRAINT ck_freight_overrun_review_budget_status CHECK (budget_status IN ('FULL', 'PARTIAL')),
    CONSTRAINT ck_freight_overrun_review_needed CHECK (price_excl_vat * 100 >= freight_budget * (100 + threshold_percent)),
    CONSTRAINT ck_freight_overrun_review_note CHECK (btrim(request_note) <> ''),
    CONSTRAINT ck_freight_overrun_review_decided CHECK ((status = 'REQUESTED') = (decided_at IS NULL)
        AND (decided_at IS NULL) = (decided_by IS NULL)),
    CONSTRAINT ck_freight_overrun_review_rejected CHECK (status <> 'REJECTED'
        OR COALESCE(btrim(decision_note), '') <> ''),
    CONSTRAINT ck_freight_overrun_review_decision_note CHECK (decision_note IS NULL OR btrim(decision_note) <> ''),
    CONSTRAINT ck_freight_overrun_review_four_eyes CHECK (status NOT IN ('APPROVED', 'REJECTED')
        OR decided_by <> requested_by)
);
CREATE UNIQUE INDEX uk_freight_overrun_review_pending ON fulfillment.freight_overrun_review (load_id)
    WHERE status = 'REQUESTED';
CREATE INDEX ix_freight_overrun_review_status ON fulfillment.freight_overrun_review (status, requested_at, id);
CREATE INDEX ix_freight_overrun_review_load ON fulfillment.freight_overrun_review (load_id, requested_at DESC);
CREATE INDEX ix_freight_overrun_review_carrier ON fulfillment.freight_overrun_review (carrier_id);
CREATE INDEX ix_freight_overrun_review_requested_by ON fulfillment.freight_overrun_review (requested_by);
CREATE INDEX ix_freight_overrun_review_decided_by ON fulfillment.freight_overrun_review (decided_by)
    WHERE decided_by IS NOT NULL;

COMMENT ON TABLE fulfillment.freight_overrun_review IS 'VC-12: a request to book a load''s vehicle at a price at or above its trip''s budget plus the threshold; the Sales Manager approves or rejects it (never their own). An approval covers bookings of the same load, carrier and budget up to the approved price.';
COMMENT ON COLUMN fulfillment.freight_overrun_review.request_id IS 'HOP-DONG-API F5: the client''s id of the request; the same id again answers the same review.';
COMMENT ON COLUMN fulfillment.freight_overrun_review.price_excl_vat IS 'VC-11, VC-12: the price asked for, excluding VAT: the API carrier''s estimate of the planned vehicle less its VAT, or the price the dispatcher agreed (O-8).';
COMMENT ON COLUMN fulfillment.freight_overrun_review.price_source IS 'CARRIER_ESTIMATE (an API carrier, with its service code) or DISPATCHER (typed by the dispatcher).';
COMMENT ON COLUMN fulfillment.freight_overrun_review.freight_budget IS 'VC-11: the trip''s budget when asked - the per-carton budgets of the cartons on the vehicle, summed and rounded once. An approval covers only a booking whose trip budget still equals it (the goods did not change).';
COMMENT ON COLUMN fulfillment.freight_overrun_review.budget_status IS 'FULL: every carton on the vehicle has a budget; PARTIAL: some do (the others count 0, O-9). A trip with none (NONE) is never checked, so never reviewed.';
COMMENT ON COLUMN fulfillment.freight_overrun_review.threshold_percent IS 'VC-12, VC-14: the overrun threshold read when asked.';
COMMENT ON COLUMN fulfillment.freight_overrun_review.overrun_percent IS 'How far over the budget the price is, 2 decimals; null for a budget of 0.';
COMMENT ON COLUMN fulfillment.freight_overrun_review.decision_note IS 'Optional with an approval, required with a rejection (the reason the dispatcher is told).';
