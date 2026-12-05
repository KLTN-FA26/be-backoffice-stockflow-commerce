package com.stockflow.reporting.internal.domain;

import com.stockflow.payment.api.AccountingReadModel.DebtEvent;
import com.stockflow.payment.api.AccountingReadModel.DebtKind;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Read-only projection of K3 installment debt. Opening + sum(debit - credit) = closing, per currency.
 * Only reached signing/after-delivery/fee installments contribute to K3; prepayments reduce debt when reached.
 * Reductions/receipts cannot make an installment's owed balance negative. Refundable cash belongs to settlements,
 * not K3 debt, so settlements/refunds are visible informational lines; their fee charges/reductions carry the debt.
 * No date is inferred for withdrawn/redated milestone history that the operational tables no longer retain.
 */
public final class AccountingLedger {
    private AccountingLedger() { }

    public record Row(DebtEvent evidence, BigDecimal debit, BigDecimal credit, BigDecimal runningBalance) { }
    public record Balance(String currency, BigDecimal opening, BigDecimal debits, BigDecimal credits,
                          BigDecimal closing) { }
    public record Result(List<Row> rows, List<Balance> balances, List<DebtEvent> undatedEvidence) { }

    private static final class Item {
        BigDecimal amount = BigDecimal.ZERO;
        BigDecimal paid = BigDecimal.ZERO;
        BigDecimal reduced = BigDecimal.ZERO;
        boolean charged;
        boolean cancelled;

        BigDecimal owed() {
            return charged && !cancelled ? amount.subtract(paid).subtract(reduced).max(BigDecimal.ZERO)
                    : BigDecimal.ZERO;
        }

        void apply(DebtEvent event) {
            switch (event.kind()) {
                case CHARGE -> { amount = event.amount(); charged = true; }
                case RECEIPT -> paid = paid.add(event.amount());
                case RECEIPT_VOIDED -> paid = paid.subtract(event.amount());
                case REDUCTION -> reduced = reduced.add(event.amount());
                case CANCELLED -> cancelled = true;
                default -> { /* Settlement and refund cash is outside installment debt. */ }
            }
        }
    }

    public static Result project(List<DebtEvent> evidence, LocalDate from, LocalDate to) {
        Map<UUID, Item> items = new HashMap<>();
        Map<String, BigDecimal> running = new TreeMap<>();
        Map<String, BigDecimal> opening = new TreeMap<>();
        Map<String, BigDecimal> debits = new TreeMap<>();
        Map<String, BigDecimal> credits = new TreeMap<>();
        List<Row> rows = new ArrayList<>();
        List<DebtEvent> dated = evidence.stream().filter(e -> e.date() != null && !e.date().isAfter(to))
                .sorted(Comparator.comparing(DebtEvent::date).thenComparing(DebtEvent::kind)
                        .thenComparing(DebtEvent::key)).toList();
        for (DebtEvent event : dated) {
            BigDecimal delta = BigDecimal.ZERO;
            if (event.affectsOwed() && event.installmentId() != null) {
                Item item = items.computeIfAbsent(event.installmentId(), ignored -> new Item());
                BigDecimal before = item.owed();
                item.apply(event);
                delta = item.owed().subtract(before);
            }
            running.merge(event.currency(), delta, BigDecimal::add);
            if (event.date().isBefore(from)) {
                opening.merge(event.currency(), delta, BigDecimal::add);
            } else {
                BigDecimal debit = delta.max(BigDecimal.ZERO);
                BigDecimal credit = delta.negate().max(BigDecimal.ZERO);
                debits.merge(event.currency(), debit, BigDecimal::add);
                credits.merge(event.currency(), credit, BigDecimal::add);
                rows.add(new Row(event, debit, credit, running.get(event.currency())));
            }
        }
        List<Balance> balances = running.entrySet().stream().map(e -> new Balance(e.getKey(),
                opening.getOrDefault(e.getKey(), BigDecimal.ZERO), debits.getOrDefault(e.getKey(), BigDecimal.ZERO),
                credits.getOrDefault(e.getKey(), BigDecimal.ZERO), e.getValue())).toList();
        return new Result(List.copyOf(rows), balances, evidence.stream().filter(e -> e.date() == null).toList());
    }

    /** Gross amount reached in the period, including signing and fees; before-delivery is outside K3. */
    public static BigDecimal reached(List<DebtEvent> evidence, String currency, LocalDate from, LocalDate to) {
        return evidence.stream().filter(e -> e.affectsOwed() && e.kind() == DebtKind.CHARGE
                        && currency.equals(e.currency()) && e.date() != null
                        && !e.date().isBefore(from) && !e.date().isAfter(to))
                .map(DebtEvent::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
