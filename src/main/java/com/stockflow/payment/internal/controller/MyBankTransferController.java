package com.stockflow.payment.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.payment.internal.domain.BankEvidence;
import com.stockflow.payment.internal.service.BankEvidenceService;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** Customer identity always comes from the token, never a request filter. */
@RestController
class MyBankTransferController {
    private final CustomerService customers;
    private final BankEvidenceService evidence;

    MyBankTransferController(CustomerService customers, BankEvidenceService evidence) {
        this.customers = customers;
        this.evidence = evidence;
    }

    @GetMapping("/api/v1/installments/me/bank-transactions")
    @Operation(summary = "My transfers recorded as my receipts, newest bank time first",
            description = "Only transfers applied to a receipt of the signed-in customer that is still RECORDED; "
                    + "status is always RECORDED. A transfer under review, one whose receipt was voided, or one that "
                    + "only hints at this customer is never listed. No review metadata or raw payload.")
    @RequiresPermission(resource = PaymentResources.INSTALLMENTS, action = Action.READ, scope = DataScope.OWN)
    public ApiResponse<PageResponse<BankEvidence.CustomerTransfer>> mine(
            @RequestParam(required = false) UUID orderId, @RequestParam(required = false) UUID installmentId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            @AuthenticatedUser CurrentUser user) {
        UUID customer = customers.findByUserId(user.userId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND)).customerId();
        return ApiResponse.ok(evidence.mine(customer, orderId, installmentId, page, size));
    }
}
