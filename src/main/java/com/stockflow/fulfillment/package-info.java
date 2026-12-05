/**
 * <b>Picking, packing, shipping, proof of delivery</b>
 *
 * <p>WBS 3.7 + 3.8 + 3.9 · database schema {@code fulfillment}</p>
 *
 * <p><b>May depend on:</b> order, inventory, warehouse, identity, customer (only to find the signed-in customer
 * whose order's vehicles the portal shows, 3-6; no longer design: the warehouse checks no design,
 * kltn-docs 08 §1), payment, product (only the names of the SKUs a delivery note prints; product depends on inventory
 * and identity alone, so there is no cycle). Plus {@code common} and {@code contracts}, which are
 * available to every module. From inventory it uses two named interfaces: {@code api}, and
 * {@code consumption} — the narrow one that deducts picked stock, books put-backs and moves cartons into and out of
 * a staging area, in the pick line's own transaction (SCRUM-275, team plan 4C-5). No other module may use
 * {@code consumption}. It implements inventory's {@code spi}: which consumed cartons are picked for an order and not
 * handed over yet, asked when an LPN label is printed again (kltn-docs 03 §4.1 step 4). From order it uses {@code api}, and implements {@code spi}: which units of an order are labelled
 * and not handed over, asked when Sales closes the rest of an order (WF4-CLOSE-REST, 2026-11-13). Vehicles are booked
 * outside the system and declared by hand (decisions 2026-12-02, 04/12/2026: no carrier is named, the system makes the
 * waybill number): the module calls no one and hears from none.</p>
 *
 * <p>The module has two packages and the split is the whole point:</p>
 * <ul>
 *   <li>{@code api} — the public API, exposed as a named interface. This is all any other module
 *       may import, which is why a dependency on this module is written {@code "fulfillment :: api"}.</li>
 *   <li>{@code internal} — everything else, invisible to other modules. The compiler will not stop
 *       you reaching in; {@code ModularityTest} will.</li>
 * </ul>
 */
@org.springframework.modulith.ApplicationModule(allowedDependencies = {"order :: api", "order :: spi", "inventory :: api",
        "inventory :: consumption", "inventory :: spi", "warehouse :: api", "identity :: api", "customer :: api", "payment :: api",
        "product :: api"})
package com.stockflow.fulfillment;
