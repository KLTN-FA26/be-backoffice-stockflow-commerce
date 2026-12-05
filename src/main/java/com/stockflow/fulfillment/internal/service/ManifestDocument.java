package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.document.BusinessDocument;
import com.stockflow.common.document.BusinessDocument.Align;
import com.stockflow.common.document.BusinessDocument.Block;
import com.stockflow.common.document.BusinessDocument.Cell;
import com.stockflow.common.document.BusinessDocument.Column;
import com.stockflow.common.document.BusinessDocument.Field;
import com.stockflow.common.document.BusinessDocument.Fields;
import com.stockflow.common.document.BusinessDocument.Heading;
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

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.stream.Collectors;

/**
 * Draws the manifest of a vehicle - "biên bản bàn giao vận chuyển" - as a PDF (kltn-docs 09 §3 Output,
 * BR-39; decisions XUAT-MANIFEST-WEB, XUAT-EXCEL 04/12/2026): what the warehouse hands the vehicle's driver, and both
 * sign on paper (the warehouse and the driver: decision NC-5, 04/12/2026; the title is "BIÊN BẢN BÀN GIAO VẬN CHUYỂN"). It is drawn on the server from {@link Dispatching.Manifest} - what the vehicle carries now, the parcels
 * its plan placed on it - and replaces the page the browser used to print.
 *
 * <p>The head names the trip, the plan and the vehicle, the warehouse, the plate, the driver and the
 * waybill number; the cartons follow grouped by order (by order number), each order with who receives it and where, one
 * row per carton by the code its label carries (the barcode a scanner reads) with its LPN small beside it, and what it
 * holds, weighs and measures; the totals close the list; and the warehouse's and the driver's signature boxes.
 * There is no "loaded" column - nobody scans a parcel onto a vehicle any more - and no draft banner: a vehicle that was
 * called off says so instead ("CHUYẾN ĐÃ HUỶ").</p>
 */
@Component
class ManifestDocument {

    private final DocumentFonts fonts;
    private final SellerLetterhead letterhead;

    ManifestDocument(DocumentFonts fonts, SellerLetterhead letterhead) {
        this.fonts = fonts;
        this.letterhead = letterhead;
    }

    /** The shipments of the manifest grouped by order: by order number, then the order's shipments by code. */
    static Map<String, List<Dispatching.ManifestShipment>> byOrder(Dispatching.Manifest m) {
        Map<String, List<Dispatching.ManifestShipment>> grouped = new LinkedHashMap<>();
        m.shipments().stream()
                .sorted(Comparator.comparing(Dispatching.ManifestShipment::orderNumber,
                                Comparator.nullsLast(Comparator.<String>naturalOrder()))
                        .thenComparing(Dispatching.ManifestShipment::shipmentCode))
                .forEach(s -> grouped.computeIfAbsent(Objects.toString(s.orderNumber(), ""), k -> new ArrayList<>())
                        .add(s));
        return grouped;
    }

    /** A weight as the papers write it: at most two decimals, a decimal comma. */
    static String weight(BigDecimal kg) {
        BigDecimal value = (kg == null ? BigDecimal.ZERO : kg).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros();
        return (value.scale() < 0 ? value.setScale(0) : value).toPlainString().replace('.', ',');
    }

    /** "60 x 40 x 35": the carton's three sides in cm, or empty when it has none recorded. */
    static String size(Dispatching.ManifestParcel p) {
        if (p.lengthCm() == null || p.widthCm() == null || p.heightCm() == null) {
            return "";
        }
        return weight(p.lengthCm()) + " x " + weight(p.widthCm()) + " x " + weight(p.heightCm());
    }

