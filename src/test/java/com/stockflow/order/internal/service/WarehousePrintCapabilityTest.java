package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.LinePrintMethods;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.order.internal.domain.Workshop;
import com.stockflow.order.internal.domain.WorkshopPrintTerms;
import com.stockflow.order.internal.domain.WorkshopRepository;
import com.stockflow.order.internal.service.WarehousePrintCapability.PrintedLine;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Whether a warehouse prints an order's lines (owner decision 2026-12-22, points 1-3): every line by its design's own
 * method, only by a method one of the warehouse's workshops declares.
 */
class WarehousePrintCapabilityTest {

    private static final UUID SCREEN_ID = UUID.randomUUID();
    private static final UUID OFFSET_ID = UUID.randomUUID();

    private final Map<UUID, String> methodOfSnapshot = new HashMap<>();
    private final AtomicInteger portCalls = new AtomicInteger();
    private final LinePrintMethods port = snapshots -> {
        portCalls.incrementAndGet();
        Map<UUID, String> found = new HashMap<>();
        snapshots.forEach(id -> {
            if (methodOfSnapshot.containsKey(id)) {
                found.put(id, methodOfSnapshot.get(id));
            }
        });
        return found;
    };
    private final Map<UUID, List<Workshop>> workshopsOf = new HashMap<>();
    private WarehousePrintCapability capability;

    @BeforeEach
    void twoMethods() {
        PrintMethods methods = mock(PrintMethods.class);
        when(methods.methodByCode(anyString())).thenReturn(Optional.empty());
        when(methods.methodByCode("SCREEN")).thenReturn(Optional.of(new PrintMethodSummary(SCREEN_ID, "SCREEN",
                "In lụa", "ACTIVE", null, 10)));
        when(methods.methodByCode("OFFSET")).thenReturn(Optional.of(new PrintMethodSummary(OFFSET_ID, "OFFSET",
                "In offset", "ACTIVE", null, 30)));
        WorkshopRepository workshops = mock(WorkshopRepository.class);
        when(workshops.activeOf(anyCollection())).thenAnswer(call -> call.<Collection<UUID>>getArgument(0).stream()
                .collect(Collectors.toMap(id -> id, id -> workshopsOf.getOrDefault(id, List.of()))));
        when(workshops.activeOf(any(UUID.class))).thenCallRealMethod();
        WarehouseDirectory warehouses = mock(WarehouseDirectory.class);
        when(warehouses.codeOf(any())).thenReturn(Optional.of("HCM"));
        when(warehouses.active()).thenAnswer(call -> workshopsOf.keySet().stream()
                .map(id -> new WarehouseDirectory.Warehouse(id, "HCM", "Kho HCM")).toList());
        capability = new WarehousePrintCapability(port, methods, workshops, warehouses);
    }

    /** A warehouse with one workshop per array of methods. */
    private UUID printing(UUID[]... methodsOfEach) {
        UUID id = UUID.randomUUID();
        workshopsOf.put(id, Arrays.stream(methodsOfEach).map(methods -> workshop(id, methods)).toList());
        return id;
    }

    private static Workshop workshop(UUID warehouseId, UUID... methodIds) {
        Map<UUID, WorkshopPrintTerms> terms = new HashMap<>();
        List.of(methodIds).forEach(m -> terms.put(m, null));
        return new Workshop(UUID.randomUUID(), warehouseId, "X1", "Xưởng 1", null, null, 14, Workshop.Status.ACTIVE,
                terms, 0L);
    }

    private static UUID[] by(UUID... methodIds) {
        return methodIds;
    }

    private PrintedLine line(String sku, String method) {
        UUID snapshot = UUID.randomUUID();
        if (method != null) {
            methodOfSnapshot.put(snapshot, method);
        }
        return new PrintedLine(sku, snapshot);
    }

    @Test
    @DisplayName("a warehouse with no workshop prints nothing; one whose workshop declares nothing prints only a line whose design has no method")
    void declaringNothingPrintsNothing() {
        List<PrintedLine> lines = List.of(line("C-2", "OFFSET"), line("C-1", "SCREEN"), line("C-3", null));
        assertThat(capability.unprintable(UUID.randomUUID(), lines))
                .extracting(WarehousePrintCapability.Unprintable::sku).containsExactly("C-1", "C-2", "C-3");
        assertThat(capability.unprintable(printing(by()), lines))
                .extracting(WarehousePrintCapability.Unprintable::sku).containsExactly("C-1", "C-2");
    }

