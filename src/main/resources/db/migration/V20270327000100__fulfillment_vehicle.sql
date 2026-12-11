-- =============================================================================
-- The company's own vehicles, each kept by one warehouse (kltn-docs 09 BR-48, BR-12; open-questions XR-1, owner
-- decision 10/12/2026). Module: fulfillment.
--
-- The company delivers with its own trucks only (XR-0). A vehicle is a plate, a vehicle type of the catalogue and the
-- warehouse it belongs to, with a status: AVAILABLE (Sẵn sàng), MAINTENANCE (Bảo dưỡng), INACTIVE (Ngưng). The
-- warehouse manager of that warehouse declares and changes it, and moves it to another warehouse in one step (owner
-- decisions 10/12/2026 on the board: the source warehouse's manager moves it, a reason is required, the destination's
-- managers are told; no "in transfer" state).
--
-- How many vehicles of a type a load plan may use (BR-12) is now the number of AVAILABLE vehicles of that type at the
-- plan's warehouse; vehicle_type.available_count and vehicle_type.rental_price are no longer written by the API and
-- stay as read-only history until the migrations of the delivery rounds are designed together (owner, 10/12/2026).
--
-- plate is the plate as the manager typed it (upper-cased, trimmed); plate_key is that plate with everything but
-- letters and digits removed, so "29C-123.45", "29C 12345" and "29c12345" are the same vehicle: uk_vehicle_plate_key.
--
-- vehicle_change keeps every change of a vehicle (BR-48 "lưu nhật ký sửa"): the vehicle as it was after the change,
-- the warehouse it came from on a transfer, and the reason (required on a transfer).
-- =============================================================================

CREATE TABLE fulfillment.vehicle (
    id                uuid                     NOT NULL,
    plate             character varying(20)    NOT NULL,
    plate_key         character varying(20)    NOT NULL,
    vehicle_type_id   uuid                     NOT NULL,
    warehouse_id      uuid                     NOT NULL,
    status            character varying(16)    DEFAULT 'AVAILABLE' NOT NULL,
    note              character varying(500),
    version           bigint                   DEFAULT 0 NOT NULL,
    created_at        timestamp with time zone DEFAULT now() NOT NULL,
    created_by        character varying(100),
    last_modified_at  timestamp with time zone,
    last_modified_by  character varying(100),
    CONSTRAINT pk_vehicle PRIMARY KEY (id),
    CONSTRAINT uk_vehicle_plate_key UNIQUE (plate_key),
    CONSTRAINT ck_vehicle_status CHECK (status IN ('AVAILABLE', 'MAINTENANCE', 'INACTIVE')),
    CONSTRAINT ck_vehicle_plate_key CHECK (plate_key ~ '^[A-Z0-9]{5,12}$'),
    CONSTRAINT fk_vehicle_vehicle_type FOREIGN KEY (vehicle_type_id) REFERENCES fulfillment.vehicle_type (id),
    CONSTRAINT fk_vehicle_warehouse FOREIGN KEY (warehouse_id) REFERENCES warehouse.warehouse (id)
);

-- The count of BR-12 (warehouse, type, AVAILABLE) and the list by warehouse.
CREATE INDEX ix_vehicle_warehouse_type_status ON fulfillment.vehicle (warehouse_id, vehicle_type_id, status);
CREATE INDEX ix_vehicle_vehicle_type ON fulfillment.vehicle (vehicle_type_id);

CREATE TABLE fulfillment.vehicle_change (
    id                 uuid                     NOT NULL,
    vehicle_id         uuid                     NOT NULL,
    kind               character varying(16)    NOT NULL,
    plate              character varying(20)    NOT NULL,
    vehicle_type_id    uuid                     NOT NULL,
    warehouse_id       uuid                     NOT NULL,
    from_warehouse_id  uuid,
    status             character varying(16)    NOT NULL,
    note               character varying(500),
    reason             character varying(500),
    changed_by_user_id uuid,
    version            bigint                   DEFAULT 0 NOT NULL,
    created_at         timestamp with time zone DEFAULT now() NOT NULL,
    created_by         character varying(100),
    last_modified_at   timestamp with time zone,
    last_modified_by   character varying(100),
    CONSTRAINT pk_vehicle_change PRIMARY KEY (id),
    CONSTRAINT ck_vehicle_change_kind CHECK (kind IN ('CREATED', 'UPDATED', 'STATUS', 'TRANSFERRED')),
    CONSTRAINT ck_vehicle_change_transfer CHECK (
        (kind = 'TRANSFERRED') = (from_warehouse_id IS NOT NULL AND reason IS NOT NULL)),
    CONSTRAINT fk_vehicle_change_vehicle FOREIGN KEY (vehicle_id) REFERENCES fulfillment.vehicle (id)
);

CREATE INDEX ix_vehicle_change_vehicle ON fulfillment.vehicle_change (vehicle_id, created_at DESC);
