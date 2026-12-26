package com.stockflow.design.internal.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.stockflow.common.error.BusinessException;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * What a return says, by Sales or the coordinator (design-3d-print plan §4.3, §11.3), checked before anything is
 * locked as {@code design_decision_issue}'s and {@code design_decision}'s checks check it again.
 */
class DesignReturnsTest {

    private static DesignReturns.Note note(String text, List<DesignReturns.Issue> issues, String method,
                                           String layout) {
        return new DesignReturns.Note(text, issues, method, layout);
    }

    private static String field(Throwable refused) {
        return ((BusinessException) refused).fieldErrors().getFirst().field();
    }

    @Test
    void aReturnKeepsItsIssuesInOrderTrimmed() {
        DesignReturns.Note kept = DesignReturns.checked(note("  Logo lệch ", List.of(
                new DesignReturns.Issue("ON_SEAM", "BODY", "logo", " sát mép "),
                new DesignReturns.Issue("OTHER", null, null, null)), "DIGITAL", "WRAP"));
        assertThat(kept.note()).isEqualTo("Logo lệch");
        assertThat(kept.issues()).extracting(DesignReturns.Issue::rule).containsExactly("ON_SEAM", "OTHER");
        assertThat(kept.issues().getFirst().note()).isEqualTo("sát mép");
        assertThat(kept.suggestedPrintMethodCode()).isEqualTo("DIGITAL");
    }

    /** A box has a lid and a base a designer may have to fix (2026-12-26). */
    @Test
    void anIssueMayNameAnyFaceOfABox() {
        for (String face : List.of("TOP", "FRONT", "BACK", "LEFT", "RIGHT", "BOTTOM")) {
            assertThat(DesignReturns.checked(note("x", List.of(new DesignReturns.Issue("OTHER", face, null, null)),
                    null, null)).issues()).extracting(DesignReturns.Issue::surfaceCode).containsExactly(face);
        }
    }

    @Test
    void whatTheChecksRefuseIsRefusedOnItsField() {
        assertThatThrownBy(() -> DesignReturns.checked(note(" ", List.of(), null, null)))
                .satisfies(e -> assertThat(field(e)).isEqualTo("notes"));
        assertThatThrownBy(() -> DesignReturns.checked(note("x", List.of(new DesignReturns.Issue("on seam", null,
                null, null)), null, null))).satisfies(e -> assertThat(field(e)).isEqualTo("issues[0].rule"));
        assertThatThrownBy(() -> DesignReturns.checked(note("x", List.of(new DesignReturns.Issue("OTHER", "LID",
                null, null)), null, null))).satisfies(e -> assertThat(field(e)).isEqualTo("issues[0].surfaceCode"));
        assertThatThrownBy(() -> DesignReturns.checked(note("x", List.of(new DesignReturns.Issue("OTHER", null,
                "logo", null)), null, null))).satisfies(e -> assertThat(field(e)).isEqualTo("issues[0].elementId"));
        assertThatThrownBy(() -> DesignReturns.checked(note("x", List.of(), "DIGITAL", null)))
                .satisfies(e -> assertThat(field(e)).isEqualTo("suggestedPrintLayout"));
    }
}
