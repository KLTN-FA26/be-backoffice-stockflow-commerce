package com.stockflow.fulfillment.internal.domain;

/**
 * What a stored load plan preview (XEP-THU) would do when accepted. Mapped {@code EnumType.STRING}
 * ({@code ck_load_plan_preview_kind}).
 */
public enum LoadPlanPreviewKind {
    /** The whole plan calculated again as it is: {@code LoadPlan#applyCalculation}. */
    PLAN,
    /** The whole plan calculated again after its shipments, vehicle types and mode changed: inputs, then calculation. */
    PLAN_WITH_INPUTS,
    /** One vehicle solved again, optionally with parcels from the tray: {@code LoadPlan#applyVehicleRecalculation}. */
    VEHICLE
}