    byte[] render(Dispatching.Manifest m) {
        ResourceBundle t = DocumentParts.bundle();
        Letterhead head = letterhead.get();
        List<Block> blocks = new ArrayList<>();
        LocalDate printedOn = LocalDate.ofInstant(m.printedAt(), DocumentFormats.VIETNAM);
        blocks.add(DocumentParts.recordHead(t, head, m.loadCode(), printedOn));
        String title = t.getString("manifest.pdf.title");
        blocks.add(new Title(title, null, t.getString("manifest.pdf.trip").formatted(m.loadCode())));
        if ("CANCELLED".equals(m.status())) {
            blocks.add(Paragraph.bold(t.getString("manifest.pdf.cancelled")).align(Align.CENTRE));
        }
        // NC-2b: the waybill number is printed as a barcode and a QR code, what a scanner at the dock reads.
        if (m.waybillNo() != null && m.waybillNo().matches("[A-Z0-9-]+")) {
            blocks.add(BusinessDocument.codes(m.waybillNo()));
        }
        String blank = t.getString("document.blank");
        List<Field> head1 = new ArrayList<>();
        if (m.loadPlanCode() != null) {
            String vehicle = m.vehicleSeq() == null ? m.loadPlanCode() : t.getString("manifest.pdf.vehicleOfPlan")
                    .formatted(m.loadPlanCode(), m.vehicleSeq());
            head1.add(Field.of(t.getString("manifest.pdf.plan"), DocumentParts.filled(m.vehicleTypeCode())
                    ? vehicle + " (" + m.vehicleTypeCode() + ")" : vehicle));
        }
        head1.add(Field.of(t.getString("manifest.pdf.warehouse"), joined(" - ", m.warehouseName(),
                m.warehouseAddress(), blank)));
        head1.add(Field.of(t.getString("manifest.pdf.plate"), DocumentParts.orBlank(t, m.vehiclePlate())));
        head1.add(Field.of(t.getString("manifest.pdf.driver"), joined(" - ", m.driverName(), m.driverPhone(),
                blank)));
        head1.add(Field.of(t.getString("manifest.pdf.waybill"), DocumentParts.orBlank(t, m.waybillNo())));
        head1.add(Field.of(t.getString("manifest.pdf.printedAt"), DocumentFormats.moment(m.printedAt())));
        blocks.add(new Fields(head1, 0));

        int totalCartons = 0;
        BigDecimal totalWeight = BigDecimal.ZERO;
        for (Map.Entry<String, List<Dispatching.ManifestShipment>> order : byOrder(m).entrySet()) {
            List<Dispatching.ManifestShipment> shipments = order.getValue();
            Dispatching.ManifestShipment first = shipments.getFirst();
            blocks.add(new Heading(t.getString("manifest.pdf.order").formatted(order.getKey())));
            List<Field> who = new ArrayList<>();
            who.add(Field.of(t.getString("manifest.pdf.lots"), shipments.stream()
                    .map(Dispatching.ManifestShipment::shipmentCode).collect(Collectors.joining(", "))));
            who.add(Field.of(t.getString("manifest.pdf.recipient"), DocumentParts.orBlank(t, first.recipientName())));
            who.add(Field.of(t.getString("manifest.pdf.phone"), DocumentParts.orBlank(t, first.recipientPhone())));
            who.add(Field.of(t.getString("manifest.pdf.deliveryAddress"),
                    DocumentParts.orBlank(t, first.deliveryAddress())));
            blocks.add(new Fields(who, 0));
            List<List<Cell>> rows = new ArrayList<>();
            int no = 0;
            int cartons = 0;
            BigDecimal kg = BigDecimal.ZERO;
            for (Dispatching.ManifestShipment shipment : shipments) {
                for (Dispatching.ManifestParcel p : shipment.packages()) {
                    rows.add(List.of(Cell.of(String.valueOf(++no)),
                            Cell.bold(p.labelBarcode() != null ? p.labelBarcode() : p.labelCode())
                                    .details(DocumentParts.filled(p.lpn()) ? List.of(p.lpn()) : List.of()),
                            Cell.of(p.sku() == null ? "" : p.sku()),
                            Cell.of(p.sku() == null ? "" : DocumentFormats.number(p.units())),
                            Cell.of(weight(p.weightKg())), Cell.of(size(p))));
                    cartons++;
                    kg = kg.add(p.weightKg() == null ? BigDecimal.ZERO : p.weightKg());
                }
            }
            blocks.add(new Table(List.of(new Column(t.getString("document.goods.no"), 24, Align.CENTRE),
                    new Column(t.getString("manifest.pdf.col.code"), 150, Align.LEFT),
                    new Column(t.getString("manifest.pdf.col.sku"), 82, Align.LEFT),
                    new Column(t.getString("manifest.pdf.col.units"), 44, Align.RIGHT),
                    new Column(t.getString("manifest.pdf.col.weight"), 56, Align.RIGHT),
                    new Column(t.getString("manifest.pdf.col.size"), 90, Align.RIGHT)), rows));
            blocks.add(Paragraph.of(Run.bold(t.getString("manifest.pdf.orderTotal").formatted(cartons, weight(kg))))
                    .align(Align.RIGHT).after(6));
            totalCartons += cartons;
            totalWeight = totalWeight.add(kg);
        }
        blocks.add(new Heading(t.getString("manifest.pdf.totals")));
        blocks.add(new Fields(List.of(
                Field.of(t.getString("manifest.pdf.totalLots"), DocumentFormats.number(m.shipmentCount())),
                Field.of(t.getString("manifest.pdf.totalCartons"), DocumentFormats.number(totalCartons)),
                Field.of(t.getString("manifest.pdf.totalWeight"), weight(totalWeight) + " kg")), 0));
        String caption = t.getString("document.sign.named");
        blocks.add(new Signatures(null, List.of(
                new Signer(t.getString("manifest.pdf.sign.warehouse"), caption, null),
                new Signer(t.getString("manifest.pdf.sign.driver"), caption, null)),
                BusinessDocument.mm(14)));
        return BusinessDocument.draw(fonts, DocumentParts.official(t, m.loadCode(), null),
                title + " " + m.loadCode(), blocks);
    }

    /** The parts that are filled, joined; {@code whenNone} (null for nothing) when none is. */
    private static String joined(String glue, String first, String second, String whenNone) {
        String text = java.util.stream.Stream.of(first, second).filter(DocumentParts::filled)
                .collect(Collectors.joining(glue));
        return text.isEmpty() ? whenNone : text;
    }
}
