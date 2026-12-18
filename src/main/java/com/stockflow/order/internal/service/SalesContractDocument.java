package com.stockflow.order.internal.service;

import com.stockflow.common.document.BusinessDocument;
import com.stockflow.common.document.BusinessDocument.Align;
import com.stockflow.common.document.BusinessDocument.Block;
import com.stockflow.common.document.BusinessDocument.Cell;
import com.stockflow.common.document.BusinessDocument.Column;
import com.stockflow.common.document.BusinessDocument.Heading;
import com.stockflow.common.document.BusinessDocument.Layout;
import com.stockflow.common.document.BusinessDocument.NationalHeader;
import com.stockflow.common.document.BusinessDocument.Paragraph;
import com.stockflow.common.document.BusinessDocument.Run;
import com.stockflow.common.document.BusinessDocument.Signatures;
import com.stockflow.common.document.BusinessDocument.Signer;
import com.stockflow.common.document.BusinessDocument.Summary;
import com.stockflow.common.document.BusinessDocument.Table;
import com.stockflow.common.document.BusinessDocument.Title;
import com.stockflow.common.document.DocumentFonts;
import com.stockflow.common.document.DocumentParts;
import com.stockflow.common.document.DocumentFormats;
import com.stockflow.common.document.Letterhead;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderAddressSnapshot;
import com.stockflow.order.internal.domain.OrderFee;
import com.stockflow.order.internal.domain.OrderLine;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.StringJoiner;

/**
 * Draws a sales contract as a PDF (4B-4, kltn-docs 14 §4.3 steps 11-13), in the form a Vietnamese contract for the
 * sale of goods takes: Quốc hiệu and Tiêu ngữ, the title and number, the legal bases, the two parties, then numbered
 * clauses and the two signature blocks.
 *
 * <p>The clauses cover what Bộ luật Dân sự 2015 Điều 398 lists as a contract's content - the goods, quantity and
 * quality, price and payment, time and place of performance, the parties' rights and duties, liability for breach,
 * dispute resolution - plus what a contract for goods printed to the buyer's design needs and a general one lacks:
 * the approved print sample as the standard of quality, the tolerance of a printed run's quantity, who answers for
 * the design's content, and the warranty of the print. The penalty clause prints the configured rate, which
 * {@link ContractProperties} keeps within the 8% of Luật Thương mại 2005 Điều 301 - or this contract's own when it
 * agrees another (never above 8, {@code ck_sales_contract_penalty_percent}), as the tolerance and the warranty.</p>
 *
 * <p>What the parties agreed beyond the standard terms is printed as a clause of its own, "Thỏa thuận khác", before the
 * validity clause (which stays last, as a Vietnamese contract's does), and only when there is some; a signature block
 * names the signer the contract records - and the authorization they sign under - instead of the legal representative
 * when it records one. The validity clause carries the parties' agreement to contract and sign electronically on the
 * customer portal (Luật Giao dịch điện tử 2023 Điều 35, 36).</p>
 *
 * <p>Deliveries and payments by instalment are tables inside their clauses, read from the contract's schedule and
 * plan. A clause whose fact is absent is left out and the ones after it are renumbered, so the paper never prints a
 * blank or skips a number.</p>
 *
 * <p>What the paper says is what the system does (WF-02 decision 8, 2026-11-25): the complaint period printed is the
 * one returns and completion apply, the configured default when the contract has none of its own; the cancellation
 * point prints the refund the order's cancellation pays (kltn-docs 17 BR-11); the credit condition prints only when
 * the plan has a payment after delivery, the one part a refused credit limit cancels a signed contract over.</p>
 *
 * <p>Every word is the Vietnamese bundle's - the contract is a Vietnamese document - and the layout is the kit's
 * ({@link BusinessDocument}), in black alone: a contract carries no brand colour. What it shows comes from the
 * contract and its order; nothing is looked up here.</p>
 */
@Component
class SalesContractDocument {

    /** The index of the seller's signature block, from the left, as the stamps of a signed copy name it. */
    static final int SELLER_BLOCK = 0;
    /** The index of the buyer's signature block. */
    static final int BUYER_BLOCK = 1;

