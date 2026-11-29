package com.stockflow.fulfillment.internal.service;

import com.stockflow.fulfillment.internal.domain.ShortPickReason;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.ResourceBundle;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The notes Sales read on an order's INVENTORY hold: Vietnamese, the carton by its label, no id of ours. */
class HoldNotesTest {

    private static final String LPN = "LPN-20261129-000012";

    @Test
    @DisplayName("a short pick is told in Vietnamese with the carton's label and a Vietnamese reason, not a constant")
    void shortPickIsVietnamese() {
        String note = HoldNotes.shortPick(LPN, 1000, "SKU-1", "A-01-02", ShortPickReason.NOT_FOUND);
        assertThat(note).contains("thùng " + LPN).contains("1000 cái").contains("SKU-1").contains("A-01-02")
                .contains("không thấy thùng").doesNotContain("Short pick").doesNotContain("NOT_FOUND");
        assertThat(HoldNotes.shortPick(LPN, 1, "S", "B", ShortPickReason.DAMAGED)).contains("thùng hỏng")
                .doesNotContain("DAMAGED");
    }

    @Test
    @DisplayName("no note carries an id of ours (a UUID) or an English sentence")
    void noRawIds() {
        String uuid = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
        for (String note : new String[] {HoldNotes.plannedShort(LPN, 2, "S", "A", 3),
                HoldNotes.countedMissing(LPN, 2, "S", "A"), HoldNotes.countedMissingNoTask(),
                HoldNotes.removedAtStation(LPN, 2, "S"), HoldNotes.shipmentCancelled("SO-1-S1", LPN, 2, "S"),
                HoldNotes.shortReallocated(), HoldNotes.removedReplaced(LPN), HoldNotes.partialAllowed(),
                HoldNotes.replacementsChecked()}) {
            assertThat(note).doesNotContainPattern(uuid).doesNotContain("Carton ").doesNotContain("line ")
                    .doesNotContain("allocation");
        }
        assertThat(HoldNotes.shortReallocated()).doesNotContain(UUID.randomUUID().toString());
    }

    @Test
    @DisplayName("every note is in the English bundle too, with the same arguments")
    void bothLanguages() {
        ResourceBundle vi = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        // No fallback to the JVM's own language: the base file is the English one.
        ResourceBundle en = ResourceBundle.getBundle("i18n.messages", Locale.ROOT,
                ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES));
        vi.keySet().stream().filter(key -> key.startsWith("fulfillment.holdNote.")).forEach(key -> {
            assertThat(en.getString(key)).as(key).isNotEqualTo(vi.getString(key));
            assertThat(en.getString(key).replaceAll("[^%$0-9sd]", "").chars().filter(c -> c == '%').count())
                    .as(key + " arguments").isEqualTo(vi.getString(key).replaceAll("[^%$0-9sd]", "").chars()
                            .filter(c -> c == '%').count());
        });
    }
}
