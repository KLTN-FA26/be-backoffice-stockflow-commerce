package com.stockflow.payment.internal.repository;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.payment.internal.domain.BankOpeningBalance;
import com.stockflow.payment.internal.domain.BankOpeningBalances;
import com.stockflow.payment.internal.entity.BankOpeningBalanceJpaEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * {@link BankOpeningBalances} over {@link BankOpeningBalanceJpaEntity}. Two Accountants typing a day nobody typed yet
 * at the same moment is refused by {@code uk_bank_opening_balance_day}, which this turns into the answer a stale
 * version gets (409 {@code OPTIMISTIC_LOCK}) rather than a 500.
 */
@Repository
class BankOpeningBalancesAdapter implements BankOpeningBalances {

    private final BankOpeningBalanceJpaRepository rows;
    private final EntityManager entityManager;

    BankOpeningBalancesAdapter(BankOpeningBalanceJpaRepository rows, EntityManager entityManager) {
        this.rows = rows;
        this.entityManager = entityManager;
    }

    @Override
    public Optional<BankOpeningBalance> find(String accountNumber, LocalDate day) {
        return rows.findByAccountNumberAndBalanceOn(accountNumber, day).map(BankOpeningBalancesAdapter::toDomain);
    }

    @Override
    public Optional<BankOpeningBalance> lock(String accountNumber, LocalDate day) {
        // Refreshed under the lock, or an entity already in the persistence context would be read as it was before it.
        return rows.findByAccountNumberAndBalanceOn(accountNumber, day).map(row -> {
            entityManager.refresh(row, LockModeType.PESSIMISTIC_WRITE);
            return toDomain(row);
        });
    }

    @Override
    public Optional<BankOpeningBalance> latestOnOrBefore(String accountNumber, LocalDate day) {
        return rows.findFirstByAccountNumberAndBalanceOnLessThanEqualOrderByBalanceOnDesc(accountNumber, day)
                .map(BankOpeningBalancesAdapter::toDomain);
    }

    @Override
    public List<BankOpeningBalance> history(String accountNumber) {
        return rows.findByAccountNumberOrderByBalanceOnDesc(accountNumber).stream()
                .map(BankOpeningBalancesAdapter::toDomain).toList();
    }

    @Override
    public BankOpeningBalance save(BankOpeningBalance balance) {
        BankOpeningBalanceJpaEntity row = rows.findById(balance.id()).orElse(null);
        if (row == null) {
            row = new BankOpeningBalanceJpaEntity(balance.id(), balance.accountNumber(), balance.balanceOn(),
                    balance.balance(), balance.note(), balance.enteredBy(), balance.enteredAt());
        } else if (row.getVersion() != balance.version()) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "The opening balance of %s changed since it was read".formatted(balance.balanceOn()));
        } else {
            row.replace(balance.balance(), balance.note(), balance.enteredBy(), balance.enteredAt());
        }
        try {
            return toDomain(rows.saveAndFlush(row));
        } catch (DataIntegrityViolationException raced) {
            if (String.valueOf(raced.getMessage()).contains("uk_bank_opening_balance_day")) {
                throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                        "The opening balance of %s was typed meanwhile".formatted(balance.balanceOn()));
            }
            throw raced;
        }
    }

    private static BankOpeningBalance toDomain(BankOpeningBalanceJpaEntity e) {
        return new BankOpeningBalance(e.getId(), e.getAccountNumber(), e.getBalanceOn(), e.getBalance(), e.getNote(),
                e.getEnteredBy(), e.getEnteredAt(), e.getVersion());
    }
}
