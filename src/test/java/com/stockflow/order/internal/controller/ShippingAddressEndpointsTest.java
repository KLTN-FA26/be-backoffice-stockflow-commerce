package com.stockflow.order.internal.controller;

import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.RequiresPermission;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * HOP-DONG-API-2 AC1-AC3: the address change and its two evidence endpoints are under the one permission the change
 * always had - {@code sales-order-addresses:UPDATE}, scope ALL - on public handlers, so the permission aspect applies
 * (CLAUDE.md §5). The guard expectation of the new endpoints lives here, as the contract asks (§D1), not in
 * {@code PermissionMatrixTest}; that test still probes every handler with the CUSTOMER role, which does not hold the code.
 * The surcharge of a change after signing (owner decision 18/12/2026) is the Accountant's, so its entry and worklist
 * carry their own code, {@code sales-address-change-fees}, not the Sales one.
 */
class ShippingAddressEndpointsTest {

    @Test
    @DisplayName("address change + evidence: sales-order-addresses:UPDATE; the Accountant's surcharge entry and worklist: "
            + "sales-address-change-fees:CREATE / READ; all scope ALL")
    void theAddressChangeEndpointsNeedTheirPermission() {
        Map<String, Method> byPath = new HashMap<>();
        for (Method method : ShippingAddressController.class.getDeclaredMethods()) {
            PutMapping put = AnnotatedElementUtils.findMergedAnnotation(method, PutMapping.class);
            PostMapping post = AnnotatedElementUtils.findMergedAnnotation(method, PostMapping.class);
            GetMapping get = AnnotatedElementUtils.findMergedAnnotation(method, GetMapping.class);
            if (put != null) {
                Arrays.stream(put.value()).forEach(path -> byPath.put("PUT " + path, method));
            }
            if (post != null) {
                Arrays.stream(post.value()).forEach(path -> byPath.put("POST " + path, method));
            }
            if (get != null) {
                Arrays.stream(get.value()).forEach(path -> byPath.put("GET " + path, method));
            }
        }
        Map<String, String> expected = Map.of(
                "PUT /{orderId}/shipping-address", "sales-order-addresses:UPDATE",
                "POST /{orderId}/shipping-address/evidence/uploads", "sales-order-addresses:UPDATE",
                "GET /{orderId}/shipping-address/evidence/messages", "sales-order-addresses:UPDATE",
                "POST /{orderId}/address-changes/{changeId}/surcharge", "sales-address-change-fees:CREATE",
                "GET /address-changes/surcharges-pending", "sales-address-change-fees:READ");
        assertThat(byPath).containsOnlyKeys(expected.keySet());
        byPath.forEach((key, method) -> {
            RequiresPermission rp = method.getAnnotation(RequiresPermission.class);
            assertThat(rp).as(key + " is guarded").isNotNull();
            assertThat(rp.resource() + ":" + rp.action()).as(key).isEqualTo(expected.get(key));
            assertThat(rp.scope()).as(key).isEqualTo(DataScope.ALL);
            assertThat(Modifier.isPublic(method.getModifiers())).as(key + " is public, so the aspect applies").isTrue();
        });
        assertThat(OrderResources.ADDRESSES).isEqualTo("sales-order-addresses");
        assertThat(OrderResources.ADDRESS_CHANGE_FEES).isEqualTo("sales-address-change-fees");
        assertThat(AnnotatedElementUtils.findMergedAnnotation(ShippingAddressController.class,
                org.springframework.web.bind.annotation.RequestMapping.class).value()).containsExactly("/api/v1/orders");
    }
}
