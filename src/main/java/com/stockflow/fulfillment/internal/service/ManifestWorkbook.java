package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.document.DocumentFormats;
import com.stockflow.common.document.DocumentParts;
import com.stockflow.common.export.XlsxTable;
import com.stockflow.common.export.XlsxTable.Column;
import com.stockflow.common.export.XlsxTable.Kind;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The manifest of a vehicle as a workbook (kltn-docs 09 BR-39, decision XUAT-EXCEL "bbbg": only the trip's handover
 * record has an Excel): the same content as the PDF ({@link ManifestDocument}) for whoever files or checks it in a
 * sheet - "Theo đơn" one row per order on the vehicle (who it is for, cartons, pieces, gross kg, m³), "Theo loại thùng"
 * one row per carton type (the SKU) of each order with its packing, and "Chi tiết kiện" the cartons themselves by order,
 * shipment and carton number. The totals of the vehicle are in the title lines of the first two sheets.
 */
@Component
class ManifestWorkbook {

    /** One order of the first sheet. */
    record OrderRow(String orderNumber, String lots, String company, String recipient, String phone, String address,
                    int cartons, long units, BigDecimal weightKg, BigDecimal volumeM3) {
    }

    /** One carton type of one order: the second sheet. */
    record TypeRow(String orderNumber, String sku, String name, int unitsPerCarton, BigDecimal lengthCm,
                   BigDecimal widthCm, BigDecimal heightCm, BigDecimal cartonKg, int cartons, long units,
                   BigDecimal weightKg, BigDecimal volumeM3) {
    }

    /** One carton of the third sheet. */
    record CartonRow(String orderNumber, String lot, int no, String labelCode, String lpn, String sku, Integer units,
                     BigDecimal weightKg, BigDecimal lengthCm, BigDecimal widthCm, BigDecimal heightCm) {
    }

    byte[] write(Dispatching.Manifest m) {
        return write(m, ManifestFiles.Names.NONE);
    }

