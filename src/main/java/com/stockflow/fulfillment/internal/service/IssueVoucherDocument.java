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
import com.stockflow.common.text.VietnameseAmountInWords;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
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
 * the plate, each on a line of its own; the reason names the order, its contract and its delivery batch; one line per
 * SKU of the order's cartons on the vehicle, asked and issued being the same units - nothing was issued short, a carton
 * that is not on the vehicle is not on the voucher.</p>
 *
 * <p>The price (decision of 05/12/2026, kltn-docs 09 BR-38): the "Đơn giá bán" column is the selling price per unit of
 * the order's contract, before VAT; the amount of a line is the units issued on this voucher times it - an order split
 * over several vehicles prices only what is on this one - and the "Cộng" row and the total in words ("... đồng chẵn")
 * add them up. They are drawn only for a reader who holds {@code fulfillment-issue-voucher-prices:READ}: the caller
 * passes a line's price as null otherwise (or when the order holds two prices for one SKU, which one line cannot state),
 * and the price, the amount, the total and the words stay blank, crosses where the form has them. The words are the
 * Vietnamese bundle's, the layout the kit's in black.</p>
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
     * @param cartons      the cartons the lines' pieces are in (the line under the table, WF04 05/12/2026)
     * @param grossKg      their weight with the packaging; null when a carton's weight is not recorded
     */
    record Facts(String number, LocalDate dated, String receiver, String department, String reason,
                 String warehouseName, String warehouseAddress, List<Line> lines, List<String> attachments,
                 String preparedBy, int cartons, BigDecimal grossKg) {

        /** Without the carton count and weight: a voucher that states none. */
        Facts(String number, LocalDate dated, String receiver, String department, String reason,
              String warehouseName, String warehouseAddress, List<Line> lines, List<String> attachments,
              String preparedBy) {
            this(number, dated, receiver, department, reason, warehouseName, warehouseAddress, lines, attachments,
                    preparedBy, 0, null);
        }
    }

    /**
     * One line: a SKU of the order on this vehicle, its units and what carries them.
     *
     * @param details   what carries them, in the table's own size under the name ("Quy cách: 1.000 cái/thùng × 12
     *                  thùng; lô ..."), not as a grey footnote

     * @param unitPrice the contract's selling price per unit before VAT; null when the reader may not see it, or the
     *                  order holds no single price for the SKU
     */
    record Line(String name, String code, String unit, long quantity, List<String> details, BigDecimal unitPrice) {

        /** A line without a price. */
        Line(String name, String code, String unit, long quantity, List<String> details) {
            this(name, code, unit, quantity, details, null);
        }

        /** The units issued on this voucher times the unit price, whole dong; null without a price. */
        BigDecimal amount() {
            return unitPrice == null ? null
                    : unitPrice.multiply(BigDecimal.valueOf(quantity)).setScale(0, RoundingMode.HALF_UP);
        }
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
        blocks.add(point(t.getString("issue-voucher.pdf.receiver").formatted(orBlank(f.receiver(), blank))));
        blocks.add(point(t.getString("issue-voucher.pdf.address").formatted(orBlank(f.department(), blank))));
        blocks.add(point(t.getString("issue-voucher.pdf.reason").formatted(f.reason())));
        blocks.add(point(t.getString("issue-voucher.pdf.warehouse").formatted(f.warehouseName(),
                orBlank(f.warehouseAddress(), blank))));

        List<List<Cell>> rows = new ArrayList<>();
        rows.add(lettered("A", "B", "C", "D", "1", "2", "3", "4"));
        int no = 0;
        BigDecimal total = BigDecimal.ZERO;
        boolean priced = !f.lines().isEmpty();
        for (Line line : f.lines()) {
            BigDecimal amount = line.amount();
            priced &= amount != null;
            total = amount == null ? total : total.add(amount);
            rows.add(List.of(Cell.of(String.valueOf(++no)), Cell.bold(line.name()).plain(line.details()),
                    Cell.of(line.code()), Cell.of(line.unit()), Cell.of(DocumentFormats.number(line.quantity())),
                    Cell.of(DocumentFormats.number(line.quantity())),
                    Cell.of(line.unitPrice() == null ? "" : DocumentFormats.money(line.unitPrice())),
                    Cell.of(amount == null ? "" : DocumentFormats.money(amount))));
        }
        // The form's "Cộng" row: a cross where nothing is added up, the total of the amounts at the end.
        rows.add(List.of(Cell.of(""), Cell.bold(t.getString("issue-voucher.pdf.total")), cross(), cross(), cross(),
                cross(), cross(), priced ? Cell.bold(DocumentFormats.money(total)).align(Align.RIGHT) : Cell.of("")));
        blocks.add(new Table(List.of(new Column(t.getString("document.goods.no"), 26, Align.CENTRE),
                new Column(t.getString("issue-voucher.pdf.col.name"), 160, Align.LEFT),
                new Column(t.getString("issue-voucher.pdf.col.code"), 78, Align.LEFT),
                new Column(t.getString("issue-voucher.pdf.col.unit"), 36, Align.CENTRE),
                new Column(t.getString("issue-voucher.pdf.col.requested"), 52, Align.RIGHT),
                new Column(t.getString("issue-voucher.pdf.col.issued"), 48, Align.RIGHT),
                new Column(t.getString("issue-voucher.pdf.col.unitPrice"), 52, Align.RIGHT),
                new Column(t.getString("issue-voucher.pdf.col.amount"), 68, Align.RIGHT)), rows));

        String words = priced ? VietnameseAmountInWords.ofVoucher(total) + "." : blank + blank;
        blocks.add(Paragraph.numbered("-", Run.of(t.getString("issue-voucher.pdf.inWords") + " " + words))
                .align(Align.LEFT).after(2));
        if (f.cartons() > 0) {
            String weight = f.grossKg() == null ? "" : t.getString("issue-voucher.pdf.grossKg")
                    .formatted(CartonTypes.kg(f.grossKg()));
            blocks.add(point(t.getString("issue-voucher.pdf.cartonsTotal")
                    .formatted(DocumentFormats.number(f.cartons())) + weight));
        }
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
