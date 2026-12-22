package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.QuoteFollowUpTimes;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * The quote follow-up's two durations (plan ban-hang 2026-12-21), read once: three days each unless configured, the
 * same as a contract left unsigned ({@code stockflow.order.follow-up.unsigned-contract-after}). A non-positive value
 * stops the application at start-up rather than reminding everybody of everything.
 */
@Configuration(proxyBeanMethods = false)
class QuoteFollowUpConfig {

    @Bean
    QuoteFollowUpTimes quoteFollowUpTimes(
            @Value("${stockflow.order.quote-follow-up.expiry-lead:P3D}") Duration expiryLead,
            @Value("${stockflow.order.quote-follow-up.unanswered-after:P3D}") Duration unansweredAfter) {
        return new QuoteFollowUpTimes(expiryLead, unansweredAfter);
    }
}
