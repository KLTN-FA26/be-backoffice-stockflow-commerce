package com.stockflow.product.spi;

import java.util.Collection;
import java.util.Map;

/**
 * How many customers' designs use each print method (design-3d-print plan §3.5 "two-way links", §10 V11): the admin
 * screen shows them beside a method, so whoever edits or switches it off sees whose work it touches. Implemented by
 * {@code design}, which stores the method a design chose by its code; see the package documentation for why the
 * interface lives here. Nothing is refused on these numbers: they inform.
 */
public interface PrintMethodDesigns {

    /**
     * @param designs       the designs, of any status but archived, that chose the method
     * @param pendingReview of those, the ones waiting for review, by Sales or by the coordinator: an edit of the
     *                      method's rule sends them back to be exported again (plan §3.4)
     */
    record Usage(long designs, long pendingReview) {
    }

    /**
     * The usage of each of {@code methodCodes}, in one query. A method no design uses is absent; empty in, empty out.
     */
    Map<String, Usage> countByMethod(Collection<String> methodCodes);
}
