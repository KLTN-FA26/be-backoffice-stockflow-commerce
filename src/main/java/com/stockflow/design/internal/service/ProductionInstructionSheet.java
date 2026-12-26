package com.stockflow.design.internal.service;

import com.stockflow.common.document.BusinessDocument;
import com.stockflow.common.document.BusinessDocument.Align;
import com.stockflow.common.document.BusinessDocument.Block;
import com.stockflow.common.document.BusinessDocument.Cell;
import com.stockflow.common.document.BusinessDocument.Column;
import com.stockflow.common.document.BusinessDocument.Field;
import com.stockflow.common.document.BusinessDocument.Fields;
import com.stockflow.common.document.BusinessDocument.Heading;
import com.stockflow.common.document.BusinessDocument.Layout;
import com.stockflow.common.document.BusinessDocument.Paragraph;
import com.stockflow.common.document.BusinessDocument.Signatures;
import com.stockflow.common.document.BusinessDocument.Signer;
import com.stockflow.common.document.BusinessDocument.Table;
import com.stockflow.common.document.BusinessDocument.Title;
import com.stockflow.common.document.DocumentFonts;
import com.stockflow.common.document.DocumentFormats;
import com.stockflow.common.document.DocumentParts;
import com.stockflow.common.document.Letterhead;
import com.stockflow.common.document.SellerLetterhead;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.design.api.DesignPrint;
import com.stockflow.design.internal.domain.DesignSnapshotPrint;
import com.stockflow.design.internal.domain.PrintArtwork;
import com.stockflow.design.internal.domain.PrintSurface;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintConfig;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The production instruction issued with an approved design (kltn-docs 12 §4.5; plan D2): the paper the print shop
 * works from, generated from what the system knows - the customer's SKU, the variant and its carton spec, the
 * template's print areas (a cup's one, a bag's four, a box's six) and colour mode, the layout's and the print file's
 * checksums and when it was approved - rather than drawn by the customer.
 *
 * <p>An internal paper for the shop floor ("hướng dẫn sản xuất", kltn-docs 12 §4.5; the production order is another
 * document), so it carries the company's head and no Quốc hiệu, no price, and three places to sign - who drew it up,
 * the workshop, who approved. The print areas are a table: a template may have many, and a table carries on over pages
 * where the single page this sheet once was let them run off the paper.</p>
 *
 * <p>Vietnamese, as the printer reads it; the words are the {@code design.instruction.*} keys of the bundle, the
 * layout the kit's ({@link BusinessDocument}) with its embedded serif, which draws every Vietnamese letter.</p>
 */
@Component
class ProductionInstructionSheet {

    private final DocumentFonts fonts;
    private final SellerLetterhead letterhead;
    private final PrintOutputIntentProperties intent;
    private final ObjectMapper json;

    ProductionInstructionSheet(DocumentFonts fonts, SellerLetterhead letterhead, PrintOutputIntentProperties intent,
                               ObjectMapper json) {
        this.fonts = fonts;
        this.letterhead = letterhead;
        this.intent = intent;
        this.json = json;
    }

    /**
     * What the sheet states. {@code carton} is null when the variant has none (preflight refuses that already).
     * {@code printPages} is how many pages the stamped print file has: one per print area.
     * {@code approvedBy} is the approver's account and {@code approvedByName} their name, which the sheet prints - a
     * paper names a person, not an id (FE rule 17b); the account stands in only when no name is known. {@code print} is what the design is approved to be printed with, frozen
     * into its snapshot in the same step, and {@code printMethodName} that method's name; {@code layoutDocument} is the
     * approved layout, whose inks the sheet lists (none for a layout that declares none).
     */
    record Facts(String customerSku, String productName, String sourceSku, PrintConfig template,
                 UomConversion carton, String layoutChecksum, String printFileChecksum, UUID approvedBy,
                 String approvedByName, Instant approvedAt, int printPages, DesignSnapshotPrint print, String printMethodName,
                 String layoutDocument, List<PrintArtwork.Page> pages) {
    }

