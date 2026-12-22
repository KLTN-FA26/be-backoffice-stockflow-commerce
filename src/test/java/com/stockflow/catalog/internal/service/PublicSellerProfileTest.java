package com.stockflow.catalog.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.config.SellerProperties;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PublicSellerProfileTest {

    private static final SellerProperties SELLER = new SellerProperties("CÔNG TY TNHH STOCKFLOWCOMMERCE", "0312345678",
            "Số 268 Đường số 7", "Trần Quốc An", "Giám đốc", "(028) 3765 0000", " ", null, "0071001234567",
            "Vietcombank", "Bình Tây", "Thành phố Hồ Chí Minh", null);

    @Test
    void theLegalIdentityAsThePapersPrintItBlankOnesLeftOutAndNoBankAccount() throws Exception {
        var profile = new PublicSellerProfile(SELLER, new StorefrontSupportProperties("1900 1234", "", null)).profile();
        assertThat(profile.legalName()).isEqualTo(SELLER.name());
        assertThat(profile.taxCode()).isEqualTo("0312345678");
        assertThat(profile.phone()).isEqualTo("(028) 3765 0000");
        assertThat(profile.email()).isNull();
        assertThat(profile.website()).isNull();
        assertThat(profile.supportHotline()).isEqualTo("1900 1234");
        assertThat(profile.supportZalo()).isNull();
        String json = new ObjectMapper().writeValueAsString(profile);
        assertThat(json).doesNotContain("0071001234567").doesNotContain("Vietcombank");
    }

    @Test
    void anUnconfiguredSellerIsNotShownHalfNamed() {
        var blank = new SellerProperties("X", "", "", "", "");
        assertThatThrownBy(() -> new PublicSellerProfile(blank, new StorefrontSupportProperties(null, null, null))
                .profile()).extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.SELLER_PROFILE_UNAVAILABLE);
    }
}
