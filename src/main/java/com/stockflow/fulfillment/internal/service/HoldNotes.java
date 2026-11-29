package com.stockflow.fulfillment.internal.service;

import com.stockflow.fulfillment.internal.domain.ShortPickReason;

import java.util.Locale;
import java.util.ResourceBundle;

/**
 * The notes the warehouse writes on an order's INVENTORY hold and when it lifts one (kltn-docs 07 §4.4, 08 §4.2). Sales
 * read them on the order ("Ghi chú" of the hold), so they are Vietnamese whatever the caller's language - the Vietnamese
 * bundle, as the notes of a contract closed with its order - and name a carton by the label on it (its LPN), never by an
 * id of ours: no allocation or pick-line id, no reason constant.
 */
final class HoldNotes {

    private static final ResourceBundle TEXTS = ResourceBundle.getBundle("i18n.messages",
            Locale.forLanguageTag("vi"));

    private HoldNotes() {
    }

    private static String text(String key, Object... arguments) {
        return TEXTS.getString("fulfillment.holdNote." + key).formatted(arguments);
    }

    /** A picker reported the carton short at its bin. */
    static String shortPick(String lpn, int units, String sku, String location, ShortPickReason reason) {
        return text("shortPick", lpn, units, sku, location, TEXTS.getString("fulfillment.holdNote.shortReason."
                + reason.name()));
    }

    /** Planned short: an approved count had already written the carton off. */
    static String plannedShort(String lpn, int units, String sku, String location, int lines) {
        return text("plannedShort", lpn, units, sku, location, lines);
    }

    /** An approved count wrote the carton of a line off. */
    static String countedMissing(String lpn, int units, String sku, String location) {
        return text("countedMissing", lpn, units, sku, location);
    }

    /** An approved count wrote off a carton the order held by SKU, no task opened yet. */
    static String countedMissingNoTask() {
        return text("countedMissingNoTask");
    }

    /** A carton removed at the check station is to be replaced. */
    static String removedAtStation(String lpn, int units, String sku) {
        return text("removedAtStation", lpn, units, sku);
    }

    /** A carton out of a shipment cancelled before dispatch is to be replaced. */
    static String shipmentCancelled(String shipmentCode, String lpn, int units, String sku) {
        return text("shipmentCancelled", shipmentCode, lpn, units, sku);
    }

    /** The hold lifted: the warehouse manager reallocated the short carton. */
    static String shortReallocated() {
        return text("shortReallocated");
    }

    /** The hold lifted: a carton replaced the removed one. */
    static String removedReplaced(String lpn) {
        return text("removedReplaced", lpn);
    }

    /** The hold lifted: Sales allowed partial shipment. */
    static String partialAllowed() {
        return text("partialAllowed");
    }

    /** The hold lifted: the replacements of a cancelled shipment were checked and labelled. */
    static String replacementsChecked() {
        return text("replacementsChecked");
    }
}
