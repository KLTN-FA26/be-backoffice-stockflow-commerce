package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.document.BusinessDocument;
import com.stockflow.common.document.BusinessDocument.Align;
import com.stockflow.common.document.BusinessDocument.Block;
import com.stockflow.common.document.BusinessDocument.Cell;
import com.stockflow.common.document.BusinessDocument.Column;
import com.stockflow.common.document.BusinessDocument.Field;
import com.stockflow.common.document.BusinessDocument.Fields;
import com.stockflow.common.document.BusinessDocument.Heading;
import com.stockflow.common.document.BusinessDocument.PageBreak;
import com.stockflow.common.document.BusinessDocument.Paragraph;
import com.stockflow.common.document.BusinessDocument.Run;
import com.stockflow.common.document.BusinessDocument.Signatures;
import com.stockflow.common.document.BusinessDocument.Signer;
import com.stockflow.common.document.BusinessDocument.Table;
import com.stockflow.common.document.BusinessDocument.Together;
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
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Draws the manifest of a vehicle - "biên bản bàn giao vận chuyển kiêm bảng kê hàng hoá xếp lên xe" - as a PDF
 * (kltn-docs 09 §3 Output, BR-39; decisions XUAT-MANIFEST-WEB, XUAT-EXCEL 04/12/2026, the WF04 set 05/12/2026): what the
 * warehouse hands the vehicle's driver, and both sign on paper (the warehouse and the driver: decision NC-5). It is drawn
 * on the server from {@link Dispatching.Manifest} - what the vehicle carries now, the parcels its plan placed on it.
 *
 * <p>Page 1: the head names the trip, the plan, the vehicle (type, cargo box, payload), the warehouse, the plate, the
 * driver and the waybill number; part 1 totals each order on the vehicle (cartons, pieces, gross kg, m³); part 2 lists,
 * per order, <b>one row per carton type</b> - the SKU with its packing ("1.000 cái/thùng", size, kg per carton) - with
 * the cartons, pieces, kg and m³ and a box to tick, a subtotal under each order; "TỔNG HÀNG TRÊN XE" closes it with the
 * sentence by which the warehouse confirms the loaded weight (Nghị định 158/2024/NĐ-CP Điều 8 khoản 8: the shipper signs
 * the weight on the carrier's waybill); then the signature boxes of the warehouse and the driver. Page 2 is the annex:
 * every carton on the vehicle by its LPN and the code its label carries, to check a carton against.</p>
 *
 * <p>No carton is "x of N": there is no per-order carton number, no part carton and no carrier line (WF04, 05/12/2026).
 * There is no "loaded" column - nobody scans a parcel onto a vehicle any more - and no draft banner: a vehicle that was
 * called off says so instead ("CHUYẾN ĐÃ HUỶ"). What is not on record (a carton's weight, a vehicle's box) is left out,
 * not guessed.</p>
 */
@Component
class ManifestDocument {

    /** One order of the vehicle: its shipments, who it is for, and its goods by carton type. */
    record OrderGroup(String orderNumber, List<Dispatching.ManifestShipment> shipments, String company,
                      List<CartonTypes.Type> types, CartonTypes.Totals totals) {

        Dispatching.ManifestShipment first() {
            return shipments.getFirst();
        }

        /** The company the order is for, or - while none is on record - the person who receives it. */
        String buyer() {
            return DocumentParts.filled(company) ? company : first().recipientName();
        }

        String lots() {
            return shipments.stream().map(Dispatching.ManifestShipment::shipmentCode)
                    .collect(Collectors.joining(", "));
        }
    }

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

    /** The orders of the vehicle with their goods grouped by carton type (the SKU), named from the catalogue. */
    static List<OrderGroup> orders(Dispatching.Manifest m, ManifestFiles.Names names) {
        List<OrderGroup> groups = new ArrayList<>();
        byOrder(m).forEach((number, shipments) -> {
            List<CartonTypes.Carton> cartons = new ArrayList<>();
            for (Dispatching.ManifestShipment shipment : shipments) {
                for (Dispatching.ManifestParcel p : shipment.packages()) {
                    cartons.add(new CartonTypes.Carton(p.sku() == null ? "" : p.sku(), null, p.sku() == null ? 0
                            : p.units(), p.weightKg(), p.lengthCm(), p.widthCm(), p.heightCm()));
                }
            }
            List<CartonTypes.Type> types = CartonTypes.named(CartonTypes.group(cartons), names.skuNames());
            UUID customer = shipments.getFirst().customerId();
            groups.add(new OrderGroup(number, shipments, customer == null ? null : names.customerNames().get(customer),
                    types, CartonTypes.total(types)));
        });
        return groups;
    }

    /** What the whole vehicle adds up to: the orders' totals added; a weight or volume only when every row has one. */
    static CartonTypes.Totals vehicleTotals(List<OrderGroup> orders) {
        return CartonTypes.total(orders.stream().flatMap(o -> o.types().stream()).toList());
    }

    /** A weight as the papers write it: at most two decimals, a decimal comma. */
    static String weight(BigDecimal kg) {
        BigDecimal value = (kg == null ? BigDecimal.ZERO : kg).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros();
        return (value.scale() < 0 ? value.setScale(0) : value).toPlainString().replace('.', ',');
    }

    /** "4,30 × 1,80 × 1,80 m · 1.900 kg": the cargo box and the payload, or empty when the box is not recorded. */
    private static String box(ResourceBundle t, Dispatching.VehicleView v) {
        if (v == null || v.boxLengthMm() <= 0 || v.boxWidthMm() <= 0 || v.boxHeightMm() <= 0) {
            return "";
        }
        String size = Stream.of(v.boxLengthMm(), v.boxWidthMm(), v.boxHeightMm()).map(mm -> BigDecimal.valueOf(mm)
                .movePointLeft(3).setScale(2, RoundingMode.HALF_UP).toPlainString().replace('.', ','))
                .collect(Collectors.joining(" × "));
        return v.maxPayloadKg() == null ? t.getString("manifest.pdf.boxOnly").formatted(size)
                : t.getString("manifest.pdf.box").formatted(size, DocumentFormats.number(v.maxPayloadKg()
                .setScale(0, RoundingMode.HALF_UP).longValue()));
    }

    byte[] render(Dispatching.Manifest m) {
        return render(m, ManifestFiles.Names.NONE);
    }

    byte[] render(Dispatching.Manifest m, ManifestFiles.Names names) {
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
        // 09 BR-24, §4.2 step 8 (XR-2): the trip code is printed as a barcode and a QR code, what a scanner at the dock
        // and the driver's app read; a trip of before keeps the waybill number it was printed with (NC-2b).
        String scanned = m.waybillNo() != null ? m.waybillNo() : m.loadCode();
        if (scanned != null && scanned.matches("[A-Z0-9-]+")) {
            blocks.add(BusinessDocument.codes(scanned));
        }
        String blank = t.getString("document.blank");
        List<Field> head1 = new ArrayList<>();
        if (DocumentParts.filled(head.taxCode())) {
            head1.add(Field.of(t.getString("document.party.taxCode"), head.taxCode()));
        }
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
        if (m.vehicle() != null && DocumentParts.filled(m.vehicle().typeName())) {
            head1.add(Field.of(t.getString("manifest.pdf.vehicleType"), m.vehicle().typeName()));
        }
        String box = box(t, m.vehicle());
        if (!box.isEmpty()) {
            head1.add(Field.of(t.getString("manifest.pdf.boxLabel"), box));
        }
        if (m.waybillNo() != null) {
            // History: a trip booked before XR-2 names its waybill number; a trip assigned has its trip code only.
            head1.add(Field.of(t.getString("manifest.pdf.waybill"), m.waybillNo()));
        }
        String printed = DocumentFormats.moment(m.printedAt());
        head1.add(Field.of(t.getString("manifest.pdf.printedAt"), DocumentParts.filled(names.printedBy())
                ? printed + " " + t.getString("manifest.pdf.printedBy").formatted(names.printedBy()) : printed));
        blocks.add(new Fields(head1, 0));

        List<OrderGroup> orders = orders(m, names);
        CartonTypes.Totals all = vehicleTotals(orders);

        // 1. Each order on the vehicle: who it is for and how much of it is aboard.
        blocks.add(new Heading(t.getString("manifest.pdf.part1")));
        List<List<Cell>> summary = new ArrayList<>();
        int no = 0;
        for (OrderGroup order : orders) {
            Dispatching.ManifestShipment first = order.first();
            List<String> who = new ArrayList<>();
            if (DocumentParts.filled(first.deliveryAddress())) {
                who.add(first.deliveryAddress());
            }
            String contact = joined(" - ", first.recipientName(), first.recipientPhone(), "");
            if (DocumentParts.filled(order.company()) && !contact.isEmpty()) {
                who.add(contact);
            } else if (!DocumentParts.filled(order.company()) && DocumentParts.filled(first.recipientPhone())) {
                who.add(first.recipientPhone());
            }
            summary.add(List.of(Cell.of(String.valueOf(++no)),
                    Cell.bold(order.orderNumber()).details(List.of(t.getString("manifest.pdf.lotOf")
                            .formatted(order.lots()))),
                    Cell.of(DocumentParts.orBlank(t, order.buyer())).details(who),
                    Cell.bold(DocumentFormats.number(order.totals().cartons())),
                    Cell.of(DocumentFormats.number(order.totals().units())),
                    Cell.of(CartonTypes.kg(order.totals().kg())), Cell.of(CartonTypes.m3(order.totals().m3()))));
        }
        summary.add(List.of(Cell.of(""), Cell.of(""), Cell.bold(t.getString("manifest.pdf.tripTotal")).align(Align.RIGHT),
                Cell.bold(DocumentFormats.number(all.cartons())), Cell.bold(DocumentFormats.number(all.units())),
                Cell.bold(CartonTypes.kg(all.kg())), Cell.bold(CartonTypes.m3(all.m3()))));
        blocks.add(new Table(List.of(new Column(t.getString("document.goods.no"), 24, Align.CENTRE),
                new Column(t.getString("manifest.pdf.col.order"), 118, Align.LEFT),
                new Column(t.getString("manifest.pdf.col.buyer"), 190, Align.LEFT),
                new Column(t.getString("manifest.pdf.col.cartons"), 40, Align.RIGHT),
                new Column(t.getString("manifest.pdf.col.pieces"), 48, Align.RIGHT),
                new Column(t.getString("manifest.pdf.col.kg"), 50, Align.RIGHT),
                new Column(t.getString("manifest.pdf.col.m3"), 50, Align.RIGHT)), summary));

        // 2. The cartons by type, order by order: one row per carton type, a subtotal under each order.
        // The heading goes over with the first order's heading and the start of its table, never alone at a page's foot.
        blocks.add(new Together(150));
        blocks.add(new Heading(t.getString("manifest.pdf.part2")));
        for (OrderGroup order : orders) {
            blocks.add(new Heading(orderHeading(t, order)));
            List<List<Cell>> rows = new ArrayList<>();
            int row = 0;
            for (CartonTypes.Type type : order.types()) {
                List<String> named = DocumentParts.filled(type.name()) ? List.of(type.name()) : List.of();
                Cell spec = Cell.bold(type.perCarton(t));
                if (!type.carton(t).isEmpty()) {
                    spec = spec.plain(List.of(type.carton(t)));
                }
                rows.add(List.of(Cell.of(String.valueOf(++row)), Cell.of(type.sku()).details(named), spec,
                        Cell.bold(DocumentFormats.number(type.cartons())),
                        Cell.of(DocumentFormats.number(type.units())), Cell.of(CartonTypes.kg(type.kg())),
                        Cell.of(CartonTypes.m3(type.m3())), Cell.tick()));
            }
            rows.add(List.of(Cell.of(""), Cell.bold(t.getString("manifest.pdf.orderTotal")
                            .formatted(order.orderNumber())).align(Align.RIGHT), Cell.of(""),
                    Cell.bold(DocumentFormats.number(order.totals().cartons())),
                    Cell.bold(DocumentFormats.number(order.totals().units())),
                    Cell.bold(CartonTypes.kg(order.totals().kg())), Cell.bold(CartonTypes.m3(order.totals().m3())),
                    Cell.of("")));
            blocks.add(new Table(List.of(new Column(t.getString("document.goods.no"), 24, Align.CENTRE),
                    new Column(t.getString("manifest.pdf.col.sku"), 166, Align.LEFT),
                    new Column(t.getString("manifest.pdf.col.packing"), 124, Align.LEFT),
                    new Column(t.getString("manifest.pdf.col.cartons"), 36, Align.RIGHT),
                    new Column(t.getString("manifest.pdf.col.total"), 46, Align.RIGHT),
                    new Column(t.getString("manifest.pdf.col.kgShort"), 42, Align.RIGHT),
                    new Column(t.getString("manifest.pdf.col.m3Short"), 38, Align.RIGHT),
                    new Column(t.getString("manifest.pdf.col.ticked"), 24, Align.CENTRE)), rows));
        }

        // The whole vehicle, and the weight the warehouse confirms (Nghị định 158/2024/NĐ-CP Điều 8 khoản 8).
        blocks.add(new Heading(t.getString("manifest.pdf.totals")));
        blocks.add(new Table(List.of(new Column(t.getString("manifest.pdf.col.cartons"), 25, Align.CENTRE),
                new Column(t.getString("manifest.pdf.col.pieces"), 25, Align.CENTRE),
                new Column(t.getString("manifest.pdf.col.kg"), 25, Align.CENTRE),
                new Column(t.getString("manifest.pdf.col.m3"), 25, Align.CENTRE)), List.of(List.of(
                Cell.bold(DocumentFormats.number(all.cartons())).align(Align.CENTRE),
                Cell.bold(DocumentFormats.number(all.units())).align(Align.CENTRE),
                Cell.bold(CartonTypes.kg(all.kg())).align(Align.CENTRE),
                Cell.bold(CartonTypes.m3(all.m3())).align(Align.CENTRE)))));
        if (all.kg() != null) {
            blocks.add(Paragraph.of(Run.bold(t.getString("manifest.pdf.confirmWeight") + " "),
                    Run.of(t.getString("manifest.pdf.confirmWeightText").formatted(CartonTypes.kg(all.kg()),
                            DocumentFormats.number(all.cartons())))).align(Align.LEFT));
        }
        blocks.add(DocumentParts.checkbox(t.getString("manifest.pdf.condition.good")
                .formatted(DocumentFormats.number(all.cartons())), 10));
        blocks.add(DocumentParts.checkbox(t.getString("manifest.pdf.condition.other"), 10));
        String caption = t.getString("document.sign.named");
        blocks.add(new Signatures(null, List.of(
                new Signer(t.getString("manifest.pdf.sign.warehouse"), caption, null),
                new Signer(t.getString("manifest.pdf.sign.driver"), caption, null)),
                BusinessDocument.mm(14)));

        // Annex: every carton on the vehicle by its LPN and the code its label carries.
        blocks.add(new PageBreak());
        blocks.add(new Title(t.getString("manifest.pdf.annex"), null, null));
        blocks.add(Paragraph.italic(m.waybillNo() != null
                ? t.getString("manifest.pdf.annexNote").formatted(m.loadCode(),
                        DocumentParts.orBlank(t, m.vehiclePlate()), m.waybillNo(), DocumentFormats.number(all.cartons()))
                : t.getString("manifest.pdf.annexNote.trip").formatted(m.loadCode(),
                        DocumentParts.orBlank(t, m.vehiclePlate()), DocumentParts.orBlank(t, m.driverName()),
                        DocumentFormats.number(all.cartons()))).align(Align.CENTRE));
        for (OrderGroup order : orders) {
            blocks.add(new Heading(orderHeading(t, order)));
            List<List<Cell>> rows = new ArrayList<>();
            int n = 0;
            for (Dispatching.ManifestShipment shipment : order.shipments()) {
                for (Dispatching.ManifestParcel p : shipment.packages()) {
                    rows.add(List.of(Cell.of(String.valueOf(++n)), Cell.of(p.sku() == null ? "" : p.sku()),
                            // An LPN and a label code are read and scanned whole: set smaller, never broken.
                            Cell.of(DocumentParts.filled(p.lpn()) ? p.lpn() : "").unbroken(),
                            Cell.of(p.labelBarcode() != null ? p.labelBarcode() : p.labelCode()).unbroken(),
                            Cell.of(p.sku() == null ? "" : DocumentFormats.number(p.units()))));
                }
            }
            blocks.add(new Table(List.of(new Column(t.getString("document.goods.no"), 22, Align.CENTRE),
                    new Column(t.getString("manifest.pdf.col.sku"), 150, Align.LEFT),
                    new Column(t.getString("manifest.pdf.col.lpn"), 118, Align.LEFT),
                    new Column(t.getString("manifest.pdf.col.label"), 138, Align.LEFT),
                    new Column(t.getString("manifest.pdf.col.units"), 36, Align.RIGHT)), rows));
        }
        return BusinessDocument.draw(fonts, DocumentParts.official(t, m.loadCode(), null),
                title + " " + m.loadCode(), blocks);
    }

    /** "Đơn SO-… · Công ty … · 27 thùng": what the table under it is the goods of. */
    private static String orderHeading(ResourceBundle t, OrderGroup order) {
        return Stream.of(t.getString("manifest.pdf.orderShort").formatted(order.orderNumber()), order.buyer(),
                        t.getString("manifest.pdf.cartonsOf").formatted(DocumentFormats.number(order.totals().cartons())))
                .filter(DocumentParts::filled).collect(Collectors.joining(" · "));
    }

    /** The parts that are filled, joined; {@code whenNone} (null for nothing) when none is. */
    private static String joined(String glue, String first, String second, String whenNone) {
        String text = Stream.of(first, second).filter(DocumentParts::filled).collect(Collectors.joining(glue));
        return text.isEmpty() ? whenNone : text;
    }
}
