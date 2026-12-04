package com.stockflow.chat.internal.service;

import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * One rule for "chat supervisor" (review finding MINOR-1): reading every conversation is {@code chat-supervision:READ}
 * ({@link ChatAccess}); acting on every one, as the aggregate's supervisor, needs that and {@code :UPDATE}.
 */
class ChatCallersTest {

    private final ChatCallers callers = new ChatCallers(mock(CustomerService.class));

    @Test
    @DisplayName("MINOR-1: a role granted chat-supervision:UPDATE without :READ is no supervisor - it never acts on "
            + "conversations it may not read; READ alone reads but does not act; both make a supervisor")
    void aRoleActingOnConversationsItMayNotReadIsNoSupervisor() {
        assertThat(callers.staff(staff("chat-supervision:UPDATE")).supervisor()).isFalse();
        assertThat(callers.staff(staff("chat-supervision:READ")).supervisor()).isFalse();
        assertThat(callers.staff(staff("chat-supervision:READ", "chat-supervision:UPDATE")).supervisor()).isTrue();
    }

    private static CurrentUser staff(String... permissions) {
        return new CurrentUser(UUID.randomUUID(), "lead", Set.of(Role.SALES_STAFF),
                Arrays.stream(permissions).map(PermissionCode::parse).collect(Collectors.toSet()), DataScope.ALL,
                Set.of());
    }
}