    /**
     * @param contract the contract's view; its parties are the ones written down when it was drawn up
     * @param order    its order: lines, fees, delivery address
     * @param dated    the day the document is dated
     * @param head     our letterhead, for the seller's phone, e-mail and the account the buyer pays into
     * @param names    each SKU's product name, by SKU code; a SKU without one is shown by its code
     * @param issued   whether this is the copy that goes to the customer. The copy kept when a contract is sent is
     *                 drawn while the contract is still a draft - it becomes SENT only once the file is stored - so
     *                 the status alone would stamp "draft" across the very paper the customer signs
     * @param failedDeliveryReplyDays the days the failed-delivery point gives the customer to answer, as the contract
     *                 keeps them (WF-05 redelivery spec R4); null prints no such point - a contract sent before it
     *                 existed is previewed as it was signed
     */
    record Facts(SalesContracts.ContractView contract, Order order, LocalDate dated, Letterhead head,
                 Map<String, String> names, boolean issued, Integer failedDeliveryReplyDays,
                 List<com.stockflow.order.internal.domain.OrderAmendments.Amendment> amendments) {

        /**
         * @param amendments the supplementary quotes applied to the order (flow audit 2026-12-03 §6.4), each a legal
         *                   basis of the revision it reopened: the customer signs an order a quote of its own changed
         */
        Facts {
            amendments = amendments == null ? List.of() : List.copyOf(amendments);
        }

        /** Without supplementary quotes. */
        Facts(SalesContracts.ContractView contract, Order order, LocalDate dated, Letterhead head,
              Map<String, String> names, boolean issued, Integer failedDeliveryReplyDays) {
            this(contract, order, dated, head, names, issued, failedDeliveryReplyDays, List.of());
        }

        /** Without the failed-delivery point. */
        Facts(SalesContracts.ContractView contract, Order order, LocalDate dated, Letterhead head,
              Map<String, String> names, boolean issued) {
            this(contract, order, dated, head, names, issued, null);
        }
    }

    private final DocumentFonts fonts;
    private final ContractProperties terms;
    private final int defaultReturnWindowDays;

    /**
     * @param defaultReturnWindowDays the complaint period of a contract that has none of its own, the same
     *                                {@code stockflow.order.return-window-days} returns and completion apply
     */
    SalesContractDocument(DocumentFonts fonts, ContractProperties terms,
                          @Value("${stockflow.order.return-window-days:7}") int defaultReturnWindowDays) {
        if (defaultReturnWindowDays < 1) {
            throw new IllegalArgumentException("stockflow.order.return-window-days must be at least 1");
        }
        this.fonts = fonts;
        this.terms = terms;
        this.defaultReturnWindowDays = defaultReturnWindowDays;
    }

