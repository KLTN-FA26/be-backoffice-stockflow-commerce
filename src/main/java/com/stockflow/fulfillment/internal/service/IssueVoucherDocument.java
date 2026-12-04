package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.document.BusinessDocument;
import com.stockflow.common.document.BusinessDocument.Align;
import com.stockflow.common.document.BusinessDocument.Block;
import com.stockflow.common.document.BusinessDocument.Cell;
import com.stockflow.common.document.BusinessDocument.Column;
import com.stockflow.common.document.BusinessDocument.Paragraph;
import com.stockflow.common.document.BusinessDocument.Run;
import com.stockflow.common.document.BusinessDocument.Signatures;
import com.stockflow.common.document.BusinessDocument.Signer;
import com.stockflow.common.document.BusinessDocument.Table;
import com.stockflow.common.document.BusinessDocument.Title;
import com.stockflow.common.document.DocumentFonts;
import com.stockflow.common.document.DocumentFormats;
import com.stockflow.common.document.DocumentParts;
import com.stockflow.common.document.Letterhead;
import com.stockflow.common.document.SellerLetterhead;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;

/**
 * Draws the stock-issue voucher of one order on one vehicle ("phiếu xuất kho", Mẫu số 02 - VT) as a PDF: the accounting
 * paper the warehouse and the driver sign when goods leave for a customer (decisions XUAT-02VT-SO, XUAT-02VT-TT,
 * XUAT-02VT-ND 04/12/2026; kltn-docs 09 BR-38). One voucher per order per vehicle, the first paper of the vehicle's
 * document pack.
 *
 * <p>The form is the Ministry of Finance's, issued with Thông tư 99/2025/TT-BTC (in force from 1 January 2026, in place
 * of Thông tư 200/2014), as {@code ReturnGoodsReceiptDocument} draws 01 - VT: the unit at the left and "Mẫu số: 02 - VT"
 * at the right, the date under the title, the number and the accounts, who receives the goods and for which department,
 * why, from which warehouse, the table lettered A to D and numbered 1 to 4 with the quantity asked and the quantity
 * issued side by side, the total in words, the source documents and five signatures: whoever draws it up, whoever
 * receives the goods, the storekeeper, the chief accountant (or the department that needs the goods) and the director. A
 * company may adapt the form (the circular's own note), so the shape is kept and only what a sale needs is put in it.</p>
 *
 * <p>The number is {@code <load code>/<order number>}; the receiver is the driver and the department the carrier with
 * the plate; the reason names the order, its contract and its delivery batch; one line per SKU of the order's cartons on
 * the vehicle, asked and issued being the same units - nothing was issued short, a carton that is not on the vehicle is
 * not on the voucher. The price, the amount and the total are left blank: the warehouse states quantities and the
 * accountant, who has no say in this paper, prices them elsewhere. The words are the Vietnamese bundle's, the layout the
 * kit's in black.</p>
 */
@Component
class IssueVoucherDocument {

    /**
     * Everything the voucher says.
     *
     * @param number       {@code <load code>/<order number>}
     * @param dated        the day it is printed (Vietnam time)
     * @param receiver     the driver's name; a line to write it on when not known
     * @param department   the carrier and the plate
     * @param reason       the reason for the issue, as the form's line reads
     * @param attachments  the source documents attached, as the form's last line lists them
     * @param preparedBy   who printed it
     */
    record Facts(String number, LocalDate dated, String receiver, String department, String reason,
                 String warehouseName, String warehouseAddress, List<Line> lines, List<String> attachments,
                 String preparedBy) {
    }

    /** One line: a SKU of the order on this vehicle, its units and what carries them. */
    record Line(String name, String code, String unit, long quantity, List<String> details) {
    }

    private final DocumentFonts fonts;
    private final SellerLetterhead letterhead;

    IssueVoucherDocument(DocumentFonts fonts, SellerLetterhead letterhead) {
        this.fonts = fonts;
        this.letterhead = letterhead;
    }

