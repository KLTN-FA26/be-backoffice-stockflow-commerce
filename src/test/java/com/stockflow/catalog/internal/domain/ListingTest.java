package com.stockflow.catalog.internal.domain;
import com.stockflow.common.error.BusinessException;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class ListingTest {
    @Test void vietnameseSlugIsCanonicalAndBlankSlugIsRejected() {
        assertThat(Listing.normalizeSlug("  Bàn Gỗ Đẹp  ")).isEqualTo("ban-go-dep");
        assertThatThrownBy(() -> Listing.normalizeSlug("!!!")).isInstanceOf(BusinessException.class);
    }
}
