/**
 * <b>Read models for warehouse KPIs, inventory and finance</b>
 *
 * <p>WBS 3.20 · database schema {@code reporting}</p>
 *
 * <p><b>May depend on:</b> order (the orders behind the rollups and the live status counts) and product (a SKU's
 * name, the customer who owns it); since the management reports (2026-11-14 plan, BE2) also payment (receivables
 * aged by due date), customer (who they are, their credit), inventory (the stock ledger's totals) and warehouse (the
 * warehouses' names); since the warehouse floor dashboard also fulfillment and procurement (what waits on the floor,
 * read through their floor queries), and inventory's; since the finance screens (owner decision 2026-12-05) also
 * invoicing (the revenue and the counts of its invoices). No module depends on reporting, so none of these
 * can make a cycle. It listens to {@code OrderPlaced} and {@code OrderCancelled} from {@code contracts}. Plus
 * {@code common} and {@code contracts}, which are available to every module.</p>
 *
 * <p>The module has two packages and the split is the whole point:</p>
 * <ul>
 *   <li>{@code api} — the public API, exposed as a named interface. This is all any other module
 *       may import, which is why a dependency on this module is written {@code "reporting :: api"}.</li>
 *   <li>{@code internal} — everything else, invisible to other modules. The compiler will not stop
 *       you reaching in; {@code ModularityTest} will.</li>
 * </ul>
 */
@org.springframework.modulith.ApplicationModule(allowedDependencies = {"order :: api", "product :: api",
        "payment :: api", "customer :: api", "inventory :: api", "warehouse :: api",
        "fulfillment :: api", "procurement :: api", "invoicing :: api", "identity :: api"})
package com.stockflow.reporting;