    byte[] render(Facts facts) {
        ResourceBundle t = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        SalesContracts.ContractView c = facts.contract();
        List<Block> blocks = new ArrayList<>();

        blocks.add(new NationalHeader(t.getString("document.nation"), t.getString("document.motto"), null, null,
                null));
        blocks.add(new Title(t.getString("contract.pdf.title"),
                t.getString("document.number") + " " + c.contractNumber(), null));
        List<String> bases = new ArrayList<>(List.of(t.getString("contract.pdf.basis.civil"),
                t.getString("contract.pdf.basis.trade"), t.getString("contract.pdf.basis.order").formatted(c.orderNumber())));
        // Flow audit 2026-12-03 §6.4: the order was changed by a quote the customer accepted after it - a basis too.
        facts.amendments().forEach(amendment -> bases.add(t.getString("contract.pdf.basis.amendment").formatted(
                amendment.quoteNumber(), amendment.contractRevision() == null ? 1 : amendment.contractRevision())));
        bases.add(t.getString("contract.pdf.basis.need"));
        for (String basis : bases) {
            blocks.add(Paragraph.italic(basis).firstIndent(28).after(1));
        }
        String date = DocumentFormats.longDate(facts.dated());
        blocks.add(Paragraph.of(SalesDocumentLines.filled(facts.head().city())
                ? t.getString("contract.pdf.todayAt").formatted(date, facts.head().city())
                : t.getString("contract.pdf.today").formatted(date)).firstIndent(28).after(6));
        SalesDocumentLines.party(blocks, t, "contract.pdf.seller", c.seller(), facts.head());
        SalesDocumentLines.party(blocks, t, "contract.pdf.buyer", c.buyer(), null);
        blocks.add(Paragraph.of(t.getString("contract.pdf.agreed")).firstIndent(28));

        Clauses clauses = new Clauses(blocks, t);
        goods(clauses, facts);
        quality(clauses, c);
        clauses.title("packing");
        clauses.point("packing.cartons");
        clauses.point("packing.labels");
        delivery(clauses, facts);
        payment(clauses, facts);
        clauses.title("invoice");
        clauses.point("invoice.each");
        clauses.point("invoice.details");
        claims(clauses, c);
        clauses.title("duties");
        clauses.point("duties.seller");
        clauses.point("duties.buyer");
        clauses.title("breach");
        int penalty = c.penaltyPercent() != null ? c.penaltyPercent() : terms.penaltyPercent();
        if (penalty > 0) {
            clauses.point("breach.penalty", penalty);
        }
        clauses.point("breach.damages");
        clauses.point("breach.interest");
        clauses.title("forceMajeure");
        clauses.point("forceMajeure.events");
        clauses.point("forceMajeure.notice");
        clauses.title("disputes");
        clauses.point("disputes.talks");
        clauses.point("disputes.court");
        if (SalesDocumentLines.filled(c.specialTerms())) {
            clauses.title("other");
            // One numbered point for each paragraph Sales wrote: the text is theirs, the numbering the paper's.
            for (String paragraph : c.specialTerms().strip().split("\\R+")) {
                if (!paragraph.isBlank()) {
                    clauses.point("other.text", paragraph.strip());
                }
            }
        }
        clauses.title("validity");
        clauses.point("validity.from");
        clauses.point("validity.changes");
        clauses.point("validity.liquidation");
        clauses.point("validity.copies");
        clauses.point("validity.electronic");

        // Marked (invisibly) so the copy of a signed contract can carry each party's stamp in its room
        // (ContractStamps): the seller's block is SELLER_BLOCK, the buyer's BUYER_BLOCK. A stamp takes away the plain
        // "(Ký, ghi rõ họ tên, đóng dấu)"; a caption naming the seller signer's authorization stays.
        blocks.add(new Signatures(null, List.of(sellerBlock(t, c), buyerBlock(t, c)))
                .markedForStamps(t.getString("document.sign.sealed")));

        Layout layout = Layout.official(t.getString("document.number") + " " + c.contractNumber(), null,
                t.getString("document.page"), watermark(t, facts));
        return BusinessDocument.draw(fonts, layout, t.getString("contract.pdf.title") + " " + c.contractNumber(),
                blocks);
    }

    /**
     * The seller's block: the signer the contract names - their title, and the authorization they sign under when they
     * are not the legal representative - else the legal representative.
     */
    private static Signer sellerBlock(ResourceBundle t, SalesContracts.ContractView c) {
        SalesContracts.SellerSigner signer = c.sellerSigner();
        String title = t.getString("contract.pdf.sign.seller");
        if (signer == null || signer.name() == null) {
            return new Signer(title, SalesDocumentLines.position(c.seller()), t.getString("document.sign.sealed"),
                    c.seller().representative());
        }
        String caption = SalesDocumentLines.filled(signer.authorizationRef())
                ? t.getString("contract.pdf.sign.authorized").formatted(signer.authorizationRef())
                : t.getString("document.sign.sealed");
        return new Signer(title, DocumentParts.position(signer.title()), caption, signer.name());
    }

