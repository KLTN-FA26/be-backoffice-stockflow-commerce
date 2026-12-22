package com.stockflow.notification.internal.service;

import com.stockflow.contracts.QuoteExpiringSoon;
import com.stockflow.contracts.QuoteStatusChanged;
import com.stockflow.contracts.SalesContractStatusChanged;
import com.stockflow.notification.internal.service.EmailContent.Fact;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Decides which customer e-mail a sales document sent to the customer calls for, and words it (flow audit 2026-12-03,
 * round 3, G1): a quote sent for an answer, a supplementary quote sent for an answer, a sales contract sent for
 * signing. Until then the customer learnt of them only from the chat card, which they see only while they look at the
 * chat. Nothing else a quote or a contract does calls for a message here: the other moves are the customer's own, or
 * end what they were asked to answer.
 *
 * <p>Facts the event carries - the document's number, the quote's revision, the order's number - and the link to the
 * storefront page that answers it ({@code stockflow.notification.storefront-url} + {@link #quotePage} /
 * {@link #orderPage}): the quote's own page for a quote or a supplement, the order's page for its contract (the
 * storefront shows and signs the contract on its order). Without that origin the message says where to look instead.
 * Never the prices: the page shows them under the customer's own sign-in.</p>
 *
 * <p>Each message is named for good ({@link CustomerMessage#reference()}): the document and the moment it was sent, so a
 * redelivered event sends nothing twice and a revision sent again - or a contract sent again after the customer asked
 * for changes - is news again.</p>
 */
@Component
class SalesDocumentEmailComposer {

    static final String QUOTE_SENT = "document.quote-sent";
    static final String SUPPLEMENT_SENT = "document.supplement-sent";
    static final String CONTRACT_SENT = "document.contract-sent";
    /** Quote follow-up A1: the reminder before a quote's validity ends. */
    static final String QUOTE_EXPIRING = "document.quote-expiring";

    /**
     * A supplementary quote's number: its base quote's number and {@code -BSn}, n from 1 to 99 ({@code Quote.Supplement},
     * {@code ck_quote_supplement_shape}). The event names no kind; the number is the order module's statement of it.
     */
    private static final Pattern SUPPLEMENT_NUMBER = Pattern.compile(".*-BS[1-9][0-9]?$");

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy")
            .withZone(CustomerEmailComposer.BUSINESS_ZONE);

    private final CustomerEmailComposer wording;
    private final String storefront;

    SalesDocumentEmailComposer(CustomerEmailComposer wording,
                               @Value("${stockflow.notification.storefront-url:}") String storefront) {
        this.wording = wording;
        String origin = storefront == null ? "" : storefront.strip();
        this.storefront = origin.endsWith("/") ? origin.substring(0, origin.length() - 1) : origin;
    }

    /** The storefront page of a quote, a supplementary one included (the route {@code /account/quotes/{id}}). */
    static String quotePage(UUID quoteId) {
        return "/account/quotes/" + quoteId;
    }

    /** The storefront page of an order, where its contract is read and signed (the route {@code /account/orders/{id}}). */
    static String orderPage(UUID orderId) {
        return "/account/orders/" + orderId;
    }

    /** Whether the quote this number names is a supplementary one. */
    static boolean supplement(String quoteNumber) {
        return quoteNumber != null && SUPPLEMENT_NUMBER.matcher(quoteNumber).matches();
    }

    /** Whether a quote's move is the one the customer is told of: sent to them for an answer. */
    static boolean sent(QuoteStatusChanged event) {
        return "SENT".equals(event.toStatus()) && event.customerId() != null;
    }

    /** Whether a contract's move is the one the customer is told of: sent to them for signing. */
    static boolean sent(SalesContractStatusChanged event) {
        return "SENT".equals(event.status()) && event.customerId() != null;
    }

    /** A quote or a supplementary quote sent for the customer's answer; nothing for any other move. */
    Optional<CustomerMessage> quoteSent(QuoteStatusChanged event) {
        if (!sent(event)) {
            return Optional.empty();
        }
        String code = supplement(event.quoteNumber()) ? SUPPLEMENT_SENT : QUOTE_SENT;
        return Optional.of(new CustomerMessage(code, event.quoteId() + "@" + millis(event.occurredAt()),
                event.customerId(), null, addressee -> {
                    ResourceBundle m = wording.bundle();
                    List<Fact> facts = new ArrayList<>();
                    facts.add(new Fact(m.getString("email.document.fact.quote"), event.quoteNumber()));
                    facts.add(new Fact(m.getString("email.document.fact.revision"),
                            Integer.toString(event.revision())));
                    sentAt(m, facts, event.occurredAt());
                    return content(m, code, addressee, event.quoteNumber(), facts, quotePage(event.quoteId()));
                }));
    }

    /** A sales contract sent for the customer's signature; nothing for any other move. */
    Optional<CustomerMessage> contractSent(SalesContractStatusChanged event) {
        if (!sent(event)) {
            return Optional.empty();
        }
        return Optional.of(new CustomerMessage(CONTRACT_SENT, event.contractId() + "@" + millis(event.occurredAt()),
                event.customerId(), null, addressee -> {
                    ResourceBundle m = wording.bundle();
                    List<Fact> facts = new ArrayList<>();
                    facts.add(new Fact(m.getString("email.document.fact.contract"), event.contractNumber()));
                    facts.add(new Fact(m.getString("email.document.fact.order"), event.orderNumber()));
                    sentAt(m, facts, event.occurredAt());
                    return content(m, CONTRACT_SENT, addressee, event.contractNumber(), facts,
                            orderPage(event.orderId()));
                }));
    }

    /**
     * Quote follow-up A1: the quote the customer was sent expires soon and still waits for their answer. Under the
     * document switch, like the sending it follows up; named for good by the revision, the one reminder of it.
     */
    CustomerMessage quoteExpiring(QuoteExpiringSoon event) {
        return new CustomerMessage(QUOTE_EXPIRING, event.quoteId() + "@expiring-r" + event.revision(),
                event.customerId(), null, addressee -> {
                    ResourceBundle m = wording.bundle();
                    List<Fact> facts = new ArrayList<>();
                    facts.add(new Fact(m.getString("email.document.fact.quote"), event.quoteNumber()));
                    facts.add(new Fact(m.getString("email.document.fact.validUntil"),
                            WHEN.format(event.validUntil())));
                    return content(m, QUOTE_EXPIRING, addressee, event.quoteNumber(), facts,
                            quotePage(event.quoteId()));
                });
    }

    /** When a quote stops being valid, as the customer reads it: {@code HH:mm dd/MM/yyyy}, Vietnam time. */
    static String validUntil(Instant at) {
        return WHEN.format(at);
    }

    private EmailContent content(ResourceBundle m, String code, String addressee, String number, List<Fact> facts,
                                 String page) {
        List<String> outro = new ArrayList<>();
        if (storefront.isEmpty()) {
            outro.add(m.getString("email." + code + ".where"));
        } else {
            facts.add(new Fact(m.getString("email.document.fact.link"), storefront + page));
        }
        return wording.content(m, code, addressee, number, facts, null, outro);
    }

    private static void sentAt(ResourceBundle m, List<Fact> facts, Instant at) {
        if (at != null) {
            facts.add(new Fact(m.getString("email.document.fact.sent"), WHEN.format(at)));
        }
    }

    static long millis(Instant at) {
        return at == null ? 0 : at.toEpochMilli();
    }
}
