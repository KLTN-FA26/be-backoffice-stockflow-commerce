package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.fulfillment.api.FulfillmentService;
import com.stockflow.fulfillment.api.FulfillmentTask;
import com.stockflow.fulfillment.internal.domain.PickLineStatus;
import com.stockflow.fulfillment.internal.entity.PickLineJpaEntity;
import com.stockflow.fulfillment.internal.repository.PickLineJpaRepository;
import com.stockflow.product.api.ProductService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Reads what the pick sheet of a task prints: the task, and its cartons in walking order with each SKU's name. The
 * same readers as the pick list ({@link FulfillmentService#findTask} checks them). Read in one read-only transaction
 * that ends before {@link PickSheetPdfRenderer} draws, so no connection is held while the PDF is drawn.
 *
 * <p>The cartons are the lines still to take or taken for this task - OPEN, STAGED, PICKED - so a sheet printed again
 * halfway through still names every carton the task moves. A SHORT line is left out (its carton was not found, and
 * the reallocation that replaces it is a line of its own), and so are CANCELLED and PUT_BACK lines.</p>
 */
@Service
public class PickSheets {

    private static final Set<PickLineStatus> PRINTED =
            EnumSet.of(PickLineStatus.OPEN, PickLineStatus.STAGED, PickLineStatus.PICKED);

    private final FulfillmentService fulfillment;
    private final PickLineJpaRepository pickLines;
    private final ProductService products;

    public PickSheets(FulfillmentService fulfillment, PickLineJpaRepository pickLines, ProductService products) {
        this.fulfillment = fulfillment;
        this.pickLines = pickLines;
        this.products = products;
    }

    /**
     * @throws BusinessException {@code NOT_FOUND}, {@code OUT_OF_DATA_SCOPE} as for the task;
     *         {@code PICK_SHEET_EMPTY} when the task has no carton to print
     */
    @Transactional(readOnly = true)
    public Content read(UUID taskId, CurrentUser actor) {
        FulfillmentTask task = fulfillment.findTask(taskId, actor);
        List<PickLineJpaEntity> lines = pickLines.findByPickIdOrderBySequenceNoAscIdAsc(taskId).stream()
                .filter(line -> PRINTED.contains(line.getStatus()) && line.getLpn() != null)
                .toList();
        if (lines.isEmpty()) {
            throw new BusinessException(ErrorCode.PICK_SHEET_EMPTY);
        }
        Map<String, String> names = products.variantNamesOf(lines.stream().map(PickLineJpaEntity::getSku)
                .distinct().toList());
        return new Content(task, lines.stream().map(line -> new Carton(line.getLocationCode(), line.getLpn(),
                line.getSku(), names.get(line.getSku()), line.getLotNumber(), line.getAllocatedQty())).toList());
    }

    /** The task and its cartons in walking order. */
    public record Content(FulfillmentTask task, List<Carton> cartons) {
        public Content {
            cartons = List.copyOf(cartons);
        }
    }

    /**
     * One carton to take.
     *
     * @param bin  the bin it is picked from; null when the line has none
     * @param name the SKU's name; null when the catalogue does not know it
     * @param unitsPerCarton what the line takes: the whole carton
     */
    public record Carton(String bin, String lpn, String sku, String name, String lot, int unitsPerCarton) {
    }
}
