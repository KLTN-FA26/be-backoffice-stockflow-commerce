package com.stockflow.order.internal.service;

import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.design.api.CustomerDesign;
import com.stockflow.design.api.CustomerDesigns;
import com.stockflow.design.api.SkuDesign;
import com.stockflow.design.api.SkuDesigns;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.Purchasability;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReorderDraftsTest {

    private final OrderRepository orders = mock(OrderRepository.class);
    private final PricingRequestRepository pricing = mock(PricingRequestRepository.class);
    private final SkuDesigns skuDesigns = mock(SkuDesigns.class);
    private final CustomerDesigns designs = mock(CustomerDesigns.class);
    private final CustomerSkus customerSkus = mock(CustomerSkus.class);
    private final ProductService products = mock(ProductService.class);
    private final ReorderDrafts drafts = new ReorderDrafts(orders, pricing, skuDesigns, designs, customerSkus, products);

    private final UUID customer = UUID.randomUUID();
    private final UUID orderId = UUID.randomUUID();
    private final UUID project = UUID.randomUUID();
    private final UUID cupDesign = UUID.randomUUID();
    private final UUID lidDesign = UUID.randomUUID();

    private OrderLine line(String sku, int cartons) {
        OrderLine line = mock(OrderLine.class);
        when(line.sku()).thenReturn(new Sku(sku));
        when(line.cartons()).thenReturn(cartons);
        when(line.unitsPerCarton()).thenReturn(1000);
        when(line.batchCartons()).thenReturn(List.of(cartons / 2, cartons - cartons / 2));
        return line;
    }

    private void order(OrderStatus status, UUID owner, List<OrderLine> lines) {
        Order order = mock(Order.class);
        when(order.id()).thenReturn(new OrderId(orderId));
        when(order.customerId()).thenReturn(owner);
        when(order.status()).thenReturn(status);
        when(order.lines()).thenReturn(lines);
        when(orders.findById(new OrderId(orderId))).thenReturn(Optional.of(order));
    }

    @Test
    void groupsByProjectAddsCartonsOfOneDesignAndSaysWhyALineCannotBeAskedFor() {
        order(OrderStatus.DELIVERED, customer, List.of(line("CUP-A", 10), line("CUP-A", 4), line("LID-B", 6),
                line("PLAIN-C", 3)));
        when(skuDesigns.ofSkus(anyCollection())).thenReturn(Map.of(
                "CUP-A", new SkuDesign("CUP-A", cupDesign, "Ly quán A", null, UUID.randomUUID(), project, "Quán A", null),
                "LID-B", new SkuDesign("LID-B", lidDesign, "Nắp quán A", null, UUID.randomUUID(), project, "Quán A",
                        null)));
        when(customerSkus.activeOwnedBy(eq(customer), anyCollection())).thenReturn(Set.of("CUP-A"));
        when(products.purchasability(anyCollection())).thenReturn(Map.of("CUP-A", Purchasability.PURCHASABLE,
                "LID-B", Purchasability.PURCHASABLE, "PLAIN-C", Purchasability.PURCHASABLE));
        when(designs.design(cupDesign)).thenReturn(Optional.of(new CustomerDesign(cupDesign, customer, "Ly quán A",
                "APPROVED", Instant.now(), project)));
        when(designs.design(lidDesign)).thenReturn(Optional.of(new CustomerDesign(lidDesign, customer, "Nắp",
                "APPROVED", Instant.now(), project)));
        when(designs.projects(any())).thenReturn(Map.of(project, new CustomerDesign(project, customer, "Quán A",
                "ACTIVE", Instant.now())));

        ReorderDrafts.Draft draft = drafts.of(customer, orderId);

        assertThat(draft.desiredBatchCount()).isEqualTo(2);
        assertThat(draft.deliveryAddressId()).isNull();
        assertThat(draft.projects()).singleElement().satisfies(group -> {
            assertThat(group.projectId()).isEqualTo(project);
            assertThat(group.projectStatus()).isEqualTo("ACTIVE");
            assertThat(group.lines()).extracting(ReorderDrafts.Line::designId, ReorderDrafts.Line::cartons,
                            ReorderDrafts.Line::blocked)
                    .containsExactly(org.assertj.core.groups.Tuple.tuple(cupDesign, 14, null),
                            org.assertj.core.groups.Tuple.tuple(lidDesign, 6, ReorderDrafts.Blocked.SKU_NOT_ACTIVE));
        });
        assertThat(draft.withoutProject()).singleElement().satisfies(plain -> {
            assertThat(plain.sku()).isEqualTo("PLAIN-C");
            assertThat(plain.requestable()).isFalse();
            assertThat(plain.blocked()).isEqualTo(ReorderDrafts.Blocked.NO_DESIGN);
        });
    }

    @Test
    void aDesignNoLongerApprovedOrAProductOffSaleIsMarked() {
        order(OrderStatus.COMPLETED, customer, List.of(line("CUP-A", 10), line("LID-B", 2)));
        when(skuDesigns.ofSkus(anyCollection())).thenReturn(Map.of(
                "CUP-A", new SkuDesign("CUP-A", cupDesign, "Ly", null, null, project, "Quán A", null),
                "LID-B", new SkuDesign("LID-B", lidDesign, "Nắp", null, null, project, "Quán A", null)));
        when(customerSkus.activeOwnedBy(eq(customer), anyCollection())).thenReturn(Set.of("CUP-A", "LID-B"));
        when(products.purchasability(anyCollection())).thenReturn(Map.of("CUP-A", Purchasability.PURCHASABLE,
                "LID-B", Purchasability.PRODUCT_DISCONTINUED));
        when(designs.design(cupDesign)).thenReturn(Optional.of(new CustomerDesign(cupDesign, customer, "Ly",
                "ARCHIVED", Instant.now(), project)));
        when(designs.projects(any())).thenReturn(Map.of());

        var lines = drafts.of(customer, orderId).projects().getFirst().lines();
        assertThat(lines).extracting(ReorderDrafts.Line::blocked).containsExactly(
                ReorderDrafts.Blocked.DESIGN_NOT_APPROVED, ReorderDrafts.Blocked.PRODUCT_NOT_AVAILABLE);
        assertThat(lines.get(1).purchasability()).isEqualTo("PRODUCT_DISCONTINUED");
    }

    @Test
    void anotherCustomersOrderOrADraftOneIsNotFound() {
        order(OrderStatus.DELIVERED, UUID.randomUUID(), List.of());
        assertThatThrownBy(() -> drafts.of(customer, orderId)).extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.NOT_FOUND);
        order(OrderStatus.DRAFT, customer, List.of());
        assertThatThrownBy(() -> drafts.of(customer, orderId)).extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.NOT_FOUND);
    }
}
