package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.export.XlsxTable;
import com.stockflow.common.export.XlsxTable.Column;
import com.stockflow.common.export.XlsxTable.Kind;
import com.stockflow.common.document.DocumentFormats;
import com.stockflow.common.document.DocumentParts;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.stream.Collectors;

/**
 * The manifest of a vehicle as a workbook (kltn-docs 09 BR-39, decision XUAT-EXCEL "bbbg": only the trip's handover
 * record has an Excel): the same content as the PDF ({@link ManifestDocument}) for whoever files or checks it in a
 * sheet - one sheet of the orders on the vehicle with their carton counts and weights, one of the cartons themselves,
 * by order, shipment and carton number.
 */
@Component
class ManifestWorkbook {

    /** One order of the first sheet. */
    record OrderRow(String orderNumber, String lots, String recipient, String phone, String address, int cartons,
                    BigDecimal weightKg) {
    }

    /** One carton of the second sheet. */
    record CartonRow(String orderNumber, String lot, int no, String labelCode, String lpn, String sku, Integer units,
                     BigDecimal weightKg, BigDecimal lengthCm, BigDecimal widthCm, BigDecimal heightCm) {
    }

    byte[] write(Dispatching.Manifest m) {
        List<OrderRow> orders = new ArrayList<>();
        List<CartonRow> cartons = new ArrayList<>();
        for (Map.Entry<String, List<Dispatching.ManifestShipment>> order : ManifestDocument.byOrder(m).entrySet()) {
            List<Dispatching.ManifestShipment> shipments = order.getValue();
            Dispatching.ManifestShipment first = shipments.getFirst();
            int count = 0;
            BigDecimal kg = BigDecimal.ZERO;
            for (Dispatching.ManifestShipment shipment : shipments) {
                int no = 0;
                for (Dispatching.ManifestParcel p : shipment.packages()) {
                    cartons.add(new CartonRow(order.getKey(), shipment.shipmentCode(), ++no,
                            p.labelBarcode() != null ? p.labelBarcode() : p.labelCode(), p.lpn(), p.sku(),
                            p.sku() == null ? null : p.units(), p.weightKg(), p.lengthCm(), p.widthCm(),
                            p.heightCm()));
                    count++;
                    kg = kg.add(p.weightKg() == null ? BigDecimal.ZERO : p.weightKg());
                }
            }
            orders.add(new OrderRow(order.getKey(), String.join(", ", shipments.stream()
                    .map(Dispatching.ManifestShipment::shipmentCode).toList()), first.recipientName(),
                    first.recipientPhone(), first.deliveryAddress(), count, kg));
        }
        ResourceBundle t = DocumentParts.bundle();
        List<String> title = new ArrayList<>();
        title.add(t.getString("manifest.xlsx.title").formatted(m.loadCode()));
        title.add(java.util.stream.Stream.of(
                        m.vehiclePlate() == null ? null : t.getString("manifest.xlsx.vehicle").formatted(m.vehiclePlate()),
                        m.carrierName() == null ? null : t.getString("manifest.xlsx.carrier").formatted(m.carrierName()),
                        m.waybillNo() == null ? null : t.getString("manifest.xlsx.waybill").formatted(m.waybillNo()))
                .filter(Objects::nonNull).collect(Collectors.joining(" · ")));
        title.add(t.getString("manifest.xlsx.exportedAt").formatted(DocumentFormats.moment(m.printedAt())));
        return XlsxTable.write(List.of(
                new XlsxTable.Sheet<>(t.getString("manifest.xlsx.sheet.orders"), title, List.<Column<OrderRow>>of(
                        new Column<>(t.getString("manifest.xlsx.col.order"), Kind.TEXT, OrderRow::orderNumber),
                        new Column<>(t.getString("manifest.xlsx.col.lots"), Kind.TEXT, OrderRow::lots),
                        new Column<>(t.getString("manifest.xlsx.col.recipient"), Kind.TEXT, OrderRow::recipient),
                        new Column<>(t.getString("manifest.xlsx.col.phone"), Kind.TEXT, OrderRow::phone),
                        new Column<>(t.getString("manifest.xlsx.col.address"), Kind.TEXT, OrderRow::address),
                        new Column<>(t.getString("manifest.xlsx.col.cartons"), Kind.INTEGER, OrderRow::cartons),
                        new Column<>(t.getString("manifest.xlsx.col.weight"), Kind.DECIMAL, OrderRow::weightKg)),
                        orders),
                new XlsxTable.Sheet<>(t.getString("manifest.xlsx.sheet.cartons"), title, List.<Column<CartonRow>>of(
                        new Column<>(t.getString("manifest.xlsx.col.order"), Kind.TEXT, CartonRow::orderNumber),
                        new Column<>(t.getString("manifest.xlsx.col.lots"), Kind.TEXT, CartonRow::lot),
                        new Column<>(t.getString("manifest.xlsx.col.no"), Kind.INTEGER, CartonRow::no),
                        new Column<>(t.getString("manifest.xlsx.col.code"), Kind.TEXT, CartonRow::labelCode),
                        new Column<>(t.getString("manifest.xlsx.col.lpn"), Kind.TEXT, CartonRow::lpn),
                        new Column<>(t.getString("manifest.xlsx.col.sku"), Kind.TEXT, CartonRow::sku),
                        new Column<>(t.getString("manifest.xlsx.col.units"), Kind.INTEGER, CartonRow::units),
                        new Column<>(t.getString("manifest.xlsx.col.weight"), Kind.DECIMAL, CartonRow::weightKg),
                        new Column<>(t.getString("manifest.xlsx.col.length"), Kind.DECIMAL, CartonRow::lengthCm),
                        new Column<>(t.getString("manifest.xlsx.col.width"), Kind.DECIMAL, CartonRow::widthCm),
                        new Column<>(t.getString("manifest.xlsx.col.height"), Kind.DECIMAL, CartonRow::heightCm)),
                        cartons)));
    }
}