    /** The buyer's block: the signer the contract names, else the legal representative. */
    private static Signer buyerBlock(ResourceBundle t, SalesContracts.ContractView c) {
        SalesContracts.BuyerSigner signer = c.buyerSigner();
        String title = t.getString("contract.pdf.sign.buyer");
        if (signer == null || signer.name() == null) {
            return new Signer(title, SalesDocumentLines.position(c.buyer()), t.getString("document.sign.sealed"),
                    c.buyer().representative());
        }
        return new Signer(title, DocumentParts.position(signer.title()), t.getString("document.sign.sealed"),
                signer.name());
    }

    /** A draft being previewed and a cancelled contract say so across every page; the copy sent does not. */
    private static String watermark(ResourceBundle t, Facts facts) {
        String status = facts.contract().status();
        if ("CANCELLED".equals(status)) {
            return t.getString("contract.pdf.status.CANCELLED");
        }
        return "DRAFT".equals(status) && !facts.issued() ? t.getString("contract.pdf.status.DRAFT") : null;
    }

    /** Clause 1: the goods and fee lines in a table, the contract's value under it and in words. */
    private void goods(Clauses clauses, Facts facts) {
        ResourceBundle t = clauses.t;
        SalesContracts.ContractView c = facts.contract();
        clauses.title("goods");
        clauses.point("goods.table");
        List<List<Cell>> rows = new ArrayList<>();
        int no = 0;
        String piece = t.getString("document.unit.piece");
        for (OrderLine line : facts.order().lines()) {
            List<String> details = new ArrayList<>();
            BigDecimal rate = line.taxRate() == null ? BigDecimal.ZERO : line.taxRate();
            if (line.cartons() != null && line.unitsPerCarton() != null && line.unitsPerCarton() > 0) {
                // F4 (owner decision 2026-12-03): priced by the carton, the price of a piece beside it ("≈ đ/cái").
                details.add(t.getString("document.goods.packing").formatted(DocumentFormats.number(line.cartons()),
                        DocumentFormats.number(line.unitsPerCarton())));
                details.add(t.getString("document.goods.perPiece").formatted(
                        DocumentFormats.money(line.unitPrice().amount())));
                rows.add(SalesDocumentLines.goodsRow(++no, line.sku().code(), facts.names().get(line.sku().code()),
                        details, t.getString("document.unit.carton"), DocumentFormats.number(line.cartons()),
                        line.unitPrice().amount().multiply(BigDecimal.valueOf(line.unitsPerCarton())),
                        line.lineTotal().amount(), rate));
                continue;
            }
            rows.add(SalesDocumentLines.goodsRow(++no, line.sku().code(), facts.names().get(line.sku().code()),
                    details, piece, DocumentFormats.number(line.quantity()), line.unitPrice().amount(),
                    line.lineTotal().amount(), rate));
        }
        for (OrderFee fee : facts.order().fees()) {
            String kind = t.getString("contract.pdf.fee." + fee.kind().name());
            // Pricing plan section 4: a carton surcharge is printed with the reason its line keeps.
            if (fee.kind() == com.stockflow.order.api.FeeKind.CARTON_SURCHARGE && fee.sku() != null) {
                List<com.stockflow.order.internal.domain.OrderLine> surcharged = facts.order().lines().stream()
                        .filter(line -> line.sku().code().equals(fee.sku().code()) && line.cartonSurcharge() != null
                                && line.cartons() != null).toList();
                String reason = surcharged.isEmpty() ? null : surcharged.getFirst().cartonSurcharge().reason();
                if (reason != null) {
                    kind = kind + ": " + reason;
                }
                // Pricing round 2 item 12: "x đ/thùng × n thùng", in cartons, when every line of the SKU has the same
                // surcharge per carton (the usual case); else the fee whole, as before.
                BigDecimal perCarton = surcharged.isEmpty() ? null : surcharged.getFirst().cartonSurcharge().perCarton();
                if (perCarton != null && surcharged.stream()
                        .allMatch(line -> line.cartonSurcharge().perCarton().compareTo(perCarton) == 0)) {
                    int cartons = surcharged.stream().mapToInt(com.stockflow.order.internal.domain.OrderLine::cartons)
                            .sum();
                    rows.add(SalesDocumentLines.goodsRow(++no, fee.sku().code(), kind,
                            List.of(t.getString("document.fee.perCarton").formatted(DocumentFormats.money(perCarton),
                                    DocumentFormats.number(cartons))),
                            t.getString("document.unit.carton"), DocumentFormats.number(cartons), perCarton,
                            fee.amount().amount(), fee.taxRate() == null ? BigDecimal.ZERO : fee.taxRate()));
                    continue;
                }
            }
            rows.add(SalesDocumentLines.goodsRow(++no, fee.sku() == null ? null : fee.sku().code(), kind, List.of(),
                    t.getString("document.unit.fee"), "1", fee.amount().amount(), fee.amount().amount(),
                    fee.taxRate() == null ? BigDecimal.ZERO : fee.taxRate()));
        }
        List<Summary> summaries = List.of(
                new Summary(t.getString("contract.pdf.net"), DocumentFormats.money(c.totals().netAmount()), false),
                new Summary(t.getString("document.total.tax"), DocumentFormats.money(c.totals().taxAmount()), false),
                new Summary(t.getString("contract.pdf.total"), DocumentFormats.money(c.totals().totalAmount()),
                        true));
        clauses.blocks.add(new Table(SalesDocumentLines.goodsColumns(t), rows, summaries,
                SalesDocumentLines.AMOUNT_COLUMN));
        SalesDocumentLines.inWords(clauses.blocks, t, "contract.pdf.inWords", c.totals().totalAmount());
        clauses.point("goods.price");
    }

