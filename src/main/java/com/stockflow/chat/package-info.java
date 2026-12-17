/**
 * <b>Sales chat, conversation routing, assisted orders</b>
 *
 * <p>WBS 3.16 · database schema {@code chat}</p>
 *
 * <p><b>May depend on:</b> customer, order, design, identity, payment, product, invoicing, notification - each
 * through its {@code api} only: the customer, their Sales owner (who gets a conversation, who may claim or open one:
 * the sales-owner plan of 2026-11-28, 16 BR-12..BR-14) and their documents (a conversation's contexts, 16 BR-02, and the
 * customer panel beside a conversation), the documents' own operations its cards call (16 BR-03), the staff who answer
 * customers, and the bell that tells an offline customer of a reply, the supervisors and the agent of a late one, and the staff a conversation now waits for (CHAT-HOP-DONG D10). None of them depends on the chat, so no cycle. Plus
 * {@code common} and {@code contracts}, which are available to every module.</p>
 *
 * <p>The module has two packages and the split is the whole point:</p>
 * <ul>
 *   <li>{@code api} — the public API, exposed as a named interface. This is all any other module
 *       may import, which is why a dependency on this module is written {@code "chat :: api"}.</li>
 *   <li>{@code internal} — everything else, invisible to other modules. The compiler will not stop
 *       you reaching in; {@code ModularityTest} will.</li>
 * </ul>
 *
 * <p><b>Lock order</b> (CHAT-HOP-DONG §3.6), every path the same way round so no two of them deadlock:</p>
 * <pre>
 * open a conversation    : chat-open:&lt;customerId&gt; advisory lock (transaction-scoped) -&gt; the project's (or the
 *                          general) open conversation looked up, else opened -&gt; then as any conversation write.
 *                          Customer, Sales and cards alike (design §7.0: one open per project, one general); a write
 *                          that may bring an ended one back (the customer's message or file, a reopen) takes it
 *                          before the row too
 * move a message         : chat-open:&lt;customerId&gt; -&gt; the source conversation FOR UPDATE -&gt; the project's one
 * any conversation write : conversation FOR UPDATE -&gt; its internal_request rows FOR UPDATE (by id) -&gt; message / card
 *                          rows -&gt; read markers; customer, identity and order reads (plain) after the lock
 * merge                  : source and target conversations FOR UPDATE in ascending id -&gt; the source's open requests
 *                          (by id) -&gt; card rows
 * answer an internal     : read the request (plain) -&gt; its conversation FOR UPDATE -&gt; the request FOR UPDATE; if a
 * question               : merge moved it meanwhile, its new conversation is locked instead, once
 * card listeners         : chat-card:&lt;kind&gt;:&lt;documentId&gt; advisory lock (transaction-scoped; the D11 cards and
 *                          the direct-cancellation card) -&gt; chat-open:&lt;customerId&gt; (posting: the project's
 *                          conversation found or opened) -&gt; conversation FOR UPDATE (an order row is never locked
 *                          by the chat: order :: api reads)
 * a quote request's card : drawn again or answered by several listeners at once: where the card is (plain) -&gt; in a
 *                          transaction of its own, that conversation FOR UPDATE -&gt; the request and the card read
 *                          (plain) -&gt; the card written; one conversation at a time, nothing else held
 * snooze wake job        : one conversation at a time: FOR UPDATE, asked again whether it is due, woken
 * </pre>
 * <p>The order module's events the cards follow ({@code OrderCancellationRequestDecided},
 * {@code DeliveryFailureCaseChanged}) are published inside the order's own transactions, after its locks: its lock
 * order is unchanged.</p>
 */
@org.springframework.modulith.ApplicationModule(allowedDependencies = {"customer :: api", "order :: api", "design :: api",
        "identity :: api", "payment :: api", "product :: api", "invoicing :: api", "notification :: api"})
package com.stockflow.chat;
