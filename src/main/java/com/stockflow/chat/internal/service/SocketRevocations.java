package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.websocket.LiveSubscriptions;
import com.stockflow.common.websocket.StaffSocketSessions;
import com.stockflow.contracts.CustomerSalesOwnerChanged;
import com.stockflow.contracts.StaffAccountDeactivated;
import com.stockflow.contracts.StaffAccountReactivated;
import com.stockflow.contracts.SignInSessionsEnded;
import com.stockflow.contracts.StaffCoverCancelled;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Takes the socket away from the staff who stopped reading a conversation (role screens §C-7, extended by the lead:
 * every narrowing of access cuts the live subscriptions of the people who no longer read; QUYET-DINH A1, A3, A5).
 *
 * <p>A STOMP subscription is checked at SUBSCRIBE. When the access to some conversations narrows, the live subscriptions
 * to their topics ({@code /topic/chat.conversations.{id}} and its {@code .staff} topic - the only chat destinations
 * that carry a conversation's content to more than one person) are judged again by the same rule
 * ({@link LiveSubscriptions#recheck}, which asks {@code ChatStompPolicy} - {@link ChatAccess#mayRead}), and each socket
 * that holds one the reader may no longer have is closed (4001 {@code access-changed}); the client reconnects and
 * subscribes again to what it still reads. The other two carry nothing to judge: the queue topic says only that a
 * conversation changed, and a person's own queue is sent only what they read at the moment it is sent
 * ({@link ConversationWriter}).</p>
 *
 * <p>Judging the subscribers, rather than guessing the losers from the change, is what covers the cases a change does
 * not name: a customer with no working owner is every salesperson's to read (A3), so when it gets one every other
 * salesperson following it loses it - and the change names only the new owner. Narrowings and how they are caught:</p>
 * <ul>
 *   <li>a customer's Sales owner changes, from someone or from nobody ({@link #on(CustomerSalesOwnerChanged)}): the
 *       customer's conversations;</li>
 *   <li>a conversation changes hands - handed on or back, claimed, moved with the customer, sent back to the queue,
 *       rerouted when reopened - or ends ({@link #afterCommit}, from {@link ConversationWriter#changed}): that
 *       conversation, once the change committed;</li>
 *   <li>a cover reaches its last day: nothing announces a date, so every conversation is judged again at the
 *       business-day rollover ({@link #atDayRollover}) - a cover that ended yesterday keeps no subscription into
 *       today; a cover cancelled by hand ({@link #on(StaffCoverCancelled)}) and an account that works as a
 *       salesperson again, making its customers owned once more ({@link #on(StaffAccountReactivated)}): every
 *       conversation, at once;</li>
 *   <li>an account locked, disabled or no longer Sales ({@link #on(StaffAccountDeactivated)}): its sockets, all of
 *       them - its access ended altogether;</li>
 *   <li>sign-in sessions of an account ended - a logout, a role given or taken, a password reset, a lock
 *       ({@link #on(SignInSessionsEnded)}): every subscription of its sockets, judged with the socket's own session
 *       (the judgement asks whether it is still live).</li>
 * </ul>
 *
 * <p>A judgement that cannot run - the access cannot be read - fails closed: the sockets following what it was about
 * are closed unjudged (review finding N-2).</p>
 *
 * <p>Only a socket holding a subscription that is now refused is closed, and only once per judgement: a bulk transfer
 * of a salesperson's customers closes their socket at most once for the conversations they were following, and not
 * at all when they were following none. A grant removed from a <i>role</i> in the matrix (a permission unticked, not a
 * role taken from a person) announces nothing and ends no session: those subscriptions go at the next day rollover,
 * or at their token's expiry ({@link StaffSocketSessions#TOKEN_EXPIRED}), whichever comes first.</p>
 */
@Component
public class SocketRevocations {

    private static final Logger log = LoggerFactory.getLogger(SocketRevocations.class);

    private final LiveSubscriptions live;
    private final StaffSocketSessions sockets;
    private final ConversationRepository conversations;
    /**
     * A read-only transaction of its own, for a judgement made after the caller's transaction committed: the policies
     * read the database, and the committed transaction's resources are still bound to the thread then.
     */
    private final TransactionTemplate fresh;

    SocketRevocations(LiveSubscriptions live, StaffSocketSessions sockets, ConversationRepository conversations,
                      PlatformTransactionManager transactions) {
        this.live = live;
        this.sockets = sockets;
        this.conversations = conversations;
        this.fresh = new TransactionTemplate(transactions);
        this.fresh.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.fresh.setReadOnly(true);
    }

    /**
     * The customer's owner changed, maybe from nobody: whoever follows one of its conversations and no longer reads it
     * - the former owner, their cover, every other salesperson when the customer had no working owner - loses the
     * socket. After the change committed, in a transaction of its own ({@link ApplicationModuleListener}); a
     * redelivery judges again and finds nothing more to close.
     */
    @ApplicationModuleListener
    public void on(CustomerSalesOwnerChanged changed) {
        recheckCustomer(changed.customerId(), "customer " + changed.customerId() + " got a new Sales owner");
    }

    /** A cover cancelled by hand: its stand-in stops reading the absent person's customers now. */
    @ApplicationModuleListener
    public void on(StaffCoverCancelled cancelled) {
        live.recheck(ChatTopics::isConversationTopic, "cover " + cancelled.coverId() + " was cancelled");
    }

    /**
     * An account works as a salesperson again: the customers it still owns are no longer everyone's to read (A3).
     */
    @ApplicationModuleListener
    public void on(StaffAccountReactivated reactivated) {
        live.recheck(ChatTopics::isConversationTopic, "account " + reactivated.userId() + " works as Sales again");
    }

    /**
     * Sign-in sessions of an account ended - a logout, "sign out the others", a password reset, a role given or taken,
     * a lock (review finding N-3): every live subscription of its sockets is judged again, and the judgement asks
     * whether the socket's own session is still live, so the sockets of an ended session go and one kept stays.
     */
    @ApplicationModuleListener
    public void on(SignInSessionsEnded ended) {
        live.recheckAccount(ended.userId(), "sessions of account " + ended.userId() + " ended");
    }

    /** An account stopped working (as a salesperson): every socket of it goes, whatever it followed. */
    @ApplicationModuleListener
    public void on(StaffAccountDeactivated deactivated) {
        sockets.closeAll(deactivated.userId(), "account " + deactivated.userId() + " stopped working ("
                + deactivated.status() + ")");
    }

    /**
     * The business day changed: a cover whose last day was yesterday stops (ownership and covers are judged on the
     * business day, {@link BusinessCalendar}). Every live conversation subscription is judged again, so the stand-in
     * keeps none into the new day. Public, as every scheduled method must be to be advised.
     */
    @Scheduled(cron = "${stockflow.chat.socket-recheck-cron:0 0 0 * * *}", zone = BusinessCalendar.ZONE_NAME)
    @SchedulerLock(name = "chat.recheckSocketsAtDayRollover", lockAtMostFor = "PT5M")
    public void atDayRollover() {
        run(ChatTopics::isConversationTopic, "the business day changed");
    }

    /**
     * Judges the live subscriptions to conversation {@code conversationId}'s topics again once the current transaction
     * commits (at once when there is none): its agent changed or it ended, and someone following it may no longer read
     * it. A rollback judges nothing. Never throws into the commit.
     */
    public void afterCommit(UUID conversationId, String reason) {
        Predicate<String> topics = destination -> ChatTopics.conversationOf(destination).filter(conversationId::equals)
                .isPresent();
        Runnable judge = () -> run(topics, reason);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    judge.run();
                }
            });
        } else {
            judge.run();
        }
    }

    /**
     * The subscriptions to the conversations of {@code customerId} judged again: the conversations followed right now
     * are read (few), and those of the customer judged. In the caller's transaction, which sees the change.
     */
    private void recheckCustomer(UUID customerId, String reason) {
        Set<UUID> followed = live.destinations(ChatTopics::isConversationTopic).stream()
                .map(ChatTopics::conversationOf).flatMap(Optional::stream).collect(Collectors.toSet());
        if (followed.isEmpty()) {
            return;
        }
        Set<UUID> theirs;
        try {
            theirs = conversations.findAllById(followed).stream()
                    .filter(c -> c.customerId().equals(customerId)).map(Conversation::id).collect(Collectors.toSet());
        } catch (RuntimeException failed) {
            // Which of them are the customer's cannot be told: every followed conversation is cut (N-2).
            log.warn("Conversations of customer {} could not be read; failing closed", customerId, failed);
            live.closeFollowing(ChatTopics::isConversationTopic, reason + " (not judged)");
            return;
        }
        if (!theirs.isEmpty()) {
            live.recheck(destination -> ChatTopics.conversationOf(destination).filter(theirs::contains).isPresent(),
                    reason);
        }
    }

    /**
     * Judges in a transaction of its own, only when someone follows one of the destinations. When the judgement
     * cannot run - no connection to be had, the transaction refused - it fails closed (review finding N-2): every
     * socket following those destinations is closed and judged again when it subscribes. A dropped push costs a
     * client a refetch; a dropped judgement would leave a reader who lost the conversation on it.
     */
    private void run(Predicate<String> destinations, String reason) {
        if (live.destinations(destinations).isEmpty()) {
            return;
        }
        try {
            fresh.executeWithoutResult(status -> live.recheck(destinations, reason));
        } catch (RuntimeException failed) {
            log.warn("Live chat subscriptions could not be judged again ({}); failing closed", reason, failed);
            live.closeFollowing(destinations, reason + " (not judged)");
        }
    }
}