    @Test
    @DisplayName("an order mixing two methods needs one warehouse printing both - in one workshop or in two - whatever two others print between them")
    void mixedMethodsNeedOneWarehouse() {
        PrintedLine screen = line("C-1", "SCREEN");
        PrintedLine offset = line("C-2", "OFFSET");
        UUID onlyScreen = printing(by(SCREEN_ID));
        UUID onlyOffset = printing(by(OFFSET_ID));
        UUID both = printing(by(SCREEN_ID, OFFSET_ID));
        UUID betweenTwo = printing(by(SCREEN_ID), by(OFFSET_ID));

        assertThat(capability.unprintable(List.of(onlyScreen, onlyOffset, both, betweenTwo), List.of(screen, offset)))
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        onlyScreen, List.of(new WarehousePrintCapability.Unprintable("C-2", offset.designSnapshotId(),
                                "OFFSET")),
                        onlyOffset, List.of(new WarehousePrintCapability.Unprintable("C-1", screen.designSnapshotId(),
                                "SCREEN")),
                        both, List.of(), betweenTwo, List.of()));
        assertThat(portCalls).as("the designs are read once for every warehouse").hasValue(1);
    }

    @Test
    @DisplayName("a method code that names no method any more is printed nowhere")
    void anUnknownMethodIsNotPrinted() {
        assertThat(capability.unprintable(printing(by(SCREEN_ID, OFFSET_ID)), List.of(line("C-1", "GONE"))))
                .extracting(WarehousePrintCapability.Unprintable::methodCode).containsExactly("GONE");
    }

    @Test
    @DisplayName("refused with WAREHOUSE_CANNOT_PRINT (409): each line with its own method, the first named in both "
            + "languages")
    void refusalListsEachLineWithItsOwnMethod() {
        List<PrintedLine> lines = List.of(line("C-4", "GONE"), line("C-2", "OFFSET"), line("C-5", "SCREEN"));
        assertThatThrownBy(() -> capability.requirePrints(printing(by(SCREEN_ID)), lines))
                .isInstanceOfSatisfying(BusinessException.class, refused -> {
                    assertThat(refused.errorCode()).isEqualTo(ErrorCode.WAREHOUSE_CANNOT_PRINT);
                    assertThat(refused.errorCode().httpStatus()).isEqualTo(409);
                    assertThat(refused.details()).containsEntry("warehouse", "HCM")
                            .containsEntry("lines", List.of(Map.of("sku", "C-2", "printMethod", "OFFSET"),
                                    Map.of("sku", "C-4", "printMethod", "GONE")));
                    assertThat(refused.messageArguments()).containsExactly("C-2", "In offset", "HCM", 1);
                    for (String bundle : List.of("i18n/messages.properties", "i18n/messages_vi.properties")) {
                        assertThat(message(bundle, refused.messageArguments())).contains("C-2", "In offset", "HCM")
                                .doesNotContain("{");
                    }
                });
        capability.requirePrints(printing(by(SCREEN_ID)), List.of(line("C-6", "SCREEN")));
    }

    @Test
    @DisplayName("a warehouse no longer active is sent nothing, whatever it declares")
    void anInactiveWarehouseIsRefused() {
        assertThatThrownBy(() -> capability.requirePrints(UUID.randomUUID(), List.of(line("C-1", null))))
                .isInstanceOfSatisfying(BusinessException.class, refused -> assertThat(refused.errorCode())
                        .isEqualTo(ErrorCode.WAREHOUSE_NOT_FOUND));
    }

    @Test
    @DisplayName("the lines given to one workshop are printed by it alone: WORKSHOP_CANNOT_PRINT names the others, a line "
            + "whose design has no method is printed by any")
    void aWorkshopPrintsAllItIsGiven() {
        Workshop screens = workshop(UUID.randomUUID(), SCREEN_ID);
        capability.requireWorkshopPrints(screens, List.of(line("C-1", "SCREEN"), line("C-3", null)));
        assertThatThrownBy(() -> capability.requireWorkshopPrints(screens, List.of(line("C-1", "SCREEN"),
                line("C-2", "OFFSET")))).isInstanceOfSatisfying(BusinessException.class, refused -> {
                    assertThat(refused.errorCode()).isEqualTo(ErrorCode.WORKSHOP_CANNOT_PRINT);
                    assertThat(refused.details()).containsEntry("lines",
                            List.of(Map.of("sku", "C-2", "printMethod", "OFFSET")));
                });
    }

    private static String message(String bundle, Object[] arguments) {
        var properties = new java.util.Properties();
        try (var in = WarehousePrintCapabilityTest.class.getClassLoader().getResourceAsStream(bundle);
             var reader = new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (java.io.IOException unreadable) {
            throw new java.io.UncheckedIOException(unreadable);
        }
        return new java.text.MessageFormat(properties.getProperty("refusal.order.warehouseCannotPrint"),
                java.util.Locale.ROOT).format(arguments);
    }
}
