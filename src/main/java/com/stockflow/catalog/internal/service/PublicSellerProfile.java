package com.stockflow.catalog.internal.service;

import com.stockflow.common.config.SellerProperties;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.springframework.stereotype.Service;

/**
 * The seller as the storefront's guest pages show it: exactly the legal identity a contract and an e-invoice print -
 * read from the one source those documents read ({@link SellerProperties}, {@code stockflow.seller.*}), so the site and
 * the papers of a sale cannot name two companies - plus the optional ways to reach support.
 *
 * <p>The bank account is left out: customers learn where to pay from their contract and the payment screen, signed in,
 * and an account number on a public page invites forged payment instructions. Blank letterhead fields are left out
 * (null), as the papers leave them off.</p>
 */
@Service
public class PublicSellerProfile {

    private final SellerProperties seller;
    private final StorefrontSupportProperties support;

    PublicSellerProfile(SellerProperties seller, StorefrontSupportProperties support) {
        this.seller = seller;
        this.support = support;
    }

    public record Profile(String legalName, String taxCode, String address, String representative,
                          String representativeTitle, String phone, String email, String website,
                          String supportHotline, String supportZalo, String supportEmail) { }

    /**
     * @throws BusinessException {@code SELLER_PROFILE_UNAVAILABLE} (503) while the legal identity is not configured,
     *         as a contract or an invoice would be refused: a half-named company is not shown
     */
    public Profile profile() {
        if (!seller.complete()) {
            throw new BusinessException(ErrorCode.SELLER_PROFILE_UNAVAILABLE,
                    "stockflow.seller.* is not configured in this deployment");
        }
        return new Profile(seller.name().strip(), seller.taxCode().strip(), seller.address().strip(),
                seller.representative().strip(), seller.representativeTitle().strip(), filled(seller.phone()),
                filled(seller.email()), filled(seller.website()), filled(support.hotline()), filled(support.zalo()),
                filled(support.email()));
    }

    private static String filled(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