    byte[] write(Dispatching.Manifest m, ManifestFiles.Names names) {
        List<OrderRow> orders = new ArrayList<>();
        List<TypeRow> types = new ArrayList<>();
        List<CartonRow> cartons = new ArrayList<>();
        List<ManifestDocument.OrderGroup> groups = ManifestDocument.orders(m, names);
        for (ManifestDocument.OrderGroup order : groups) {
            Dispatching.ManifestShipment first = order.first();
            orders.add(new OrderRow(order.orderNumber(), order.lots(), order.company(), first.recipientName(),
                    first.recipientPhone(), first.deliveryAddress(), order.totals().cartons(), order.totals().units(),
                    order.totals().kg(), order.totals().m3()));
            for (CartonTypes.Type type : order.types()) {
                types.add(new TypeRow(order.orderNumber(), type.sku(), type.name(), type.unitsPerCarton(),
                        type.lengthCm(), type.widthCm(), type.heightCm(), type.cartonKg(), type.cartons(),
                        type.units(), type.kg(), type.m3()));
            }
            for (Dispatching.ManifestShipment shipment : order.shipments()) {
                int no = 0;
                for (Dispatching.ManifestParcel p : shipment.packages()) {
                    cartons.add(new CartonRow(order.orderNumber(), shipment.shipmentCode(), ++no,
                            p.labelBarcode() != null ? p.labelBarcode() : p.labelCode(), p.lpn(), p.sku(),
                            p.sku() == null ? null : p.units(), p.weightKg(), p.lengthCm(), p.widthCm(),
                            p.heightCm()));
                }
            }
        }
        CartonTypes.Totals all = ManifestDocument.vehicleTotals(groups);
        ResourceBundle t = DocumentParts.bundle();
        List<String> title = new ArrayList<>();
        title.add(t.getString("manifest.xlsx.title").formatted(m.loadCode()));
        title.add(Stream.of(
                        m.vehiclePlate() == null ? null : t.getString("manifest.xlsx.vehicle").formatted(m.vehiclePlate()),
                        m.waybillNo() == null ? null : t.getString("manifest.xlsx.waybill").formatted(m.waybillNo()))
                .filter(Objects::nonNull).collect(Collectors.joining(" · ")));
        title.add(t.getString("manifest.xlsx.exportedAt").formatted(DocumentFormats.moment(m.printedAt())));
        List<String> totalled = new ArrayList<>(title);
        totalled.add(t.getString("manifest.xlsx.totals").formatted(DocumentFormats.number(all.cartons()),
                DocumentFormats.number(all.units()), all.kg() == null ? "-" : CartonTypes.kg(all.kg()),
                all.m3() == null ? "-" : CartonTypes.m3(all.m3())));
        return XlsxTable.write(List.of(
                new XlsxTable.Sheet<>(t.getString("manifest.xlsx.sheet.orders"), totalled, List.<Column<OrderRow>>of(
                        new Column<>(t.getString("manifest.xlsx.col.order"), Kind.TEXT, OrderRow::orderNumber),
                        new Column<>(t.getString("manifest.xlsx.col.lots"), Kind.TEXT, OrderRow::lots),
                        new Column<>(t.getString("manifest.xlsx.col.company"), Kind.TEXT, OrderRow::company),
                        new Column<>(t.getString("manifest.xlsx.col.recipient"), Kind.TEXT, OrderRow::recipient),
                        new Column<>(t.getString("manifest.xlsx.col.phone"), Kind.TEXT, OrderRow::phone),
                        new Column<>(t.getString("manifest.xlsx.col.address"), Kind.TEXT, OrderRow::address),
                        new Column<>(t.getString("manifest.xlsx.col.cartons"), Kind.INTEGER, OrderRow::cartons),
                        new Column<>(t.getString("manifest.xlsx.col.units"), Kind.INTEGER, OrderRow::units),
                        new Column<>(t.getString("manifest.xlsx.col.weight"), Kind.DECIMAL, OrderRow::weightKg),
                        new Column<>(t.getString("manifest.xlsx.col.volume"), Kind.DECIMAL, OrderRow::volumeM3)),
                        orders),
                new XlsxTable.Sheet<>(t.getString("manifest.xlsx.sheet.types"), totalled, List.<Column<TypeRow>>of(
                        new Column<>(t.getString("manifest.xlsx.col.order"), Kind.TEXT, TypeRow::orderNumber),
                        new Column<>(t.getString("manifest.xlsx.col.sku"), Kind.TEXT, TypeRow::sku),
                        new Column<>(t.getString("manifest.xlsx.col.name"), Kind.TEXT, TypeRow::name),
                        new Column<>(t.getString("manifest.xlsx.col.perCarton"), Kind.INTEGER, TypeRow::unitsPerCarton),
                        new Column<>(t.getString("manifest.xlsx.col.length"), Kind.DECIMAL, TypeRow::lengthCm),
                        new Column<>(t.getString("manifest.xlsx.col.width"), Kind.DECIMAL, TypeRow::widthCm),
                        new Column<>(t.getString("manifest.xlsx.col.height"), Kind.DECIMAL, TypeRow::heightCm),
                        new Column<>(t.getString("manifest.xlsx.col.cartonKg"), Kind.DECIMAL, TypeRow::cartonKg),
                        new Column<>(t.getString("manifest.xlsx.col.cartons"), Kind.INTEGER, TypeRow::cartons),
                        new Column<>(t.getString("manifest.xlsx.col.units"), Kind.INTEGER, TypeRow::units),
                        new Column<>(t.getString("manifest.xlsx.col.weight"), Kind.DECIMAL, TypeRow::weightKg),
                        new Column<>(t.getString("manifest.xlsx.col.volume"), Kind.DECIMAL, TypeRow::volumeM3)),
                        types),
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
