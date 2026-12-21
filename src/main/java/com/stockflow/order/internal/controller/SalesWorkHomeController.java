package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.order.internal.controller.dto.SalesWorkHomeResponse;
import com.stockflow.order.internal.service.SalesWorkHomeService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The Sales work home's ages and waits (quote follow-up A4), beside the one count per row the home already reads.
 * Guarded by {@code quotes:READ}, the permission of the home's quote rows, which every Sales role holds; the service
 * refuses a portal customer (who also holds it) and reads only the caller's own customers, so it needs no permission of
 * its own.
 */
@RestController
@RequestMapping("/api/v1/sales")
@Tag(name = "Quotes")
class SalesWorkHomeController {

    private final SalesWorkHomeService home;

    SalesWorkHomeController(SalesWorkHomeService home) {
        this.home = home;
    }

    @GetMapping("/work-home")
    @Operation(summary = "The caller's Sales work home: unanswered sent quotes, pricing requests waiting inside, and "
            + "how long the oldest item of each queue has waited",
            description = "Always over the customers the caller owns or covers today (the home's responsibleToMe); "
                    + "empty for a caller who looks after none. 403 for a portal customer. A fixed handful of reads.")
    @RequiresPermission(resource = OrderResources.QUOTES, action = Action.READ)
    public ApiResponse<SalesWorkHomeResponse> workHome(@AuthenticatedUser CurrentUser user) {
        SalesWorkHomeService.WorkHome found = home.of(user);
        return ApiResponse.ok(new SalesWorkHomeResponse(found.asOf(),
                new SalesWorkHomeResponse.UnansweredQuotes(found.unansweredQuotes().count(),
                        found.unansweredQuotes().oldestSentAt(), found.unansweredQuotes().oldestAgeDays(),
                        found.unansweredQuotes().followUpAfterDays(), found.unansweredQuotes().pastFollowUp(),
                        found.unansweredQuotes().pastSecondFollowUp()),
                found.pricingRequests().stream().map(r -> new SalesWorkHomeResponse.PricingRequestWaiting(
                        r.pricingRequestId(), r.requestNumber(), r.revisionNo(), r.customerId(), r.customerName(),
                        r.customerCode(), r.step().name(), r.holderRole().name(), r.assigneeUserId(),
                        r.assigneeName(), r.waitingSince(), r.dueAt(), r.overdue())).toList(),
                found.pricingRequestCount(), found.pricingRequestsTruncated(),
                found.queues().stream().map(q -> new SalesWorkHomeResponse.Queue(q.key(), q.count(),
                        q.oldestSince())).toList()));
    }
}
