package com.stockflow.payment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** {@code payment.bank_opening_balance}: the company account's balance at the start of a day, as the Accountant typed it. */
@Entity
@Table(name = "bank_opening_balance", schema = "payment")
public class BankOpeningBalanceJpaEntity extends BaseEntity {

    @Column(name = "account_number", nullable = false, updatable = false, length = 32)
    private String accountNumber;

    @Column(name = "balance_on", nullable = false, updatable = false)
    private LocalDate balanceOn;

    @Column(name = "balance", nullable = false, precision = 19, scale = 4)
    private BigDecimal balance;

    @Column(name = "note", length = 500)
    private String note;

    @Column(name = "entered_by", nullable = false)
    private UUID enteredBy;

    @Column(name = "entered_at", nullable = false)
    private Instant enteredAt;

    protected BankOpeningBalanceJpaEntity() {
    }

    public BankOpeningBalanceJpaEntity(UUID id, String accountNumber, LocalDate balanceOn, BigDecimal balance,
                                       String note, UUID enteredBy, Instant enteredAt) {
        super(id);
        this.accountNumber = accountNumber;
        this.balanceOn = balanceOn;
        this.balance = balance;
        this.note = note;
        this.enteredBy = enteredBy;
        this.enteredAt = enteredAt;
    }

    /** The same day typed again: what the Accountant types is all that changes. */
    public void replace(BigDecimal balance, String note, UUID enteredBy, Instant enteredAt) {
        this.balance = balance;
        this.note = note;
        this.enteredBy = enteredBy;
        this.enteredAt = enteredAt;
    }

    public String getAccountNumber() { return accountNumber; }
    public LocalDate getBalanceOn() { return balanceOn; }
    public BigDecimal getBalance() { return balance; }
    public String getNote() { return note; }
    public UUID getEnteredBy() { return enteredBy; }
    public Instant getEnteredAt() { return enteredAt; }
}
