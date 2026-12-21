package com.stockflow.customer.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.ratelimit.RateLimit;
import com.stockflow.customer.internal.controller.dto.RequestPasswordResetRequest;
import com.stockflow.customer.internal.controller.dto.ResetPasswordRequest;
import com.stockflow.customer.internal.service.PortalPasswordResetService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * "Forgot password" for storefront customers. Both endpoints are anonymous by nature (the customer cannot sign in) and
 * are opened for POST alone in the security configuration; the reset link is the authorisation of the second.
 *
 * <p>Asking for a link answers 202 with no body whether or not the address belongs to an account, so the endpoint
 * cannot be used to learn who is a customer. Both are rate limited per address ({@link RateLimit.Key#IP}): there is
 * no user yet, and keying by the e-mail typed would let anyone exhaust a victim's budget.</p>
 */
@RestController
@RequestMapping("/api/v1/customers")
class PortalPasswordResetController {

    private final PortalPasswordResetService resets;

    PortalPasswordResetController(PortalPasswordResetService resets) {
        this.resets = resets;
    }

    @PostMapping("/password-reset-requests")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @RateLimit(limit = 5, perSeconds = 300, key = RateLimit.Key.IP)
    public ApiResponse<Void> request(@Valid @RequestBody RequestPasswordResetRequest request) {
        resets.request(request.email());
        return ApiResponse.ok();
    }

    @PostMapping("/password-reset")
    @RateLimit(limit = 10, perSeconds = 60, key = RateLimit.Key.IP)
    public ApiResponse<Void> reset(@Valid @RequestBody ResetPasswordRequest request) {
        resets.reset(request.token(), request.password());
        return ApiResponse.ok();
    }
}
