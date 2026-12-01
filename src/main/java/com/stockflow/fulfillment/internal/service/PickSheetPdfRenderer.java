package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.document.Letterhead;
import com.stockflow.common.document.SellerLetterhead;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.label.LabelFonts;
import com.stockflow.common.label.PickSheet;
import com.stockflow.fulfillment.api.FulfillmentTask;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Draws a task's pick sheet with {@link PickSheet}, under the letterhead the LPN list carries: the StockFlowCommerce
 * logo ({@code branding/stockflow-logo.png}) and the company's address and contacts from {@code stockflow.seller.*}. A
 * blank field is left out, never refused: the sheet is a working paper.
 *
 * <p>The paper's number is the task's: a sheet printed twice is the same task's. Knows nothing about persistence: it
 * runs after the read-only transaction of {@link PickSheets} has ended.</p>
 */
@Component
public class PickSheetPdfRenderer {

    static final String LOGO = "branding/stockflow-logo.png";

    private static final DateTimeFormatter PRINTED_AT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");

    private final LabelFonts fonts;
    private final SellerLetterhead seller;
    private final Clock clock;
    private final byte[] logo;

    public PickSheetPdfRenderer(LabelFonts fonts, SellerLetterhead seller, Clock clock) {
        this.fonts = fonts;
        this.seller = seller;
        this.clock = clock;
        this.logo = read(LOGO);
    }

    /** @param printedBy who prints it */
    public byte[] render(PickSheets.Content content, String printedBy) {
        ZonedDateTime now = clock.instant().atZone(BusinessCalendar.ZONE);
        Letterhead company = seller.get();
        FulfillmentTask task = content.task();
        String number = task.taskNumber() == null ? task.taskId().toString() : task.taskNumber();
        String warehouse = task.warehouseName() == null ? task.warehouseCode() : task.warehouseName();
        return PickSheet.render(fonts, new PickSheet.Sheet(logo, blankToNull(company.address()),
                blankToNull(company.taxCode()), company.phone(), company.email(), number, now.toLocalDate(),
                PRINTED_AT.format(now), task.orderNumber(), warehouse, task.destination().name(),
                task.stagingLocationCode(), task.assignedUserName(), printedBy,
                content.cartons().stream().map(carton -> new PickSheet.Line(carton.bin(), carton.lpn(), carton.sku(),
                        carton.name(), carton.lot(), carton.unitsPerCarton())).toList()));
    }

    /** Read at startup: a logo missing from the jar should stop the deployment, not every print. */
    private static byte[] read(String path) {
        try (InputStream in = new ClassPathResource(path).getInputStream()) {
            return in.readAllBytes();
        } catch (IOException ex) {
            throw new UncheckedIOException("The pick sheet's logo " + path + " cannot be read", ex);
        }
    }

    /** The legal fields are not cleaned by {@link SellerLetterhead}: blank in a deployment without a seller. */
    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
