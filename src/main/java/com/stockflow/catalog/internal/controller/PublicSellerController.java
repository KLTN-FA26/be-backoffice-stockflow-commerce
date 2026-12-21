package com.stockflow.catalog.internal.controller;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.stockflow.catalog.internal.service.PublicSellerProfile;
import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.ratelimit.RateLimit;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;

/** The seller's public profile for the storefront's guest pages (footer, contact, about), read without signing in. */
@RestController
@RequestMapping("/api/v1/public/seller")
@Tag(name = "Public")
class PublicSellerController {

    private final PublicSellerProfile profiles;

    PublicSellerController(PublicSellerProfile profiles) {
        this.profiles = profiles;
    }

    @GetMapping
    @Operation(summary = "The seller's legal identity as contracts and invoices print it, and how to reach support; "
            + "blank optional fields are left out")
    @RateLimit(limit = 60, perSeconds = 60, key = RateLimit.Key.IP)
    public ResponseEntity<ApiResponse<SellerProfileResponse>> profile() {
        PublicSellerProfile.Profile p = profiles.profile();
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofMinutes(10)).cachePublic())
                .body(ApiResponse.ok(new SellerProfileResponse(p.legalName(), p.taxCode(), p.address(),
                        p.representative(), p.representativeTitle(), p.phone(), p.email(), p.website(),
                        p.supportHotline(), p.supportZalo(), p.supportEmail())));
    }

    /** A field left out of the JSON is not configured; the first five are always there. */
    @Schema(name = "PublicSellerProfile")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record SellerProfileResponse(String legalName, String taxCode, String address, String representative,
                                 String representativeTitle, String phone, String email, String website,
                                 String supportHotline, String supportZalo, String supportEmail) { }
}
