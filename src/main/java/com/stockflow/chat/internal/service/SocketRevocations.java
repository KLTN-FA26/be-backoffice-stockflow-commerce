package com.stockflow.chat.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.websocket.StaffSocketSessions;
import com.stockflow.contracts.CustomerSalesOwnerChanged;
import com.stockflow.identity.api.StaffCovers;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Takes the socket away from the staff who stopped reading a customer's conversations (role screens §C-7, QUYET-DINH
 * A5). A STOMP subscription is checked once, at SUBSCRIBE; closing the socket ({@link StaffSocketSessions#closeAll},
 * 4001 {@code access-changed}) makes the client reconnect and every subscription be checked again against the access
 * as it is now ({@link ChatAccess}).
 *
 * <ul>
 *   <li>When a customer changes hands, the former owner and the former owner's cover in force today lose the
 *       customer: their sockets are closed once the change committed ({@link #on}). Any customer they still read
 *       they subscribe to again.</li>
 *   <li>When the chat moves the customer's open conversations to the new owner ({@link ConversationReassignment}), the
 *       agents it took them from lose them too: their sockets are closed after that commit ({@link #afterCommit}).
 *       The two listeners run on their own, in either order: a former owner who reconnected between the owner change
 *       and the move - still the agent of the open conversations then, so allowed to subscribe - is closed again
 *       once the move is in.</li>
 * </ul>
 *
 * <p>A cover that simply ends, or a conversation handed to someone else, announces nothing: those sockets go at their
 * token's expiry at the latest ({@link StaffSocketSessions#TOKEN_EXPIRED}).</p>
 */
@Component
public class SocketRevocations {

    private final StaffSocketSessions sockets;
    private final StaffCovers covers;
    private final Clock clock;

    SocketRevocations(StaffSocketSessions sockets, StaffCovers covers, Clock clock) {
        this.sockets = sockets;
        this.covers = covers;
        this.clock = clock;
    }

    /**
     * The customer's former owner, and their cover in force today, lose its conversations: their sockets are closed.
     * After the change committed, in a transaction of its own ({@link ApplicationModuleListener}); closing a socket
     * that is gone does nothing, so a redelivery is harmless.
     */
    @ApplicationModuleListener
    public void on(CustomerSalesOwnerChanged changed) {
        UUID former = changed.fromUserId();
        if (former == null || former.equals(changed.toUserId())) {
            return;
        }
        String why = "customer " + changed.customerId() + " moved to another Sales owner";
        sockets.closeAll(former, why);
        StaffCovers.ActiveCover cover = covers.activeCovers(List.of(former), BusinessCalendar.date(clock.instant()))
                .get(former);
        if (cover != null && !cover.coverUserId().equals(changed.toUserId())) {
            sockets.closeAll(cover.coverUserId(), why + " (the former owner's cover)");
        }
    }

    /**
     * Closes the sockets of {@code userIds} once the current transaction commits (at once when there is none): what
     * they lose is not lost before then, and a rollback loses nothing.
     */
    public void afterCommit(Collection<UUID> userIds, String reason) {
        Set<UUID> who = userIds.stream().filter(Objects::nonNull).collect(Collectors.toSet());
        if (who.isEmpty()) {
            return;
        }
        Runnable close = () -> who.forEach(user -> sockets.closeAll(user, reason));
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    close.run();
                }
            });
        } else {
            close.run();
        }
    }
}
