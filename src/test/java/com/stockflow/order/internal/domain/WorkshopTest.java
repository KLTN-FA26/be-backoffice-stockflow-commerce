package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.Workshop.Details;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A workshop of a warehouse (ADR-0023): it prints only the methods it declares, with its own figures over theirs. */
class WorkshopTest {

    private static final UUID SCREEN = UUID.randomUUID();
    private static final UUID OFFSET = UUID.randomUUID();

    private static Details details(Integer leadDays, Map<UUID, WorkshopPrintTerms> methods) {
        return new Details("  Xưởng 1 ", " ", " 0901 234 567 ", leadDays, methods);
    }

    @Test
    @DisplayName("a new workshop is in use, its code upper-cased, its texts trimmed, with the default lead time")
    void created() {
        UUID warehouse = UUID.randomUUID();
        Workshop workshop = Workshop.create(warehouse, " hcm-1 ", details(null, Map.of()));
        assertThat(workshop.code()).isEqualTo("HCM-1");
        assertThat(workshop.warehouseId()).isEqualTo(warehouse);
        assertThat(workshop.name()).isEqualTo("Xưởng 1");
        assertThat(workshop.managerName()).as("blank is none").isNull();
        assertThat(workshop.managerPhone()).isEqualTo("0901 234 567");
        assertThat(workshop.standardLeadDays()).isEqualTo(14);
        assertThat(workshop.active()).isTrue();
        assertThat(workshop.version()).isNull();
        workshop.deactivate();
        assertThat(workshop.active()).isFalse();
        workshop.activate();
        assertThat(workshop.active()).isTrue();
    }

    @Test
    @DisplayName("it prints only what it declares, replaced whole at each change")
    void printsOnlyWhatItDeclares() {
        Map<UUID, WorkshopPrintTerms> methods = new HashMap<>();
        methods.put(SCREEN, new WorkshopPrintTerms(500, null));
        methods.put(OFFSET, null);
        Workshop workshop = Workshop.create(UUID.randomUUID(), "HCM-1", details(21, methods));
        assertThat(workshop.prints(SCREEN)).isTrue();
        assertThat(workshop.printMethods()).containsEntry(OFFSET, WorkshopPrintTerms.NONE);
        assertThat(workshop.standardLeadDays()).isEqualTo(21);

        workshop.change(details(null, Map.of()));
        assertThat(workshop.prints(SCREEN)).isFalse();
        assertThat(workshop.standardLeadDays()).as("none stated: the default").isEqualTo(14);
    }

    @Test
    @DisplayName("a figure the workshop states wins over the method's; one it leaves out is the method's")
    void effectiveFigures() {
        assertThat(new WorkshopPrintTerms(500, null).effective(1000, 5)).isEqualTo(new WorkshopPrintTerms(500, 5));
        assertThat(WorkshopPrintTerms.NONE.effective(null, null)).isEqualTo(WorkshopPrintTerms.NONE);
    }

    @Test
    @DisplayName("refused, changing nothing: a bad code, no name, a text too long, figures out of range, a method with no id")
    void ranges() {
        Workshop workshop = Workshop.create(UUID.randomUUID(), "HCM-1", details(10, Map.of(SCREEN,
                WorkshopPrintTerms.NONE)));
        Map<UUID, WorkshopPrintTerms> noId = new HashMap<>();
        noId.put(null, WorkshopPrintTerms.NONE);
        for (Runnable refused : List.<Runnable>of(() -> new WorkshopPrintTerms(0, null),
                () -> new WorkshopPrintTerms(null, 0), () -> new WorkshopPrintTerms(null, 366),
                () -> Workshop.create(UUID.randomUUID(), "X", details(10, Map.of())),
                () -> Workshop.create(UUID.randomUUID(), "XƯỞNG", details(10, Map.of())),
                () -> Workshop.create(UUID.randomUUID(), null, details(10, Map.of())),
                () -> workshop.change(new Details(" ", null, null, 20, Map.of())),
                () -> workshop.change(new Details("x".repeat(201), null, null, 20, Map.of())),
                () -> workshop.change(new Details("Xưởng 2", null, "0".repeat(33), 20, Map.of())),
                () -> workshop.change(details(0, Map.of())), () -> workshop.change(details(366, Map.of())),
                () -> workshop.change(details(20, noId)))) {
            assertThatThrownBy(refused::run).extracting(e -> ((BusinessException) e).errorCode())
                    .isEqualTo(ErrorCode.VALIDATION_FAILED);
        }
        assertThat(workshop.name()).isEqualTo("Xưởng 1");
        assertThat(workshop.standardLeadDays()).isEqualTo(10);
        assertThat(workshop.prints(SCREEN)).isTrue();
    }
}
