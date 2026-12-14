package com.stockflow.design.internal.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.design.api.DesignPrint;
import com.stockflow.design.api.DesignPrints;
import com.stockflow.design.internal.entity.DesignSnapshotJpaEntity;
import com.stockflow.design.internal.repository.DesignSnapshotJpaRepository;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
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
 * <p>The inks are read tolerantly: a layout drawn before inks were declared (schema v1), a snapshot of the staff
 * workflow with no layout at all, or a layout that does not parse gives none rather than refusing - the facts are
 * descriptive, and a slip or an e-mail must still go out for every snapshot the demo data or an older approval left.
 * The columns themselves are NOT NULL on every snapshot since V20270411000300.</p>
 */
@Service
@Transactional(readOnly = true)
class SnapshotPrintsService implements DesignPrints {

    private final DesignSnapshotJpaRepository snapshots;
    private final PrintMethods printMethods;
    private final ObjectMapper json;

    SnapshotPrintsService(DesignSnapshotJpaRepository snapshots, PrintMethods printMethods, ObjectMapper json) {
        this.snapshots = snapshots;
        this.printMethods = printMethods;
        this.json = json;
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
                    method.map(PrintMethodSummary::leadTimeDays).orElse(null)));
        }
        return prints;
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
