package com.stockflow.catalog.internal.service;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How customers reach support from the storefront ({@code stockflow.catalog.support}): optional, each blank by default
 * and then left out of the public seller profile. Apart from {@code stockflow.seller.*} on purpose: those are what a
 * contract and an invoice print, and a chat handle has no place on either.
 *
 * @param hotline as it is printed: "1900 1234"
 * @param zalo    a Zalo phone number or Official Account link
 * @param email   the support mailbox, which need not be the company's legal e-mail
 */
@ConfigurationProperties(prefix = "stockflow.catalog.support")
public record StorefrontSupportProperties(String hotline, String zalo, String email) {
}
