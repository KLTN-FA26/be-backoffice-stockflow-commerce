package com.stockflow.procurement;

import com.stockflow.common.security.DataScope;
import com.stockflow.procurement.internal.service.GoodsReceipts;
import com.stockflow.procurement.internal.service.ReturnReceiptService;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.SqlLog;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.util.List;

/**
 * Owner decision SORT-COL-0303 for the receiving lists: goods receipts and return receipts come by the one changed last,
 * not by the day they were received. The {@code ORDER BY} each sends to the database is read ({@link SqlLog}).
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class ProcurementListsDefaultOrderIntegrationTest {

    @Autowired GoodsReceipts goodsReceipts;
    @Autowired ReturnReceiptService returnReceipts;

    private static void asAdmin(Runnable call) {
        WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, call);
    }

    @Test
    @DisplayName("GET /goods-receipts and GET /goods-receipts/returns: changed last first")
    void receiptLists() {
        SqlLog.assertUpdatedFirst("procurement.goods_receipts", () -> asAdmin(() -> goodsReceipts.list(List.of(), null,
                null, null, null, null, null, 0, 20, null)));
        SqlLog.assertUpdatedFirst("procurement.goods_receipts", () -> asAdmin(() -> returnReceipts.list(List.of(), null,
                null, null, null, null, 0, 20, null)));
    }
}
