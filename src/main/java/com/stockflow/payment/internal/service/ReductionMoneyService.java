package com.stockflow.payment.internal.service;

import com.stockflow.payment.api.InstallmentOrders;
import com.stockflow.payment.api.OrderReductions;
import com.stockflow.payment.internal.domain.CustomerMoneyBook;
import com.stockflow.payment.internal.domain.CustomerPayable;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.ReductionPlan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * {@link OrderReductions}: the money of a reduction (kltn-docs 15 §4.6 step 19b, BR-37; TT-2), in the order's
 * transaction ({@code MANDATORY}) after its lock - then the installments in id order - as every money movement. The
 * order of what comes off is {@link ReductionPlan}'s; each cut is an {@code installment_reduction} row naming the
 * reduction, the excess a {@code REDUCTION} payable. Final: a reduction is not reversed (GT-43, 14/12/2026).
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class ReductionMoneyService implements OrderReductions {

    private static final Logger log = LoggerFactory.getLogger(ReductionMoneyService.class);

    private final InstallmentBook installments;
    private final CustomerMoneyBook money;
    private final InstallmentOrders orders;

    ReductionMoneyService(InstallmentBook installments, CustomerMoneyBook money, InstallmentOrders orders) {
        this.installments = installments;
        this.money = money;
        this.orders = orders;
    }

    @Override
    public void settle(SettleReductionCommand command) {
        Objects.requireNonNull(command, "command");
        BigDecimal value = command.amount().setScale(0, java.math.RoundingMode.HALF_UP);
        if (value.signum() <= 0) {
            return;
        }
        orders.lockForPayment(command.orderId());
        List<Installment> ofOrder = installments.lockOfOrder(command.orderId());
        Installment first = ofOrder.stream().filter(i -> !i.isFeeItem()).findFirst().orElse(null);
        if (first == null || money.reductionSettled(command.reductionId())) {
            return;
        }
        ReductionPlan.Result plan = ReductionPlan.of(ofOrder, command.deliveryBatchIds(), value);
        Map<UUID, Installment> byId = ofOrder.stream().collect(Collectors.toMap(Installment::id, Function.identity()));
        for (ReductionPlan.Cut cut : plan.cuts()) {
            Installment installment = byId.get(cut.installmentId());
            installment.reduce(cut.amount(), command.at());
            installments.save(installment);
            money.insertReduction(command.reductionId(), installment.id(), cut.amount());
        }
        if (plan.excess().signum() > 0) {
            money.insert(CustomerPayable.ofReduction(first, command.reductionId(), plan.excess(), command.at()));
        }
        log.info("Order {}: reduction {} of {} took {} off {} installment(s), {} payable to the customer",
                first.orderNumber(), command.reductionId(), value, plan.applied(), plan.cuts().size(), plan.excess());
    }
}
