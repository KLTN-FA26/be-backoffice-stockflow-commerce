package com.stockflow.order.internal.service;

import java.util.UUID;

/**
 * Flow audit L5 / L7: what an order holds at its shipping warehouse may have changed - Sales chose (or changed) the
 * warehouse, or goods put away topped it up. Within the order module only: {@link BatchStockNotices} tells, after the
 * commit, the Production Coordinators of a delivery batch short with no production order covering it and the warehouse
 * managers of a batch held in full and releasable. The id only; the notices read the rest in their own transaction.
 */
public record OrderStockHeld(UUID orderId) {
}
