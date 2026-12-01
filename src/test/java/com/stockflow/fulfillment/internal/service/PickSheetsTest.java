package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.fulfillment.api.FulfillmentService;
import com.stockflow.fulfillment.api.FulfillmentTask;
import com.stockflow.fulfillment.internal.domain.PickLineStatus;
import com.stockflow.fulfillment.internal.entity.PickLineJpaEntity;
import com.stockflow.fulfillment.internal.repository.PickLineJpaRepository;
import com.stockflow.product.api.ProductService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** What a pick sheet prints: the task's cartons to take or taken, in walking order, named by the catalogue. */
class PickSheetsTest {

    private final UUID taskId = UUID.randomUUID();
    private final CurrentUser actor = new CurrentUser(UUID.randomUUID(), "picker", Set.of(Role.WAREHOUSE_STAFF),
            Set.of(), DataScope.ALL, Set.of(), Set.of());
    private final FulfillmentService fulfillment = mock(FulfillmentService.class);
    private final PickLineJpaRepository pickLines = mock(PickLineJpaRepository.class);
    private final ProductService products = mock(ProductService.class);
    private final PickSheets sheets = new PickSheets(fulfillment, pickLines, products);
    private final FulfillmentTask task = mock(FulfillmentTask.class);
    private final List<PickLineJpaEntity> stored = new ArrayList<>();

    private PickLineJpaEntity line(String sku, String bin, PickLineStatus status) {
        PickLineJpaEntity row = new PickLineJpaEntity(UUID.randomUUID(), taskId, UUID.randomUUID(), UUID.randomUUID(),
                sku, bin, "LOT-1", stored.size() + 1, 500, "LPN-%06d".formatted(stored.size() + 1), true);
        row.apply(0, status, null, null, null, null, null, 0, null, null, null);
        stored.add(row);
        return row;
    }

    @Test
    void itPrintsTheCartonsToTakeOrTakenInWalkingOrderWithTheirNames() {
        line("SKU-A", "BIN-1", PickLineStatus.PICKED);
        line("SKU-B", "BIN-2", PickLineStatus.SHORT);
        line("SKU-B", "BIN-3", PickLineStatus.OPEN);
        line("SKU-A", "BIN-1", PickLineStatus.CANCELLED);
        line("SKU-C", null, PickLineStatus.STAGED);
        line("SKU-A", "BIN-1", PickLineStatus.PUT_BACK);
        when(fulfillment.findTask(taskId, actor)).thenReturn(task);
        when(pickLines.findByPickIdOrderBySequenceNoAscIdAsc(taskId)).thenReturn(stored);
        when(products.variantNamesOf(any())).thenReturn(Map.of("SKU-A", "Ly giấy 12oz", "SKU-B", "Nắp PP"));

        PickSheets.Content content = sheets.read(taskId, actor);

        assertThat(content.task()).isSameAs(task);
        assertThat(content.cartons()).containsExactly(
                new PickSheets.Carton("BIN-1", "LPN-000001", "SKU-A", "Ly giấy 12oz", "LOT-1", 500),
                new PickSheets.Carton("BIN-3", "LPN-000003", "SKU-B", "Nắp PP", "LOT-1", 500),
                new PickSheets.Carton(null, "LPN-000005", "SKU-C", null, "LOT-1", 500));
        verify(products).variantNamesOf(List.of("SKU-A", "SKU-B", "SKU-C"));
    }

    @Test
    void aTaskWithNoCartonLeftHasNothingToPrint() {
        line("SKU-A", "BIN-1", PickLineStatus.CANCELLED);
        when(fulfillment.findTask(taskId, actor)).thenReturn(task);
        when(pickLines.findByPickIdOrderBySequenceNoAscIdAsc(taskId)).thenReturn(stored);

        assertThatThrownBy(() -> sheets.read(taskId, actor)).isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.PICK_SHEET_EMPTY);
        verifyNoInteractions(products);
    }

    @Test
    void aCallerWhoMayNotReadTheTaskReadsNoLine() {
        when(fulfillment.findTask(taskId, actor)).thenThrow(new BusinessException(ErrorCode.NOT_FOUND));

        assertThatThrownBy(() -> sheets.read(taskId, actor)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(pickLines, products);
    }
}
