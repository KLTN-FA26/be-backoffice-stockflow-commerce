package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What a warehouse prints (ADR-0023): only the methods it declares, with its own figures over the methods'. */
class WarehousePrintProfileTest {

    private static final UUID SCREEN = UUID.randomUUID();
    private static final UUID OFFSET = UUID.randomUUID();

    @Test
    @DisplayName("a warehouse prints only what it declares: nothing at first, the methods declared, nothing again")
    void printsOnlyWhatItDeclares() {
        WarehousePrintProfile profile = WarehousePrintProfile.none(UUID.randomUUID());
        assertThat(profile.prints(SCREEN)).isFalse();
        assertThat(profile.standardLeadDays()).isEqualTo(WarehousePrintProfile.DEFAULT_LEAD_DAYS);
        assertThat(profile.version()).isNull();

        Map<UUID, WarehousePrintTerms> methods = new HashMap<>();
        methods.put(SCREEN, new WarehousePrintTerms(500, null));
        methods.put(OFFSET, null);
        profile.declare(21, methods);
        assertThat(profile.prints(SCREEN)).isTrue();
        assertThat(profile.printMethods()).containsEntry(OFFSET, WarehousePrintTerms.NONE);
        assertThat(profile.standardLeadDays()).isEqualTo(21);

        profile.declare(null, Map.of());
        assertThat(profile.prints(SCREEN)).isFalse();
        assertThat(profile.standardLeadDays()).as("none stated: the default").isEqualTo(14);
    }

    @Test
    @DisplayName("a figure the warehouse states wins over the method's; one it leaves out is the method's")
    void effectiveFigures() {
        assertThat(new WarehousePrintTerms(500, null).effective(1000, 5)).isEqualTo(new WarehousePrintTerms(500, 5));
        assertThat(WarehousePrintTerms.NONE.effective(null, null)).isEqualTo(WarehousePrintTerms.NONE);
    }

    @Test
    @DisplayName("refused: a minimum under 1 piece, a lead time out of 1-365 days, a method with no id - changing nothing")
    void ranges() {
        WarehousePrintProfile profile = WarehousePrintProfile.none(UUID.randomUUID());
        profile.declare(10, Map.of(SCREEN, WarehousePrintTerms.NONE));
        Map<UUID, WarehousePrintTerms> noId = new HashMap<>();
        noId.put(null, WarehousePrintTerms.NONE);
        for (Runnable refused : List.<Runnable>of(() -> new WarehousePrintTerms(0, null),
                () -> new WarehousePrintTerms(null, 0), () -> new WarehousePrintTerms(null, 366),
                () -> profile.declare(0, Map.of()), () -> profile.declare(366, Map.of()),
                () -> profile.declare(20, noId))) {
            assertThatThrownBy(refused::run).extracting(e -> ((BusinessException) e).errorCode())
                    .isEqualTo(ErrorCode.VALIDATION_FAILED);
        }
        assertThat(profile.standardLeadDays()).isEqualTo(10);
        assertThat(profile.prints(SCREEN)).isTrue();
        assertThat(new WarehousePrintTerms(1, 365).leadTimeDays()).isEqualTo(365);
    }
}
