package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** Only customer-facing columns leave the list read; staff identities and review figures belong to the back office. */
public record CustomerContractRow(UUID id, String contractNumber, String status, UUID orderId, String orderNumber,
                                  Instant sentAt, Instant signedAt, BigDecimal totalValue,
                                  int installmentsPaid, int installmentsTotal, LocalDate nextDueDate,
                                  BigDecimal nextDueAmount) { }
