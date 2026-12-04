package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * The warehouse confirms the handover of a vehicle (kltn-docs 09 §4.2 step 8; decisions XUAT4-TICK, XUAT3-BG 04/12/2026):
 * it printed the vehicle's document pack ({@code POST /loads/{id}/document-pack}), ticked every document and confirms.
 * The signatures are on the paper: no signer, signature reference or "signed" flag is sent or kept. The time is the
 * server's.
 *
 * @param version            the load's version on the screen (409 OPTIMISTIC_LOCK if it changed since)
 * @param printId            the print of the pack that was ticked: {@code documentPack.printId} of the load. It must be
 *                           the latest and the load must still say what it printed (409 LOAD_DOCUMENTS_NOT_PRINTED /
 *                           LOAD_DOCUMENTS_OUTDATED)
 * @param confirmedDocuments the {@code key} of every document of that print ({@code documentPack.documents[].key}), all
 *                           of them and no other (409 LOAD_DOCUMENTS_NOT_CONFIRMED, {@code details.missing})
 * @param note               optional, kept on the load
 */
public record HandoverRequest(@NotNull Long version,
                              @NotNull UUID printId,
                              @NotNull List<@Size(max = 80) String> confirmedDocuments,
                              @Size(max = 500) String note) {
}
