package com.stockflow.payment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.payment.internal.entity.BankOpeningBalanceJpaEntity;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

interface BankOpeningBalanceJpaRepository extends BaseJpaRepository<BankOpeningBalanceJpaEntity> {

    Optional<BankOpeningBalanceJpaEntity> findByAccountNumberAndBalanceOn(String accountNumber, LocalDate balanceOn);

    Optional<BankOpeningBalanceJpaEntity> findFirstByAccountNumberAndBalanceOnLessThanEqualOrderByBalanceOnDesc(
            String accountNumber, LocalDate day);

    List<BankOpeningBalanceJpaEntity> findByAccountNumberOrderByBalanceOnDesc(String accountNumber);
}