    /** Clause 2: the approved sample as the standard, the free sample rounds, the tolerance, colour, the design. */
    private void quality(Clauses clauses, SalesContracts.ContractView c) {
        clauses.title("quality");
        clauses.point("quality.sample");
        clauses.point("quality.rounds", c.freeSampleRounds());
        int tolerance = c.quantityTolerancePercent() != null ? c.quantityTolerancePercent()
                : terms.quantityTolerancePercent();
        // P7b (impl-giao-p7-nguong-dung-sai): on a contract of the shortfall rule the tolerance is the small-shortfall
        // threshold, printed with the delivery (delivery.shortfall) - no longer a quantity paid "as delivered".
        if (tolerance > 0 && !shortfallRule(c)) {
            clauses.point("quality.tolerance", tolerance);
        }
        clauses.point("quality.colour");
        clauses.point("quality.design");
    }

    /**
     * Clause 4: where the goods go, the delivery schedule as a table, the handover record of each delivery, what the
     * shipping fee covers and how a change or a late collection is agreed.
     */
    private void delivery(Clauses clauses, Facts facts) {
        ResourceBundle t = clauses.t;
        SalesContracts.ContractView c = facts.contract();
        clauses.title("delivery");
        OrderAddressSnapshot address = facts.order().shippingAddress();
        if (address != null) {
            clauses.point("delivery.place", address(address), nonNull(address.recipientName()),
                    nonNull(address.phone()));
        }
        if (!c.deliverySchedule().isEmpty()) {
            clauses.point("delivery.schedule", c.deliverySchedule().size());
            List<List<Cell>> rows = new ArrayList<>();
            for (SalesContracts.BatchView batch : c.deliverySchedule()) {
                String window = batch.windowStart() == null ? t.getString("contract.pdf.windowPending")
                        // Plan 2 of 2026-12-04, section B: a batch agreed as one day is "deliver by" that day.
                        : batch.windowStart().equals(batch.windowEnd()) ? t.getString("contract.pdf.windowBy")
                        .formatted(DocumentFormats.date(batch.windowStart()))
                        : t.getString("contract.pdf.window").formatted(DocumentFormats.date(batch.windowStart()),
                        DocumentFormats.date(batch.windowEnd()));
                List<String> goods = new ArrayList<>();
                for (SalesContracts.BatchLineView line : batch.lines()) {
                    goods.add(t.getString("contract.pdf.batchLine").formatted(line.sku(),
                            DocumentFormats.number(line.cartons()), DocumentFormats.number(line.units())));
                }
                rows.add(List.of(Cell.of(String.valueOf(batch.seq())), Cell.of(window),
                        Cell.of(goods.isEmpty() ? "" : goods.getFirst())
                                .details(goods.size() > 1 ? goods.subList(1, goods.size()) : List.of()),
                        Cell.of(DocumentFormats.money(batch.value()))));
            }
            clauses.blocks.add(new Table(List.of(
                    new Column(t.getString("contract.pdf.batch.no"), 36, Align.CENTRE),
                    new Column(t.getString("contract.pdf.batch.window"), 110, Align.CENTRE),
                    new Column(t.getString("contract.pdf.batch.goods"), 210, Align.LEFT),
                    new Column(t.getString("contract.pdf.batch.value"), 110, Align.RIGHT)), rows));
        }
        clauses.point("delivery.record");
        clauses.point("delivery.check");
        // P7b (14 BR-28, BR-50; 17 §4.16): the tolerance is used only to reduce a small shortfall at delivery, and above
        // it the direction is chosen within the contract's days - the customer's word, which Sales record and carry out
        // (GT-43, 14/12/2026; the printed wording is unchanged). Printed on every contract of the rule - a tolerance of 0
        // too; a contract of before the rule never shows it (GT-27).
        if (shortfallRule(c)) {
            int threshold = c.quantityTolerancePercent() != null ? c.quantityTolerancePercent()
                    : terms.quantityTolerancePercent();
            clauses.point("delivery.shortfall", threshold, c.shortfallTerms().shortfallChoiceDays());
        }
        clauses.point("delivery.risk");
        // CT1 (QUYET-DINH C1, C2): what the shipping fee covers, and that a change of place, schedule or batches costing
        // more, or goods kept past their window, are agreed in an appendix. The three are printed on every contract
        // (kltn-docs 14 §4.3 step 13, BR-36: "luôn in"), the freight point too when the order has no shipping fee line
        // (BE-2 review, business m1): the business analysis wins over the wave-2 API contract, which had made it
        // conditional. Template text: it does not make a contract non-standard (ContractAgreement.deviates is not
        // touched).
        // Quote rework 18/12 (D8): an order drawn from a pricing request has no shipping fee line - its unit prices carry
        // the freight, which the clause says; an order of before keeps the clause it was printed with.
        clauses.point(facts.order().pricingRequestId() != null ? "delivery.freightIncluded" : "delivery.freight");
        clauses.point("delivery.changes");
        clauses.point("delivery.storage");
        // Redelivery spec R4: what a delivery the customer made fail costs and how long they have to answer. Printed
        // only with the contract's own days: a contract sent without it is never shown it, not even in a preview.
        if (facts.failedDeliveryReplyDays() != null) {
            // P7b (14 BR-50): a contract that took the fee clause out prints the answer period without the redelivery
            // cost borne by the customer.
            boolean feeClause = c.shortfallTerms() == null || c.shortfallTerms().failedDeliveryFeeClause() == null
                    || c.shortfallTerms().failedDeliveryFeeClause();
            clauses.point(feeClause ? "delivery.failed" : "delivery.failedNoFee", facts.failedDeliveryReplyDays());
        }
    }

