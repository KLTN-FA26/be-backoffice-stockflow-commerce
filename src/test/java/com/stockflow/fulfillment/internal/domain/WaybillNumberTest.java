package com.stockflow.fulfillment.internal.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The waybill number the system makes (owner decisions NC-2, NC-2c, 04/12/2026): its layout, the Luhn check digit over
 * the date and the sequence, and the validator every typed or scanned number goes through.
 */
class WaybillNumberTest {

    @Test
    @DisplayName("the Luhn digit: the reference number 7992739871 has 3; 261204007 has 7")
    void luhn() {
        assertThat(WaybillNumber.checkDigit("7992739871")).isEqualTo(3);
        assertThat(WaybillNumber.checkDigit("261204007")).isEqualTo(7);
        assertThat(WaybillNumber.checkDigit("0")).isZero();
        // Only digits count: a separator or a letter changes nothing.
        assertThat(WaybillNumber.checkDigit("2612-04 007")).isEqualTo(7);
    }

    @Test
    @DisplayName("<company>-<warehouse>-<YYMMDD>-<sequence of 3 digits>-<check digit>, the digit over the date and sequence")
    void layout() {
        assertThat(WaybillNumber.make("SFC", "HAN", LocalDate.of(2026, 12, 4), 7)).isEqualTo("SFC-HAN-261204-007-7");
        assertThat(WaybillNumber.make("sfc", "hcm", LocalDate.of(2027, 1, 9), 120)).isEqualTo("SFC-HCM-270109-120-"
                + WaybillNumber.checkDigit("270109120"));
        assertThatThrownBy(() -> WaybillNumber.make("SFC", "HAN", LocalDate.of(2026, 12, 4), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("past 999 the sequence grows to four digits and the number is still valid")
    void sequenceGrows() {
        String number = WaybillNumber.make("SFC", "HAN", LocalDate.of(2026, 12, 4), 1000);
        assertThat(number).startsWith("SFC-HAN-261204-1000-");
        assertThat(WaybillNumber.hasShape(number)).isTrue();
        assertThat(WaybillNumber.isValid(number)).isTrue();
    }

    @Test
    @DisplayName("every number made is valid, and a digit mistyped or two digits swapped is not")
    void validator() {
        String number = "SFC-HAN-261204-007-7";
        assertThat(WaybillNumber.isValid(number)).isTrue();
        assertThat(WaybillNumber.isValid(" sfc-han-261204-007-7 ")).as("case and spaces").isTrue();
        assertThat(WaybillNumber.isValid("SFC-HAN-261204-007-4")).as("another check digit").isFalse();
        assertThat(WaybillNumber.isValid("SFC-HAN-261204-008-7")).as("another sequence").isFalse();
        assertThat(WaybillNumber.isValid("SFC-HAN-261204-070-7")).as("two digits swapped").isFalse();
        assertThat(WaybillNumber.hasShape("SFC-HAN-261204-007-4")).isTrue();
        for (int seq = 1; seq <= 1200; seq++) {
            assertThat(WaybillNumber.isValid(WaybillNumber.make("SFC", "BDG", LocalDate.of(2026, 12, 31), seq)))
                    .as("sequence %d", seq).isTrue();
        }
    }

    @Test
    @DisplayName("every single wrong digit is caught (the Luhn guarantee), whichever digit of the date or sequence")
    void everySingleDigitErrorIsCaught() {
        String number = "SFC-HAN-261204-123-" + WaybillNumber.checkDigit("261204123");
        String digits = "261204123";
        for (int i = 0; i < digits.length(); i++) {
            for (char wrong = '0'; wrong <= '9'; wrong++) {
                if (wrong == digits.charAt(i)) {
                    continue;
                }
                String mistyped = digits.substring(0, i) + wrong + digits.substring(i + 1);
                String candidate = "SFC-HAN-" + mistyped.substring(0, 6) + "-" + mistyped.substring(6) + "-"
                        + number.charAt(number.length() - 1);
                assertThat(WaybillNumber.isValid(candidate)).as(candidate).isFalse();
            }
        }
    }

    @Test
    @DisplayName("a number of the old kind (before the system made them) has not the shape: it is let through unchecked")
    void oldNumbers() {
        for (String old : new String[] {"VD-20261130-9503", "AHM-26110901", "NB-0919-002", "WB-1", "MP-20260817-1", ""}) {
            assertThat(WaybillNumber.hasShape(old)).as(old).isFalse();
            assertThat(WaybillNumber.isValid(old)).as(old).isFalse();
        }
        assertThat(WaybillNumber.hasShape(null)).isFalse();
        assertThat(WaybillNumber.isValid(null)).isFalse();
    }
}
