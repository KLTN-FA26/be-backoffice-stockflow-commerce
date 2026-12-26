package com.stockflow.design.internal.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.design.api.DesignPrint;
import com.stockflow.design.api.DesignPrints;
import com.stockflow.design.api.ImageRightsCommitment;
import com.stockflow.design.internal.entity.DesignReviewRoundDesignJpaEntity;
import com.stockflow.design.internal.entity.DesignReviewRoundJpaEntity;
import com.stockflow.design.internal.repository.DesignReviewRoundDesignJpaRepository;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.design.internal.entity.DesignSnapshotJpaEntity;
import com.stockflow.design.internal.repository.DesignSnapshotJpaRepository;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The print facts of approved snapshots (task 3.1): the columns the approval froze, the method's name from the
 * catalogue, and the inks of the frozen layout.
 *
 * <p>The inks and the kind of product are read tolerantly: a layout drawn before inks were declared (schema v1), a
 * snapshot of the staff workflow with no layout or template at all, or one that does not parse gives none rather than
 * refusing - the facts are descriptive, and a slip or an e-mail must still go out for every snapshot the demo data or
 * an older approval left. The columns themselves are NOT NULL on every snapshot since V20270411000300.</p>
 */
@Service
@Transactional(readOnly = true)
class SnapshotPrintsService implements DesignPrints {

    private final DesignSnapshotJpaRepository snapshots;
    private final PrintMethods printMethods;
    private final ObjectMapper json;
    private final DesignReviewRoundDesignJpaRepository roundRows;
    private final IdentityService identities;

    SnapshotPrintsService(DesignSnapshotJpaRepository snapshots, PrintMethods printMethods, ObjectMapper json,
                          DesignReviewRoundDesignJpaRepository roundRows, IdentityService identities) {
        this.snapshots = snapshots;
        this.printMethods = printMethods;
        this.json = json;
        this.roundRows = roundRows;
        this.identities = identities;
    }

    /**
     * Three reads: the snapshots, the round rows that approved their designs, the submitters' names. A snapshot is
     * matched to the row that approved it at its own moment - the approval writes the row's {@code decided_at} and the
     * snapshot's {@code confirmed_at} from one clock reading - taking the latest row not after it, so a design approved
     * again after a change takes its second round's commitment, never its first.
     */
    @Override
    public Map<UUID, ImageRightsCommitment> imageRightsOf(Collection<UUID> designSnapshotIds) {
        if (designSnapshotIds == null || designSnapshotIds.isEmpty()) {
            return Map.of();
        }
        List<DesignSnapshotJpaEntity> loaded = snapshots.findAllById(designSnapshotIds.stream()
                .filter(Objects::nonNull).distinct().toList());
        if (loaded.isEmpty()) {
            return Map.of();
        }
        Map<UUID, List<Object[]>> rowsByDraft = new HashMap<>();
        for (Object[] row : roundRows.approvedIn(loaded.stream().map(DesignSnapshotJpaEntity::getDraftId)
                .distinct().toList())) {
            rowsByDraft.computeIfAbsent(((DesignReviewRoundDesignJpaEntity) row[0]).getDraftId(),
                    k -> new ArrayList<>()).add(row);
        }
        Map<UUID, DesignReviewRoundJpaEntity> roundOf = new HashMap<>();
        for (DesignSnapshotJpaEntity snapshot : loaded) {
            DesignReviewRoundJpaEntity best = null;
            Instant bestAt = null;
            for (Object[] row : rowsByDraft.getOrDefault(snapshot.getDraftId(), List.of())) {
                Instant at = ((DesignReviewRoundDesignJpaEntity) row[0]).getDecidedAt();
                if (!at.isAfter(snapshot.getConfirmedAt()) && (bestAt == null || at.isAfter(bestAt))) {
                    best = (DesignReviewRoundJpaEntity) row[1];
                    bestAt = at;
                }
            }
            if (best != null) {
                roundOf.put(snapshot.getId(), best);
            }
        }
        Map<UUID, String> names = roundOf.isEmpty() ? Map.of() : identities.displayNames(roundOf.values().stream()
                .map(DesignReviewRoundJpaEntity::getSubmittedBy).distinct().toList());
        Map<UUID, ImageRightsCommitment> found = new HashMap<>();
        roundOf.forEach((id, round) -> found.put(id, new ImageRightsCommitment(round.getImageRightsTerms(),
                round.getSubmittedBy(), names.get(round.getSubmittedBy()), round.getSubmittedAt())));
        return found;
    }

    @Override
    public Map<UUID, DesignPrint> ofSnapshots(Collection<UUID> designSnapshotIds) {
        if (designSnapshotIds == null || designSnapshotIds.isEmpty()) {
            return Map.of();
        }
        return printsOf(snapshots.findAllById(designSnapshotIds.stream().filter(Objects::nonNull).distinct()
                .toList()));
    }

    /** {@link #ofSnapshots} of snapshots already loaded, by id: one read per distinct method. */
    Map<UUID, DesignPrint> printsOf(Collection<DesignSnapshotJpaEntity> loaded) {
        Map<String, Optional<PrintMethodSummary>> methods = new HashMap<>();
        Map<UUID, DesignPrint> prints = new HashMap<>();
        for (DesignSnapshotJpaEntity snapshot : loaded) {
            String code = snapshot.getPrintMethodCode();
            if (code == null) {
                continue;
            }
            Optional<PrintMethodSummary> method = methods.computeIfAbsent(code, printMethods::methodByCode);
            prints.put(snapshot.getId(), new DesignPrint(code, method.map(PrintMethodSummary::name).orElse(code),
                    snapshot.getPrintLayout(), snapshot.getColourCount(), snapshot.getPlateCount(),
                    snapshot.getOverLimitReason(), inks(json, snapshot.getDocument()),
                    method.map(PrintMethodSummary::minOrderQuantity).orElse(null),
                    method.map(PrintMethodSummary::leadTimeDays).orElse(null),
                    modelKind(json, snapshot.getTemplate())));
        }
        return prints;
    }

    /** The kind of product a frozen template describes ({@code model.kind}); null when it says none. */
    static String modelKind(ObjectMapper json, String template) {
        if (template == null || template.isBlank()) {
            return null;
        }
        try {
            return text(json.readTree(template).path("model"), "kind");
        } catch (JsonProcessingException unreadable) {
            return null;
        }
    }

    /**
     * The inks of a layout document ({@code print.inks}), in its order; none when it has no such block or does not
     * parse. An ink without a hex is skipped: it names no colour.
     */
    static List<DesignPrint.Ink> inks(ObjectMapper json, String document) {
        if (document == null || document.isBlank()) {
            return List.of();
        }
        JsonNode inks;
        try {
            inks = json.readTree(document).path("print").path("inks");
        } catch (JsonProcessingException unreadable) {
            return List.of();
        }
        if (!inks.isArray()) {
            return List.of();
        }
        List<DesignPrint.Ink> found = new ArrayList<>();
        for (JsonNode ink : inks) {
            String hex = text(ink, "hex");
            if (hex != null) {
                found.add(new DesignPrint.Ink(hex, text(ink, "name"), text(ink, "ref"),
                        ink.path("white").asBoolean(false), ink.path("spot").asBoolean(false),
                        ink.path("special").asBoolean(false)));
            }
        }
        return found;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }
}
