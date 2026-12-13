package com.stockflow.notification.internal.service;

import com.stockflow.common.security.SignedLinks;
import com.stockflow.notification.api.ProductionOrderDirectory;
import com.stockflow.notification.api.ProductionOrderMail;
import com.stockflow.notification.internal.domain.Email;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;

/**
 * Words the messages a producer receives about a production order (4A-3, kltn-docs 17 §4.3 steps 7, 10, 13): the order
 * sent, its sample approved, the order stopped. Plain text in Vietnamese, as the purchase-order mail was; the
 * reply goes to the coordinator who drew the order up.
 *
 * <p>The links to the slip, the print files and the rest of each design's dossier (its production instruction,
 * technical spec, preview, original images and source files, each only when it exists - task 3.3) are signed here, when the message is written ({@link SignedLinks}), and
 * live until {@link ProductionOrderMail#filesAvailableUntil()}: never stored, never logged - {@link Email#toString()}
 * prints sizes only. A deployment that has no public address configured gets a message saying the coordinator sends
 * the files, rather than links nobody can open.</p>
 *
 * <p>The order itself goes with its slip attached (owner, 2026-11-19): a print shop has the paper in hand without
 * following a link, the very bytes approved - {@link ProductionOrderDirectory#slipPdf} checks them against the digest
 * recorded at approval. A slip that cannot be read, or no longer matches, does not hold the order back: the message
 * goes with its links and says nothing is attached. No price is written: prices are agreed outside the system.</p>
 */
@Component
class ProductionOrderMessages {

    /** What the producer is told. */
    enum Kind {
        SENT("sent", "production_order_sent"),
        SAMPLE_APPROVED("sample-approved", "production_order_sample_approved"),
        STOPPED("stopped", "production_order_stopped");

        /** The last segment of the message's reference. */
        final String segment;
        /** The template code on each delivery attempt, and the provider tag. */
        final String template;

        Kind(String segment, String template) {
            this.segment = segment;
            this.template = template;
        }
    }

    /** The business runs in Vietnam; the producer reads dates and deadlines in its local time. */
    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter MOMENT = DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy").withZone(VIETNAM);

    private static final Logger log = LoggerFactory.getLogger(ProductionOrderMessages.class);

    private final EmailProperties properties;
    private final SignedLinks links;
    private final ProductionOrderDirectory directory;

    ProductionOrderMessages(EmailProperties properties, SignedLinks links, ProductionOrderDirectory directory) {
        this.properties = properties;
        this.links = links;
        this.directory = directory;
    }

    /**
     * @param reference the message's reference, its idempotency key at the provider: a retry is the same message
     * @param replyTo   the coordinator's address, or null
     */
    Email compose(Kind kind, ProductionOrderMail mail, String reference, String replyTo) {
        ResourceBundle t = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        List<String> text = new ArrayList<>();
        text.add(t.getString("production-order.mail.greeting").formatted(mail.producerName()));
        text.add("");
        List<Email.Attachment> attachments = kind == Kind.SENT ? slip(mail) : List.of();
        String subject = switch (kind) {
            case SENT -> {
                sent(t, mail, !attachments.isEmpty(), text);
                yield t.getString("production-order.mail.sent.subject").formatted(mail.code(),
                        DAY.format(mail.needByDate()));
            }
            case SAMPLE_APPROVED -> {
                sampleApproved(t, mail, text);
                yield t.getString("production-order.mail.sample.subject").formatted(mail.code());
            }
            case STOPPED -> {
                String outcome = "CLOSED".equals(mail.status()) ? "CLOSED" : "CANCELLED";
                text.add(t.getString("production-order.mail.stop." + outcome).formatted(mail.code()));
                if (mail.stopReason() != null) {
                    text.add(t.getString("production-order.mail.stop.reason").formatted(mail.stopReason()));
                }
                yield t.getString("production-order.mail.stop.subject." + outcome).formatted(mail.code());
            }
        };
        text.add("");
        text.add(t.getString("production-order.mail.signature"));
        return new Email(properties.from(), List.of(mail.producerEmail()), replyTo, subject, String.join("\n", text),
                null, reference, kind.template, attachments);
    }

    /** The slip as an attachment, or none when it cannot be read or no longer matches what was approved. */
    private List<Email.Attachment> slip(ProductionOrderMail mail) {
        if (mail.slip() == null) {
            return List.of();
        }
        try {
            return directory.slipPdf(mail.productionOrderId())
                    .map(pdf -> List.of(new Email.Attachment(mail.slip().name(), "application/pdf", pdf)))
                    .orElse(List.of());
        } catch (RuntimeException unreadable) {
            log.warn("Production order {}: its slip could not be read ({}); sent with links only", mail.code(),
                    unreadable.getClass().getSimpleName());
            return List.of();
        }
    }