    byte[] render(Facts f) {
        ResourceBundle t = DocumentParts.bundle();
        Letterhead head = letterhead.get();
        String blank = t.getString("document.blank");
        List<Block> blocks = new ArrayList<>();
        blocks.add(DocumentParts.voucherHead(t, head, t.getString("issue-voucher.pdf.form")));
        String title = t.getString("issue-voucher.pdf.title");
        String date = DocumentFormats.longDate(f.dated());
        String dated = date.substring(0, 1).toUpperCase(Locale.ROOT) + date.substring(1);
        // The form's own order: the date under the title, then the number, the accounts at the right.
        blocks.add(new Title(title, null, dated));
        blocks.add(Paragraph.of(t.getString("document.number") + " " + f.number()).align(Align.CENTRE).after(0));
        blocks.add(Paragraph.of(t.getString("issue-voucher.pdf.accounts")).align(Align.RIGHT));
        blocks.add(point(t.getString("issue-voucher.pdf.receiver").formatted(orBlank(f.receiver(), blank),
                orBlank(f.department(), blank))));
        blocks.add(point(t.getString("issue-voucher.pdf.reason").formatted(f.reason())));
        blocks.add(point(t.getString("issue-voucher.pdf.warehouse").formatted(f.warehouseName(),
                orBlank(f.warehouseAddress(), blank))));

        List<List<Cell>> rows = new ArrayList<>();
        rows.add(lettered("A", "B", "C", "D", "1", "2", "3", "4"));
        int no = 0;
        for (Line line : f.lines()) {
            rows.add(List.of(Cell.of(String.valueOf(++no)), Cell.of(line.name()).details(line.details()),
                    Cell.of(line.code()), Cell.of(line.unit()), Cell.of(DocumentFormats.number(line.quantity())),
                    Cell.of(DocumentFormats.number(line.quantity())), Cell.of(""), Cell.of("")));
        }
        // The form's "Cộng" row: a cross where nothing is added up, the amount left for whoever prices the goods.
        rows.add(List.of(Cell.of(""), Cell.bold(t.getString("issue-voucher.pdf.total")), cross(), cross(), cross(),
                cross(), cross(), Cell.of("")));
        blocks.add(new Table(List.of(new Column(t.getString("document.goods.no"), 26, Align.CENTRE),
                new Column(t.getString("issue-voucher.pdf.col.name"), 160, Align.LEFT),
                new Column(t.getString("issue-voucher.pdf.col.code"), 78, Align.LEFT),
                new Column(t.getString("issue-voucher.pdf.col.unit"), 36, Align.CENTRE),
                new Column(t.getString("issue-voucher.pdf.col.requested"), 52, Align.RIGHT),
                new Column(t.getString("issue-voucher.pdf.col.issued"), 48, Align.RIGHT),
                new Column(t.getString("issue-voucher.pdf.col.unitPrice"), 52, Align.RIGHT),
                new Column(t.getString("issue-voucher.pdf.col.amount"), 68, Align.RIGHT)), rows));

        blocks.add(Paragraph.numbered("-", Run.of(t.getString("issue-voucher.pdf.inWords") + " " + blank + blank))
                .align(Align.LEFT).after(2));
        blocks.add(point(t.getString("issue-voucher.pdf.attachments").formatted(f.attachments().isEmpty() ? blank
                : String.join("; ", f.attachments()))));

        String caption = t.getString("document.sign.voucher");
        blocks.add(new Signatures(dated, List.of(
                new Signer(t.getString("document.sign.preparedByVoucher"), caption, f.preparedBy()),
                new Signer(t.getString("issue-voucher.pdf.sign.receiver"), caption, f.receiver()),
                new Signer(t.getString("issue-voucher.pdf.sign.storekeeper"), caption, null),
                new Signer(t.getString("issue-voucher.pdf.sign.chiefAccountant"),
                        t.getString("issue-voucher.pdf.sign.orDepartment") + " " + caption, null),
                new Signer(t.getString("issue-voucher.pdf.sign.director"), caption, null))));
        return BusinessDocument.draw(fonts, DocumentParts.voucher(t, f.number(), head), title + " " + f.number(),
                blocks);
    }

    private static Paragraph point(String text) {
        return Paragraph.numbered("-", Run.of(text)).align(Align.LEFT).after(2);
    }

    /** The row under the header that letters and numbers the form's columns, as the ministry's form does. */
    private static List<Cell> lettered(String... marks) {
        List<Cell> cells = new ArrayList<>();
        for (String mark : marks) {
            cells.add(Cell.of(mark).align(Align.CENTRE));
        }
        return cells;
    }

    /** The "x" the form puts in a total row's cells that sum nothing. */
    private static Cell cross() {
        return Cell.of("x").align(Align.CENTRE);
    }

    private static String orBlank(String value, String blank) {
        return DocumentParts.filled(value) ? value : blank;
    }
}
