package com.stockflow.product.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.ratelimit.RateLimit;
import com.stockflow.product.internal.service.PublicPrintFacts;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;

/**
 * Print facts for the storefront's guest pages, read without signing in. Public like the product gallery: it says
 * nothing a customer does not see in the studio once signed in, and nothing about cost or price.
 */
@RestController
@RequestMapping("/api/v1/public/print-facts")
@Tag(name = "Public")
class PublicPrintFactsController {

    private final PublicPrintFacts facts;

    PublicPrintFactsController(PublicPrintFacts facts) {
        this.facts = facts;
    }

    @GetMapping
    @Operation(summary = "Active print product types and print methods: colour limit, layouts per type, displayed "
            + "minimum order and lead time")
    @RateLimit(limit = 60, perSeconds = 60, key = RateLimit.Key.IP)
    public ResponseEntity<ApiResponse<PublicPrintFactsResponse>> facts() {
        PublicPrintFacts.Facts found = facts.facts();
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePublic())
                .body(ApiResponse.ok(PublicPrintFactsResponse.of(found)));
    }
}