    private void sent(ResourceBundle t, ProductionOrderMail mail, boolean slipAttached, List<String> text) {
        text.add(t.getString(slipAttached ? "production-order.mail.sent.intro" : "production-order.mail.sent.intro.links")
                .formatted(mail.code()));
        text.add("");
        text.add(t.getString("production-order.mail.warehouse").formatted(mail.warehouseName(),
                orDash(mail.warehouseAddress())));
        text.add(t.getString("production-order.mail.needBy").formatted(DAY.format(mail.needByDate())));
        text.add(t.getString(mail.sampleApprovalRequired() ? "production-order.mail.sample.required"
                : "production-order.mail.sample.notRequired"));
        if (mail.note() != null) {
            text.add(t.getString("production-order.mail.note").formatted(mail.note()));
        }
        text.add("");
        text.add(t.getString("production-order.mail.lines"));
        for (ProductionOrderMail.Line line : mail.lines()) {
            text.add(t.getString("production-order.mail.line").formatted(line.sku(), orDash(line.name()),
                    line.cartons(), line.unitsPerCarton(), line.totalUnits(),
                    line.cartonSize() == null ? t.getString("production-order.mail.unknown") : line.cartonSize()));
            if (line.packingRequirements() != null) {
                text.add(t.getString("production-order.mail.line.packing").formatted(line.packingRequirements()));
            }
            print(t, line.print(), text);
        }
        text.add("");
        files(t, mail, true, text);
        text.add("");
        text.add(t.getString("production-order.mail.sent.closing"));
    }

    private void sampleApproved(ResourceBundle t, ProductionOrderMail mail, List<String> text) {
        text.add(t.getString("production-order.mail.sample.intro").formatted(mail.code()));
        text.add(t.getString("production-order.mail.needBy").formatted(DAY.format(mail.needByDate())));
        text.add("");
        files(t, mail, false, text);
        text.add("");
        text.add(t.getString("production-order.mail.sample.closing"));
    }

    /**
     * The slip (when {@code withSlip}), each line's print file and the customer's original images, as links that work
     * until the stated time.
     */
    private void files(ResourceBundle t, ProductionOrderMail mail, boolean withSlip, List<String> text) {
        if (!links.available()) {
            text.add(t.getString("production-order.mail.links.unavailable"));
            return;
        }
        Instant until = mail.filesAvailableUntil();
        if (withSlip && mail.slip() != null) {
            text.add(t.getString("production-order.mail.slip").formatted(links.url(mail.slip().downloadPath(), until)));
        }
        for (ProductionOrderMail.Line line : mail.lines()) {
            if (line.printFile() != null) {
                text.add(t.getString("production-order.mail.printFile").formatted(line.sku(),
                        links.url(line.printFile().downloadPath(), until)));
            }
            for (ProductionOrderMail.File original : line.originals()) {
                text.add(t.getString("production-order.mail.original").formatted(line.sku(), printable(original.name()),
                        links.url(original.downloadPath(), until)));
            }
            for (ProductionOrderMail.File document : line.documents()) {
                String key = "production-order.mail.document." + document.name();
                if (t.containsKey(key)) {
                    text.add(t.getString(key).formatted(line.sku(), links.url(document.downloadPath(), until)));
                }
            }
            for (ProductionOrderMail.File source : line.sourceFiles()) {
                text.add(t.getString("production-order.mail.sourceFile").formatted(line.sku(),
                        printable(source.name()), links.url(source.downloadPath(), until)));
            }
        }
        text.add(t.getString("production-order.mail.links.until").formatted(MOMENT.format(until)));
    }

    /**
     * What a line's design is printed with (task 3.3): the method, layout and confirmed colours on one line, then the
     * inks and why it was approved over the colour limit, when there are. The inks' names and references are the
     * customer's words, made printable as a file name is.
     */
    private static void print(ResourceBundle t, ProductionOrderMail.Print print, List<String> text) {
        if (print == null) {
            return;
        }
        String layoutKey = "print.layout." + print.layout();
        String layout = t.containsKey(layoutKey) ? t.getString(layoutKey) : String.valueOf(print.layout());
        text.add(t.getString("production-order.mail.line.print").formatted(print.methodName(), layout,
                print.colourCount(), print.plateCount()));
        if (!print.inks().isEmpty()) {
            text.add(t.getString("production-order.mail.line.inks").formatted(String.join("; ",
                    print.inks().stream().map(ProductionOrderMessages::printable).toList())));
        }
        if (print.overLimitReason() != null) {
            text.add(t.getString("production-order.mail.line.overLimit").formatted(print.overLimitReason()));
        }
    }

    /**
     * A file name the customer chose, fit for one line of the producer's e-mail: line breaks and other control or
     * separator characters become spaces and it is cut at {@value #NAME_LIMIT} characters. Every other value in the
     * mail comes from staff; this one does not, and a name carrying line breaks could append text - a "corrected" link -
     * that the producer would read as the company's own.
     */
    static String printable(String name) {
        if (name == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(name.length(), NAME_LIMIT));
        name.codePoints().forEach(c -> {
            int type = Character.getType(c);
            boolean breaks = Character.isISOControl(c) || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR || type == Character.FORMAT;
            out.appendCodePoint(breaks ? ' ' : c);
        });
        String single = out.toString().replaceAll(" {2,}", " ").strip();
        return single.length() <= NAME_LIMIT ? single : single.substring(0, NAME_LIMIT) + "…";
    }

    private static final int NAME_LIMIT = 120;

    private static String orDash(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }
}
