package com.stockflow.identity;

import com.stockflow.common.security.DataScope;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.ListUsersQuery;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SqlLog;
import com.stockflow.support.TestUsers;
import com.stockflow.support.UpdatedOrderProbe;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Owner decision SORT-DM-0303: the user list - an admin catalog page - comes by
 * {@code coalesce(last_modified_at, created_at) DESC, id DESC} like every other list, not by user name. Where a screen needs
 * the names in order (a picker) it asks for {@code sort=username,asc} or {@code fullName,asc}.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class IdentityListsDefaultOrderIntegrationTest {

    @Autowired IdentityService identity;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private List<UUID> listed(String sort) {
        List<UUID> found = new ArrayList<>();
        for (int page = 0; ; page++) {
            final int number = page;
            var items = WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, () -> identity.listUsers(
                    new ListUsersQuery(null, null, null, true, number, 200, sort))).items();
            if (items.isEmpty()) {
                return found;
            }
            items.forEach(user -> found.add(user.userId()));
        }
    }

    @Test
    @DisplayName("users: the one changed last first, a never-modified one by its creation, a tie by id; a sort asked for wins")
    void userOrder() {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add(tx.execute(s -> ReferenceRows.user(entityManager)));
        }
        var five = UpdatedOrderProbe.arrange(jdbc, tx, "identity.app_user", ids);
        try {
            UpdatedOrderProbe.assertDefault(five, listed(null));
            UpdatedOrderProbe.assertAscending(five, listed("lastModifiedAt,asc"));
            // "test-" + id: by user name is by id, and not by the stamps.
            assertThat(UpdatedOrderProbe.among(five, listed("username,asc"))).as("a sort asked for replaces the default")
                    .isEqualTo(five.byId(true));
            SqlLog.assertUpdatedFirst("identity.app_user", () -> WithCurrentUser.run(TestUsers.admin(), DataScope.ALL,
                    () -> identity.listUsers(new ListUsersQuery(null, null, null, true, 0, 20, null))));
        } finally {
            five.restore();
        }
    }
}