    /** P7b (GT-27): whether the contract is of the shortfall rule - its terms written down. */
    private static boolean shortfallRule(SalesContracts.ContractView c) {
        return c.shortfallTerms() != null && c.shortfallTerms().shortfallChoiceDays() != null;
    }

    /**
     * Clause 5: the instalments as a table, the account they are paid into, the currency, what a cancellation refunds,
     * and - when part of the price is paid after delivery - the credit condition that part stands on.
     */
    private void payment(Clauses clauses, Facts facts) {
        ResourceBundle t = clauses.t;
        SalesContracts.ContractView c = facts.contract();
        Letterhead head = facts.head();
        clauses.title("payment");
        if (!c.paymentPlan().isEmpty()) {
            clauses.point("payment.plan", c.paymentPlan().size());
            List<List<Cell>> rows = new ArrayList<>();
            for (SalesContracts.InstallmentView installment : c.paymentPlan()) {
                String when = t.getString("contract.pdf.milestone." + installment.milestone())
                        .formatted(installment.dueDays() == null ? 0 : installment.dueDays());
                if (installment.deliveryBatchSeq() != null) {
                    when = when + " " + t.getString("contract.pdf.milestone.batch").formatted(
                            installment.deliveryBatchSeq());
                }
                rows.add(List.of(Cell.of(String.valueOf(installment.seq())), Cell.of(installment.name()),
                        Cell.of(when), Cell.of(installment.percent() == null ? ""
                                : DocumentFormats.rate(installment.percent())),
                        Cell.of(DocumentFormats.money(installment.amount()))));
            }
            clauses.blocks.add(new Table(List.of(
                    new Column(t.getString("contract.pdf.installment.no"), 36, Align.CENTRE),
                    new Column(t.getString("contract.pdf.installment.name"), 140, Align.LEFT),
                    new Column(t.getString("contract.pdf.installment.when"), 160, Align.LEFT),
                    new Column(t.getString("contract.pdf.installment.percent"), 44, Align.CENTRE),
                    new Column(t.getString("contract.pdf.installment.amount"), 86, Align.RIGHT)), rows,
                    List.of(new Summary(t.getString("contract.pdf.installment.total"),
                            DocumentFormats.money(c.totals().totalAmount()), true)), 4));
        }
        if (SalesDocumentLines.filled(head.bankAccountNumber()) && SalesDocumentLines.filled(head.bankName())) {
            clauses.point("payment.account", head.bankAccountNumber(), SalesDocumentLines.bank(head),
                    c.seller().name());
        } else {
            clauses.point("payment.transfer");
        }
        clauses.point("payment.currency");
        // Decision 1: money paid before the goods is a prepayment, refunded in full until the run is printed.
        clauses.point("payment.cancel");
        if (c.paymentPlan().stream().anyMatch(i -> "AFTER_DELIVERY".equals(i.milestone()))) {
            // Decision 7 (Bộ luật Dân sự Điều 120): a refused credit limit cancels a signed contract only because the
            // contract says it does.
            clauses.point("payment.credit");
        }
    }

