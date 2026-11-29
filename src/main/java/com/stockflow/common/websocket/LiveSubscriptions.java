package com.stockflow.common.websocket;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * The subscriptions live on the open sockets, judged again when the access to what they carry narrows (role screens
 * §C-7 as the lead extended it: every narrowing of access cuts the live subscriptions of the people who no longer
 * read).
 *
 * <p>The broker never asks again after SUBSCRIBE. So the module that knows its access narrowed - the chat, when a
 * customer gets an owner, a conversation is handed on or ends, a cover ends - names the destinations concerned, and
 * {@link #recheck} judges each live subscription to them exactly as SUBSCRIBE judged it
 * ({@link StompAuthenticationInterceptor#wouldAllow}: the permissions resolved again, the owning module's
 * {@link StompDestinationPolicy} asked again). Each socket holding a subscription that would now be refused is closed
 * once ({@link StaffSocketSessions#ACCESS_CHANGED}); the client reconnects and subscribes again to what it still reads.
 * Nobody else is disturbed: a socket that never subscribed to those destinations, or still reads them, stays up - which
 * is what keeps a bulk transfer of a salesperson's customers from closing their socket once per customer.</p>
 *
 * <p>Why judge the subscribers rather than guess the losers from the change: who stops reading is not always named by
 * the change (a customer that gets its first owner narrows the access of every other salesperson who was reading it),
 * and the rule lives in one place - the policy - so a guess here could only drift from it.</p>
 *
 * <p>Called with the change committed, outside any transaction of the caller's or in one that sees the change: the
 * policies read the access as it is now. Each judgement may cost the policy a few statements; only the subscriptions to
 * the destinations named are judged.</p>
 */
@Component
public class LiveSubscriptions {

    private static final Logger log = LoggerFactory.getLogger(LiveSubscriptions.class);

    private final StaffSocketSessions sockets;
    private final StompAuthenticationInterceptor judge;

    public LiveSubscriptions(StaffSocketSessions sockets, StompAuthenticationInterceptor judge) {
        this.sockets = sockets;
        this.judge = judge;
    }

    /** The destinations with at least one live subscription that {@code destinations} accepts; an in-memory read. */
    public Set<String> destinations(Predicate<String> destinations) {
        return sockets.subscriptions(destinations).stream().map(StaffSocketSessions.Subscription::destination)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * Judges every live subscription to a destination {@code destinations} accepts again, and closes each socket that
     * holds one it would now refuse - once per socket, however many of its subscriptions are refused. Never throws.
     *
     * @param reason why, for the log
     * @return how many sockets were closed
     */
    public int recheck(Predicate<String> destinations, String reason) {
        Set<String> refused = new LinkedHashSet<>();
        for (StaffSocketSessions.Subscription subscription : sockets.subscriptions(destinations)) {
            if (refused.contains(subscription.sessionId())) {
                continue;
            }
            if (!judge.wouldAllow(subscription.principal(), subscription.destination())) {
                refused.add(subscription.sessionId());
            }
        }
        int closed = 0;
        for (String sessionId : refused) {
            if (sockets.closeSession(sessionId, reason)) {
                closed++;
            }
        }
        if (closed > 0) {
            log.info("Access narrowed ({}): closed {} socket(s)", reason, closed);
        }
        return closed;
    }
}
