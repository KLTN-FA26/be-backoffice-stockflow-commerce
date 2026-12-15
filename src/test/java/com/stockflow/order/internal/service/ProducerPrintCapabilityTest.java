package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.LinePrintMethods;
import com.stockflow.order.internal.domain.Producer;
import com.stockflow.order.internal.service.ProducerPrintCapability.PrintedLine;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Task 3.5, decision QC of 2026-12-14: a producer is checked against the print method of each production order line,
 * through a fake {@link LinePrintMethods} - the design module's answer arrives with task 3.1, the rule is proven now.
 */
class ProducerPrintCapabilityTest {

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
    private ProducerPrintCapability capability;

    @BeforeEach
    void twoMethods() {
        PrintMethods methods = mock(PrintMethods.class);
        when(methods.methodByCode(anyString())).thenReturn(Optional.empty());
        when(methods.methodByCode("SCREEN")).thenReturn(Optional.of(new PrintMethodSummary(SCREEN_ID, "SCREEN",
                "In lụa", "ACTIVE", null, 10)));
        when(methods.methodByCode("OFFSET")).thenReturn(Optional.of(new PrintMethodSummary(OFFSET_ID, "OFFSET",
                "In offset", "ACTIVE", null, 30)));
        capability = new ProducerPrintCapability(port, methods);
    }

    private static Producer producer(UUID... declared) {
        Producer producer = Producer.register("IN-TEST", new Producer.Details("Xuong in", null, null, null,
                Producer.Channel.PDF, 14, null));
        producer.declarePrintMethods(Set.of(declared));
        return producer;
    }

    private PrintedLine line(String sku, String method) {
        UUID snapshot = UUID.randomUUID();
        if (method != null) {
            methodOfSnapshot.put(snapshot, method);
        }
        return new PrintedLine(sku, snapshot);
    }

    @Test
    @DisplayName("a producer declaring no method makes every line, and nothing is read")
    void declaringNothingTakesEverything() {
        List<PrintedLine> lines = List.of(line("C-1", "SCREEN"), line("C-2", "OFFSET"));
        assertThat(capability.unmade(producer(), lines)).isEmpty();
        capability.requirePrints(producer(), lines);
        assertThat(portCalls).hasValue(0);
    }

    @Test
    @DisplayName("a line whose design has no method is not checked")
    void aLineWithNoMethodIsNotChecked() {
        assertThat(capability.unmade(producer(SCREEN_ID), List.of(line("C-1", null)))).isEmpty();
    }

    @Test
    @DisplayName("line by line: the declared method's lines are made, the other method's are not")
    void checkedLineByLine() {
        PrintedLine screen = line("C-1", "SCREEN");
        PrintedLine offset = line("C-2", "OFFSET");
        PrintedLine none = line("C-3", null);
        var unmade = capability.unmade(producer(SCREEN_ID), List.of(screen, offset, none));
        assertThat(unmade).containsExactly(new ProducerPrintCapability.Unmade("C-2", offset.designSnapshotId(),
                "OFFSET"));
        assertThat(capability.unmade(producer(SCREEN_ID, OFFSET_ID), List.of(screen, offset, none))).isEmpty();
    }

    @Test
    @DisplayName("a method code that names no method is made by nobody who declares methods")
    void anUnknownMethodIsNotMade() {
        assertThat(capability.unmade(producer(SCREEN_ID), List.of(line("C-1", "GONE"))))
                .extracting(ProducerPrintCapability.Unmade::methodCode).containsExactly("GONE");
    }

    @Test
    @DisplayName("refused with PRODUCER_PRINT_METHOD_NOT_DECLARED (409) naming the first SKU, its method and the rest")
    void refusalNamesTheSkuAndTheMethod() {
        List<PrintedLine> lines = List.of(line("C-9", "OFFSET"), line("C-2", "OFFSET"), line("C-5", "SCREEN"));
        assertThatThrownBy(() -> capability.requirePrints(producer(SCREEN_ID), lines))
                .isInstanceOfSatisfying(BusinessException.class, refused -> {
                    assertThat(refused.errorCode()).isEqualTo(ErrorCode.PRODUCER_PRINT_METHOD_NOT_DECLARED);
                    assertThat(refused.errorCode().httpStatus()).isEqualTo(409);
                    assertThat(refused.details()).containsEntry("sku", "C-2").containsEntry("printMethod", "OFFSET")
                            .containsEntry("producer", "IN-TEST").containsEntry("skus", List.of("C-2", "C-9"));
                    assertThat(refused.messageKey()).isEqualTo("refusal.productionOrder.printMethodNotDeclared");
                    assertThat(refused.messageArguments()).containsExactly("C-2", "In offset", "IN-TEST", 1);
                });
    }

    /** Owner item 9: each line of a refusal keeps its own method; the wording speaks of no one method for all. */
    @Test
    @DisplayName("a refusal over lines of two methods lists each line with its own method and words it so")
    void refusalListsEachLineWithItsOwnMethod() throws Exception {
        List<PrintedLine> lines = List.of(line("C-4", "GONE"), line("C-2", "OFFSET"), line("C-5", "SCREEN"));
        assertThatThrownBy(() -> capability.requirePrints(producer(SCREEN_ID), lines))
                .isInstanceOfSatisfying(BusinessException.class, refused -> {
                    assertThat(refused.details()).containsEntry("sku", "C-2").containsEntry("printMethod", "OFFSET")
                            .containsEntry("skus", List.of("C-2", "C-4"))
                            .containsEntry("lines", List.of(Map.of("sku", "C-2", "printMethod", "OFFSET"),
                                    Map.of("sku", "C-4", "printMethod", "GONE")));
                    for (String bundle : List.of("i18n/messages.properties", "i18n/messages_vi.properties")) {
                        String text = message(bundle, refused.messageArguments());
                        assertThat(text).contains("C-2", "In offset", "IN-TEST").doesNotContain("{");
                    }
                    assertThat(message("i18n/messages.properties", refused.messageArguments()))
                            .contains("nor can it print 1 other SKU by its own method")
                            .doesNotContain("prints by In offset, or");
                });
    }

    private static String message(String bundle, Object[] arguments) {
        var properties = new java.util.Properties();
        try (var in = ProducerPrintCapabilityTest.class.getClassLoader().getResourceAsStream(bundle);
             var reader = new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (java.io.IOException unreadable) {
            throw new java.io.UncheckedIOException(unreadable);
        }
        return new java.text.MessageFormat(properties.getProperty("refusal.productionOrder.printMethodNotDeclared"),
                java.util.Locale.ROOT).format(arguments);
    }
}
