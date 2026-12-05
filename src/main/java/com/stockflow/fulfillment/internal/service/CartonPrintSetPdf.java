package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.label.LabelFonts;
import com.stockflow.common.label.ShippingLabelSheet;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Draws a check session's print set (XUAT3-KT; kltn-docs 08 §4.3): the 100 x 150 mm shipping label of every carton, one
 * page each, as ONE PDF - the labels to stick on the cartons and nothing else (owner decision 05/12/2026: the "Phiếu
 * nhãn thùng" sheet of LPN / label-code rows, made for the scan-then-scan flow dropped on 04/12/2026, is gone). Knows
 * nothing about persistence: the caller says what to draw, and records the print in the same transaction, so a drawing
 * that fails records nothing.
 */
@Component
class CartonPrintSetPdf {

    private final LabelFonts fonts;

    CartonPrintSetPdf(LabelFonts fonts) {
        this.fonts = fonts;
    }

    /**
     * @param labels the labels to print, in carton order
     * @return the PDF: {@code labels.size()} label pages
     */
    byte[] render(List<ShippingLabelSheet.ShippingLabel> labels) {
        return ShippingLabelSheet.render(fonts, labels);
    }
}
