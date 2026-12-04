package com.stockflow.fulfillment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** VC-13: a switch is logged only when it moves; the note is trimmed, blank is none, and it has a length limit. */
class ConsolidationSettingTest {

    @Test
    @DisplayName("Switching on from off is the fact to log; switching to where it stands is nothing")
    void switches() {
        ConsolidationSetting off = new ConsolidationSetting(false);
        assertThat(off.change(true, " committee ")).get().satisfies(c -> {
            assertThat(c.before()).isFalse();
            assertThat(c.after()).isTrue();
            assertThat(c.note()).isEqualTo("committee");
        });
        assertThat(off.change(false, "again")).isEmpty();
        assertThat(new ConsolidationSetting(true).change(false, "  ")).get()
                .extracting(ConsolidationSetting.Change::note).isNull();
    }

    @Test
    @DisplayName("A note longer than the log keeps is VALIDATION_FAILED")
    void noteTooLong() {
        assertThatThrownBy(() -> new ConsolidationSetting(false).change(true, "x".repeat(501)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
    }
}