    byte[] render(Facts facts) {
        ResourceBundle t = DocumentParts.bundle();
        Letterhead head = letterhead.get();
        PrintConfig template = facts.template();
        List<Block> blocks = new ArrayList<>();
        blocks.add(DocumentParts.brandHeader(t, head));
        blocks.add(new Title(t.getString("design.instruction.title"),
                t.getString("design.instruction.subtitle").formatted(plain(facts.customerSku())), null));

        List<Field> product = new ArrayList<>();
        product.add(field(t, "design.instruction.product", facts.productName()));
        product.add(field(t, "design.instruction.variant", facts.sourceSku()));
        product.add(field(t, "design.instruction.template", template.code() + " - " + template.name()));
        product.add(field(t, "design.instruction.resolution", template.minDpi() + " DPI"));
        // How it prints is the method's, as the snapshot froze it; the template no longer limits the ink's colour.
        if (facts.print() != null) {
            DesignSnapshotPrint print = facts.print();
            String layoutKey = DesignPrint.layoutKey(template.model() == null ? null : template.model().kind(),
                    print.layout());
            product.add(field(t, "design.instruction.printMethod", t.getString("design.instruction.printMethodValue")
                    .formatted(plain(facts.printMethodName()), t.containsKey(layoutKey) ? t.getString(layoutKey)
                            : print.layout(), print.colourCount(), print.plateCount())));
            List<DesignPrint.Ink> inks = SnapshotPrintsService.inks(json, facts.layoutDocument());
            if (!inks.isEmpty()) {
                product.add(field(t, "design.instruction.inks", String.join("; ", inks.stream()
                        .map(DesignPrint.Ink::phrase).toList())));
            }
            if (print.overLimitReason() != null) {
                product.add(field(t, "design.instruction.overLimit", print.overLimitReason()));
            }
        }
        Map<String, PrintArtwork.Page> pages = facts.pages() == null ? Map.of() : facts.pages().stream()
                .collect(Collectors.toMap(PrintArtwork.Page::surfaceCode, page -> page, (a, b) -> a));
        artworkForm(t, template, pages).ifPresent(product::add);
        if (facts.carton() != null) {
            UomConversion carton = facts.carton();
            product.add(field(t, "design.instruction.carton", t.getString("design.instruction.cartonValue")
                    .formatted(carton.unitOfMeasure(), carton.factor(), plain(carton.lengthCm()),
                            plain(carton.widthCm()), plain(carton.heightCm()), plain(carton.weightKg()))));
        }
        blocks.add(new Fields(product, 0));

        blocks.add(new Heading(t.getString("design.instruction.areas")));
        List<List<Cell>> rows = new ArrayList<>();
        int no = 0;
        for (PrintArea area : template.printAreas()) {
            // The print file's page for the area under the approved method - the size the shop prepresses, as
            // PrintArtwork checked it - not the area as configured, which for a tapered cup is the sector's box.
            PrintArtwork.Page page = pages.get(area.code());
            String size = page == null ? mm(area.widthMm()) + " x " + mm(area.heightMm())
                    : mm(page.widthMm()) + " x " + mm(page.heightMm()) + (page.bleedMm() > 0
                            ? " " + t.getString("design.instruction.area.bleed").formatted(mm(page.bleedMm())) : "");
            rows.add(List.of(Cell.of(String.valueOf(++no)), Cell.of(area.code()), Cell.bold(area.name()),
                    Cell.of(size)));
        }
        blocks.add(new Table(List.of(new Column(t.getString("document.goods.no"), 30, Align.CENTRE),
                new Column(t.getString("design.instruction.area.code"), 80, Align.LEFT),
                new Column(t.getString("design.instruction.area.name"), 220, Align.LEFT),
                new Column(t.getString("design.instruction.area.size"), 170, Align.CENTRE)), rows));

        blocks.add(new Heading(t.getString("design.instruction.files")));
        blocks.add(new Fields(List.of(
                field(t, "design.instruction.layoutChecksum", facts.layoutChecksum()),
                field(t, "design.instruction.printFileChecksum", facts.printFileChecksum()),
                field(t, "design.instruction.approvedAt", DocumentFormats.moment(facts.approvedAt())),
                field(t, "design.instruction.approved", facts.approvedByName() != null
                        && !facts.approvedByName().isBlank() ? facts.approvedByName()
                        : String.valueOf(facts.approvedBy()))), 0));
        // Which output intent PrintReadyStamp embedded, and whether it is still the interim one (B35).
        blocks.add(Paragraph.of(t.getString(intent.interim() ? "design.instruction.pdfxInterim"
                : "design.instruction.pdfx").formatted(intent.outputConditionIdentifier())).after(6));

        String caption = t.getString("document.sign.voucher");
        blocks.add(new Signatures(null, List.of(
                new Signer(t.getString("design.instruction.sign.drawnUp"), caption, null),
                new Signer(t.getString("design.instruction.sign.workshop"), caption, null),
                new Signer(t.getString("design.instruction.sign.approver"), caption, null))));
        return BusinessDocument.draw(fonts, Layout.commercial(DocumentParts.ACCENT, facts.customerSku(),
                        head.name(), t.getString("document.page"), null),
                t.getString("design.instruction.title") + " " + facts.customerSku(), blocks);
    }

    /**
     * How a tapered cup's wall is laid out in the print file, for the shop to bend it right (owner decision N1): the
     * rectangle along the median circumference it bends to the cone in prepress, or the sector printed flat and formed.
     * A straight cup, a bag or a box has one form and says nothing.
     */
    private static Optional<Field> artworkForm(ResourceBundle t, PrintConfig template,
                                               Map<String, PrintArtwork.Page> pages) {
        if (!(template.model() instanceof CupModel cup) || template.printAreas().isEmpty()) {
            return Optional.empty();
        }
        PrintArea area = template.printAreas().get(0);
        PrintArtwork.Page page = pages.get(area.code());
        if (page == null || !PrintSurface.of(cup, area).sector()) {
            return Optional.empty();
        }
        if (!PrintArtwork.RECT_MEDIAN.equals(page.form())) {
            return Optional.of(field(t, "design.instruction.artwork",
                    t.getString("design.instruction.artwork.FLAT_DEVELOPED")));
        }
        int[] stretch = PrintArtwork.medianStretchPct(cup);
        return Optional.of(field(t, "design.instruction.artwork", t.getString(
                "design.instruction.artwork.RECT_MEDIAN").formatted(mm(page.widthMm()), mm(page.heightMm()),
                stretch[0], stretch[1])));
    }

    private static Field field(ResourceBundle t, String key, String value) {
        return Field.of(t.getString(key), plain(value));
    }

    private static String plain(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    private static String plain(BigDecimal value) {
        return value == null ? "-" : value.stripTrailingZeros().toPlainString().replace('.', ',');
    }

    /** Millimetres to one decimal, with the comma a Vietnamese paper writes a decimal with. */
    private static String mm(double value) {
        return String.format(Locale.ROOT, "%.1f", value).replace('.', ',');
    }
}
