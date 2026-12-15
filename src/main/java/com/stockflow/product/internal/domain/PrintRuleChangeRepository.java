package com.stockflow.product.internal.domain;

import java.util.List;

/**
 * Persistence port for the history of the print configuration. Append-only by the table's trigger, so the port has no
 * update and no delete; written in the transaction of the change it records.
 */
public interface PrintRuleChangeRepository {

    void appendAll(List<PrintRuleChange> changes);
}
