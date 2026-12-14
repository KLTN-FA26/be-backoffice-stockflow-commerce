package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.domain.TripCode;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Making the trip code (09 BR-24, §4.4; layout NC-2, NC-2c): the company code is a setting, the day is the Vietnamese
 * one, the sequence is the counter row's; a code typed or scanned in the system's layout with a wrong check digit is
 * refused.
 */
class TripCodesTest {

    private static final UUID HAN = UUID.randomUUID();

    private TripCodes codes(String company, Number... sequences) {
        EntityManager em = sequences.length == 0 ? mock(EntityManager.class)
                : com.stockflow.support.TripAssignments.counterOf(sequences);
        return new TripCodes(em, company);
    }

    @Test
    @DisplayName("the code is <company>-<warehouse>-<Vietnam day>-<counter row's sequence>-<check digit>")
    void issue() {
        TripCodes codes = codes("sfc", 7, 8);
        // 17:30 UTC on 3 December is 00:30 on the 4th in Vietnam.
        Instant at = Instant.parse("2026-12-03T17:30:00Z");

        assertThat(codes.issue(HAN, "HAN", at)).isEqualTo("SFC-HAN-261204-007-7");
        assertThat(codes.issue(HAN, "HAN", at)).isEqualTo("SFC-HAN-261204-008-" + TripCode.checkDigit("261204008"));
    }

    @Test
    @DisplayName("the company code is a short code of letters and digits")
    void companyCode() {
        assertThatCode(() -> codes("AB12")).doesNotThrowAnyException();
        for (String bad : new String[] {"", "TOO-LONG-CODE", "a b", null}) {
            assertThatThrownBy(() -> codes(bad)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("a code in the system's layout with a wrong check digit is refused; right, or of the old kind, passes")
    void checkDigit() {
        TripCodes.requireCheckDigit("SFC-HAN-261204-007-7");
        TripCodes.requireCheckDigit("AHM-26110901");
        TripCodes.requireCheckDigit("LD-20261204-0001");
        assertThatThrownBy(() -> TripCodes.requireCheckDigit("SFC-HAN-261204-007-4"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.WAYBILL_CHECK_DIGIT_INVALID);
                    assertThat(e.fieldErrors()).extracting(com.stockflow.common.api.FieldError::field)
                            .containsExactly("code");
                });
    }
}
