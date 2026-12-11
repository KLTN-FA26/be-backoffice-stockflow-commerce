-- =============================================================================
-- The company's drivers, each with a profile kept by one warehouse (kltn-docs 09 §3 DriverProfile, BR-48;
-- open-questions XR-1; owner decisions 11/12/2026 on the board, impl-giao-p1-q1..q5). Module: fulfillment.
--
-- A driver is a staff account of the role DRIVER (V20270328000100) that the System Admin created and assigned to
-- warehouses. The warehouse manager of a warehouse gives such an account a profile there: the driving licence class
-- (Road Traffic Order and Safety Law 2024: B, C1, C, D1, D2, D, BE, C1E, CE, D1E, D2E, DE), a phone number to call
-- on the road and a status, ACTIVE (Đang làm) or INACTIVE (Ngưng). One profile per account (uk_driver_profile_user);
-- the name shown is the account's, read through identity :: api, never copied here.
--
-- The profile's warehouse must be one the account is assigned to (q5). That spans two schemas, so the service checks
-- it when the profile is made or moved; when the System Admin later takes the warehouse off the account, the profile
-- stays and the list flags it ("Lệch kho") - such a driver will not be put on a load (delivery round P2). A profile
-- changes warehouse only by a transfer, like a vehicle: one step, a reason required, the destination's managers told.
--
-- driver_profile_change keeps every change (BR-48 "lưu nhật ký sửa"): the profile as it was after the change, the
-- warehouse it came from on a transfer, and the reason (required on a transfer and when the driver is stopped). It is
-- append-only. Its warehouses and its author get their keys in V20270328000500, as vehicle_change's did.
-- =============================================================================

CREATE TABLE fulfillment.driver_profile (
    id                uuid                     NOT NULL,
    user_id           uuid                     NOT NULL,
    warehouse_id      uuid                     NOT NULL,
    license_class     character varying(4)     NOT NULL,
    phone             character varying(32)    NOT NULL,
    status            character varying(16)    DEFAULT 'ACTIVE' NOT NULL,
    note              character varying(500),
    version           bigint                   DEFAULT 0 NOT NULL,
    created_at        timestamp with time zone DEFAULT now() NOT NULL,
    created_by        character varying(100),
    last_modified_at  timestamp with time zone,
    last_modified_by  character varying(100),
    CONSTRAINT pk_driver_profile PRIMARY KEY (id),
    CONSTRAINT uk_driver_profile_user UNIQUE (user_id),
    CONSTRAINT ck_driver_profile_license_class CHECK (license_class IN ('B', 'C1', 'C', 'D1', 'D2', 'D', 'BE', 'C1E',
                                                                        'CE', 'D1E', 'D2E', 'DE')),
    CONSTRAINT ck_driver_profile_phone CHECK (phone ~ '^\+?[0-9]{8,15}$'),
    CONSTRAINT ck_driver_profile_status CHECK (status IN ('ACTIVE', 'INACTIVE')),
    CONSTRAINT fk_driver_profile_user FOREIGN KEY (user_id) REFERENCES identity.app_user (id),
    CONSTRAINT fk_driver_profile_warehouse FOREIGN KEY (warehouse_id) REFERENCES warehouse.warehouse (id)
);

-- The list by warehouse, and the ACTIVE drivers of a warehouse a load may be given (P2).
CREATE INDEX ix_driver_profile_warehouse_status ON fulfillment.driver_profile (warehouse_id, status);

CREATE TABLE fulfillment.driver_profile_change (
    id                 uuid                     NOT NULL,
    driver_profile_id  uuid                     NOT NULL,
    kind               character varying(16)    NOT NULL,
    warehouse_id       uuid                     NOT NULL,
    from_warehouse_id  uuid,
    license_class      character varying(4)     NOT NULL,
    phone              character varying(32)    NOT NULL,
    status             character varying(16)    NOT NULL,
    note               character varying(500),
    reason             character varying(500),
    changed_by_user_id uuid,
    version            bigint                   DEFAULT 0 NOT NULL,
    created_at         timestamp with time zone DEFAULT now() NOT NULL,
    created_by         character varying(100),
    last_modified_at   timestamp with time zone,
    last_modified_by   character varying(100),
    CONSTRAINT pk_driver_profile_change PRIMARY KEY (id),
    CONSTRAINT ck_driver_profile_change_kind CHECK (kind IN ('CREATED', 'UPDATED', 'STATUS', 'TRANSFERRED')),
    -- A transfer names where from and why; nothing else names a source warehouse.
    CONSTRAINT ck_driver_profile_change_transfer CHECK (
        (kind = 'TRANSFERRED') = (from_warehouse_id IS NOT NULL)
        AND (kind <> 'TRANSFERRED' OR reason IS NOT NULL)),
    -- A reason is a transfer's or a status change's; stopping a driver always gives one.
    CONSTRAINT ck_driver_profile_change_reason CHECK (
        (reason IS NULL OR kind IN ('STATUS', 'TRANSFERRED'))
        AND (kind <> 'STATUS' OR status <> 'INACTIVE' OR reason IS NOT NULL)),
    CONSTRAINT fk_driver_profile_change_profile FOREIGN KEY (driver_profile_id)
        REFERENCES fulfillment.driver_profile (id)
);

CREATE INDEX ix_driver_profile_change_profile ON fulfillment.driver_profile_change (driver_profile_id, created_at DESC);

CREATE TRIGGER tg_driver_profile_change_append_only BEFORE DELETE OR UPDATE ON fulfillment.driver_profile_change
    FOR EACH ROW EXECUTE FUNCTION platform.append_only();
