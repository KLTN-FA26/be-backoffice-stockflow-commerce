package com.stockflow.contracts;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Published by the <b>order</b> module when a print sample round has waited for the customer's answer longer than the
 * reminder allows (owner decision 2026-12-03, D134; {@code stockflow.order.sample-reminder.after-days}, default 2): at
 * most once a day per round. The notification module reminds the customer - the bell and an e-mail with a link to the
 * storefront's print-sample page.
 *
 * <p>Facts only. Consumers receive it in-process; see {@code package-info.java} for the rules on changing this
 * contract.</p>
 *
 * @param remindedOn the business day of the reminder: with the round, what makes it once a day
 * @param daysWaiting whole days since the round was opened
 */
public record SampleRoundReminderDue(UUID roundId, UUID productionOrderId, String productionOrderCode, UUID customerId,
                                     int roundNo, Instant openedAt, int daysWaiting, LocalDate remindedOn) {
}
