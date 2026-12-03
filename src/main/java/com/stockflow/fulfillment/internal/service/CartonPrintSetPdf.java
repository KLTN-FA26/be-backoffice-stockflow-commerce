package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.label.CartonLabelListSheet;
import com.stockflow.common.label.LabelFonts;
import com.stockflow.common.label.ShippingLabelSheet;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.multipdf.PDFMergerUtility;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * Draws a check session's print set (XUAT3-KT; kltn-docs 08 §4.3): the 100 x 150 mm shipping label of every carton, one
 * page each, then the A4 print-all sheet ("In toàn bộ", LC-SHEET-0212), as ONE PDF. The two sheets are the ones the
 * station already prints on their own ({@link ShippingLabelSheet}, {@link CartonLabelListSheet}); this only joins them,
 * page after page, so a worker sends one file to the printer. Knows nothing about persistence: the caller says what to
 * draw, and records the print in the same transaction, so a drawing that fails records nothing.
 */
@Component
class CartonPrintSetPdf {

    private final LabelFonts fonts;

    CartonPrintSetPdf(LabelFonts fonts) {
        this.fonts = fonts;
    }

    /**
     * @param labels the labels to print, in carton order
     * @param sheet  what the print-all sheet says: its rows are the same cartons, in the same order
     * @return the PDF: {@code labels.size()} label pages, then the sheet
     */
    byte[] render(List<ShippingLabelSheet.ShippingLabel> labels, CartonChecks.LabelSheetView sheet) {
        byte[] labelPages = ShippingLabelSheet.render(fonts, labels);
        byte[] sheetPages = CartonLabelListSheet.render(fonts, sheet.orderNumber(), sheet.taskNumber(),
                sheet.warehouse(), sheet.rows().stream().map(row -> new CartonLabelListSheet.Row(row.lpn(),
                        row.labelBarcode(), row.sku(), row.quantity())).toList());
        try (PDDocument all = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDFMergerUtility merger = new PDFMergerUtility();
            // Each part stays open until the joined file is saved: its pages are shared with it, not copied.
            try (PDDocument first = Loader.loadPDF(labelPages); PDDocument second = Loader.loadPDF(sheetPages)) {
                merger.appendDocument(all, first);
                merger.appendDocument(all, second);
                all.save(out);
            }
            return out.toByteArray();
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not join the labels and the sheet of the print set", ex);
        }
    }
}
