package com.stockflow.order.internal.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * One round of a production order's print sample (4A-4, kltn-docs 17 §4.3 step 9): the photos and videos the
 * coordinator uploaded of what the producer printed, each of one SKU of the round, the day a physical sample was sent
 * to the customer if one was, and the customer's answer <b>per SKU</b> (owner decision 2026-12-03, D137) - approved, or
 * printed again with a note (13 BR-13). The round closes when every SKU in it is answered; its own {@link #result} is
 * then derived - APPROVED when every SKU is, else REPRINT_REQUESTED - so the reports and the earlier consumers read it
 * as before. Round 2 on shows only the SKUs sent back and carries why they were printed again ({@link ReprintReason}).
 * Its rules across rounds - which may be opened, which answered - are {@link SampleRounds}'.
 *
 * <p>A photo with no SKU ({@link Media#productionOrderLineId} null) is a legacy one, uploaded before the decision: it
 * shows the whole round, and counts as showing every SKU of it.</p>
 *
 * <p>The database holds the same rules ({@code ordering.check_production_order_sample_round},
 * {@code check_production_order_sample_round_line}, the CHECKs of both tables).</p>
 */
public final class SampleRound {

    /** The customer's answer. */
    public enum Result {
        APPROVED,
        REPRINT_REQUESTED
    }

    /**
     * A photo or video of the round, in the object store.
     *
     * @param productionOrderLineId the SKU (production-order line) it shows; null only on a legacy photo of the round
     */
    public record Media(UUID id, UUID productionOrderLineId, String storageKey, String fileName, String contentType,
                        long sizeBytes, UUID uploadedBy, Instant uploadedAt) {

        public Media {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(storageKey, "storageKey");
            Objects.requireNonNull(contentType, "contentType");
        }

        public boolean video() {
            return contentType.startsWith("video/");
        }

        /** Whether it shows {@code lineId}: a photo of that SKU, or a legacy photo of the whole round. */
        public boolean shows(UUID lineId) {
            return productionOrderLineId == null || productionOrderLineId.equals(lineId);
        }
    }

    /**
     * One SKU the round shows - a line of the production order - and the customer's answer to it, given once.
     *
     * @param customerNote what to change, with a reprint request only
     */
    public record Line(UUID productionOrderLineId, String sku, Result result, String customerNote, UUID answeredBy,
                       Instant answeredAt) {

        public Line {
            Objects.requireNonNull(productionOrderLineId, "productionOrderLineId");
            Objects.requireNonNull(sku, "sku");
            if ((result == null) != (answeredAt == null) || (result == null) != (answeredBy == null)) {
                throw new IllegalArgumentException("An answer says who gave it and when");
            }
            if ((result == Result.REPRINT_REQUESTED) != (customerNote != null)) {
                throw new IllegalArgumentException("A reprint request, and only one, says what to change");
            }
        }

        public static Line waiting(UUID productionOrderLineId, String sku) {
            return new Line(productionOrderLineId, sku, null, null, null, null);
        }

        public boolean awaitingAnswer() {
            return result == null;
        }

        Line answered(Result answer, String note, UUID by, Instant at) {
            return new Line(productionOrderLineId, sku, answer, note, by, at);
        }
    }

    private final UUID id;
    private final UUID productionOrderId;
    private final int roundNo;
    private final ReprintReason reprintReason;
    private final UUID openedBy;
    private final Instant openedAt;
    private LocalDate physicalSampleSentOn;
    private Result result;
    private String customerNote;
    private UUID answeredBy;
    private Instant answeredAt;
    private final List<Line> lines;
    private final List<Media> media;

    public SampleRound(UUID id, UUID productionOrderId, int roundNo, ReprintReason reprintReason, UUID openedBy,
                       Instant openedAt, LocalDate physicalSampleSentOn, Result result, String customerNote,
                       UUID answeredBy, Instant answeredAt, List<Line> lines, List<Media> media) {
        this.id = Objects.requireNonNull(id, "id");
        this.productionOrderId = Objects.requireNonNull(productionOrderId, "productionOrderId");
        if (roundNo < 1) {
            throw new IllegalArgumentException("Rounds are numbered from 1");
        }
        if ((roundNo == 1) != (reprintReason == null)) {
            throw new IllegalArgumentException("Round 1 is no reprint; every later round says why it is one");
        }
        if (lines == null || lines.isEmpty()) {
            throw new IllegalArgumentException("A round shows at least one SKU");
        }
        this.roundNo = roundNo;
        this.reprintReason = reprintReason;
        this.openedBy = Objects.requireNonNull(openedBy, "openedBy");
        this.openedAt = Objects.requireNonNull(openedAt, "openedAt");
        this.physicalSampleSentOn = physicalSampleSentOn;
        this.result = result;
        this.customerNote = customerNote;
        this.answeredBy = answeredBy;
        this.answeredAt = answeredAt;
        this.lines = new ArrayList<>(lines);
        this.media = new ArrayList<>(media);
    }

    /** Still waiting for the customer: some SKU in it is not answered yet. */
    public boolean awaitingAnswer() {
        return result == null;
    }

    /**
     * Whether it counts against the contract's free sample rounds (17 §4.3 step 9, 2026-11-05): round 1 always, a reprint
     * when the customer changed their mind - never one the producer printed wrong. Per round, not per SKU (D137).
     */
    public boolean counted() {
        return roundNo == 1 || reprintReason.counted();
    }

    /** The SKU {@code lineId} answered; package-private, {@link SampleRounds#answer} checks first. */
    void answerLine(UUID lineId, Result answer, String note, UUID by, Instant at) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).productionOrderLineId().equals(lineId)) {
                lines.set(i, lines.get(i).answered(answer, note, by, at));
                return;
            }
        }
        throw new IllegalArgumentException("No SKU " + lineId + " in round " + id);
    }

    /**
     * Every SKU answered: the round closes with their result - APPROVED when all were approved, else REPRINT_REQUESTED
     * with the notes, each after its SKU, within {@code noteMax} characters.
     */
    void close(UUID by, Instant at, int noteMax) {
        boolean approved = lines.stream().allMatch(line -> line.result() == Result.APPROVED);
        this.result = approved ? Result.APPROVED : Result.REPRINT_REQUESTED;
        if (!approved) {
            // One SKU shown: its note as the customer wrote it; several: each sent back SKU named before its note.
            String notes = lines.size() == 1 ? lines.get(0).customerNote() : String.join("; ", reprinted().stream()
                    .map(line -> line.sku() + ": " + line.customerNote()).toList());
            this.customerNote = notes.length() > noteMax ? notes.substring(0, noteMax - 1) + "…" : notes;
        }
        this.answeredBy = Objects.requireNonNull(by, "by");
        this.answeredAt = Objects.requireNonNull(at, "at");
    }

    void physicalSampleSent(LocalDate on) {
        this.physicalSampleSentOn = on;
    }

    void add(List<Media> more) {
        media.addAll(more);
    }

    /** Every SKU of the round answered. */
    public boolean allAnswered() {
        return lines.stream().noneMatch(Line::awaitingAnswer);
    }

    public Optional<Line> line(UUID lineId) {
        return lines.stream().filter(line -> line.productionOrderLineId().equals(lineId)).findFirst();
    }

    /** Whether a photo or video of the round shows {@code lineId}: what the SKU's answer needs. */
    public boolean shows(UUID lineId) {
        return media.stream().anyMatch(m -> m.shows(lineId));
    }

    /**
     * Audit P1: the SKUs still waiting that no photo or video of the round shows yet - the customer cannot answer them
     * ({@code SAMPLE_ROUND_LINE_NO_MEDIA}), so the coordinator owes the photos ({@code NEEDS_MEDIA} on the queue) and no
     * reminder asks the customer about them.
     */
    public List<Line> waitingWithoutMedia() {
        return lines.stream().filter(line -> line.awaitingAnswer() && !shows(line.productionOrderLineId())).toList();
    }

    /** Audit P4: some SKU still waiting has a photo or video, so the customer has something to answer. */
    public boolean answerableNow() {
        return lines.stream().anyMatch(line -> line.awaitingAnswer() && shows(line.productionOrderLineId()));
    }

    /** The SKUs sent back to be printed again - exactly what the next round shows. */
    public List<Line> reprinted() {
        return lines.stream().filter(line -> line.result() == Result.REPRINT_REQUESTED).toList();
    }

    /** The photos and videos of {@code lineId}, legacy ones of the whole round included. */
    public List<Media> mediaOf(UUID lineId) {
        return media.stream().filter(m -> m.shows(lineId)).toList();
    }

    /** The legacy photos and videos, of the whole round rather than one SKU. */
    public List<Media> sharedMedia() {
        return media.stream().filter(m -> m.productionOrderLineId() == null).toList();
    }

    public UUID id() { return id; }
    public UUID productionOrderId() { return productionOrderId; }
    public int roundNo() { return roundNo; }
    public ReprintReason reprintReason() { return reprintReason; }
    public UUID openedBy() { return openedBy; }
    public Instant openedAt() { return openedAt; }
    public LocalDate physicalSampleSentOn() { return physicalSampleSentOn; }
    public Result result() { return result; }
    public String customerNote() { return customerNote; }
    public UUID answeredBy() { return answeredBy; }
    public Instant answeredAt() { return answeredAt; }
    public List<Line> lines() { return Collections.unmodifiableList(lines); }
    public List<Media> media() { return Collections.unmodifiableList(media); }
}
