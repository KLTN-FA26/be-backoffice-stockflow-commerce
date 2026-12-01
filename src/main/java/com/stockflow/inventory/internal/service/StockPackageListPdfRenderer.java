package com.stockflow.inventory.internal.service;

import com.stockflow.common.document.Letterhead;
import com.stockflow.common.document.SellerLetterhead;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.label.LabelFonts;
import com.stockflow.common.label.LpnListSheet;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Draws an LPN list into a PDF with {@link LpnListSheet}: the StockFlowCommerce letterhead - its logo, the one the back
 * office shows ({@code branding/stockflow-logo.png}, copied from the front end's {@code public/logo.png} at 320 px) -
 * with the company's address and contacts from {@code stockflow.seller.*}, the same lines a quotation is headed by.
 * A blank field is left out, never refused: the list is a working paper, not a contract.
 *
 * <p>The paper's number is the moment it was printed ({@code DS-yyyyMMdd-HHmmss}, Vietnam time): nothing is stored, and
 * two prints are told apart by it. Knows nothing about persistence: it runs after the read-only transaction that chose
 * the cartons has ended.</p>
 */
@Component
public class StockPackageListPdfRenderer {

    static final String LOGO = "branding/stockflow-logo.png";

    private static final DateTimeFormatter NUMBER = DateTimeFormatter.ofPattern("'DS-'yyyyMMdd-HHmmss");
    private static final DateTimeFormatter PRINTED_AT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");

    private final LabelFonts fonts;
    private final SellerLetterhead seller;
    private final Clock clock;
    private final byte[] logo;

    public StockPackageListPdfRenderer(LabelFonts fonts, SellerLetterhead seller, Clock clock) {
        this.fonts = fonts;
        this.seller = seller;
        this.clock = clock;
        this.logo = read(LOGO);
    }

    /**
     * @param location  the location the cartons were chosen at; null when they were named by LPN
     * @param printedBy who prints it
     * @throws IllegalArgumentException when there is no carton; the service refuses that case first
     */
    public byte[] render(List<StockPackageLabel> cartons, String location, String printedBy) {
        ZonedDateTime now = clock.instant().atZone(BusinessCalendar.ZONE);
        Letterhead company = seller.get();
        return LpnListSheet.render(fonts, new LpnListSheet.Sheet(logo, blankToNull(company.address()),
                blankToNull(company.taxCode()), company.phone(), company.email(), NUMBER.format(now),
                now.toLocalDate(), PRINTED_AT.format(now), location, printedBy,
                cartons.stream().map(carton -> new LpnListSheet.Line(carton.lpn(), carton.sku(), carton.name(),
                        carton.lot(), carton.counted(), carton.nominalQty(), carton.unit())).toList()));
    }

    /** Read at startup: a logo missing from the jar should stop the deployment, not every print. */
    private static byte[] read(String path) {
        try (InputStream in = new ClassPathResource(path).getInputStream()) {
            return in.readAllBytes();
        } catch (IOException ex) {
            throw new UncheckedIOException("The LPN list's logo " + path + " cannot be read", ex);
        }
    }

    /** The legal fields are not cleaned by {@link SellerLetterhead}: blank in a deployment without a seller. */
    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