    /**
     * Clause 7: the complaint period - the contract's own, else the configured one returns apply to it - what happens
     * to faulty goods, the warranty.
     */
    private void claims(Clauses clauses, SalesContracts.ContractView c) {
        clauses.title("claims");
        // Luật Thương mại Điều 318: the period to complain about a delivery is the parties' to agree, so the contract
        // prints the number of days the system will hold it to.
        clauses.point("claims.window", c.returnWindowDays() != null ? c.returnWindowDays() : defaultReturnWindowDays);
        clauses.point("claims.faulty");
        int warranty = c.warrantyMonths() != null ? c.warrantyMonths() : terms.warrantyMonths();
        if (warranty > 0) {
            clauses.point("claims.warranty", warranty);
        }
    }

    /**
     * Numbers the clauses and their points as they are written: "ĐIỀU 3", "3.1.", "3.2." - so a point left out for a
     * fact the contract lacks leaves no gap. The texts refer to one clause by its number only - the first, the goods,
     * which no contract lacks - so no reference can come to point at the wrong clause.
     */
    private static final class Clauses {

        private final List<Block> blocks;
        private final ResourceBundle t;
        private int clause;
        private int point;

        Clauses(List<Block> blocks, ResourceBundle t) {
            this.blocks = blocks;
            this.t = t;
        }

        void title(String key) {
            clause++;
            point = 0;
            blocks.add(new Heading(t.getString("contract.pdf.clause").formatted(clause,
                    t.getString("contract.pdf.clause." + key))));
        }

        void point(String key, Object... args) {
            point++;
            blocks.add(Paragraph.numbered(clause + "." + point + ".",
                    Run.of(t.getString("contract.pdf.clause." + key).formatted(args))).after(3));
        }
    }

    static String address(OrderAddressSnapshot a) {
        StringJoiner joined = new StringJoiner(", ");
        for (String part : new String[] {a.line1(), a.line2(), a.wardName(), a.provinceName()}) {
            if (part != null && !part.isBlank()) {
                joined.add(part);
            }
        }
        return joined.toString();
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }
}
