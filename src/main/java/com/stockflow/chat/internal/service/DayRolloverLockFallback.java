package com.stockflow.chat.internal.service;

import com.stockflow.common.lock.SchedulerLockFallback;
import com.stockflow.common.websocket.LiveSubscriptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The business day changed, and the recheck of the live chat subscriptions ({@link SocketRevocations#atDayRollover})
 * could not take its scheduler lock although no instance holds it: the lock store failed (review R2-3). Skipping the
 * recheck would let a cover that ended yesterday keep its subscriptions for another day, so this fails closed instead:
 * every staff socket that follows a conversation is closed unjudged (4001), in memory, without the database that just
 * failed. The clients reconnect and every SUBSCRIBE is judged on today's access. When another instance holds the lock
 * the recheck runs there and nothing happens here ({@link com.stockflow.common.lock.FallbackLockProvider}).
 */
@Component
class DayRolloverLockFallback implements SchedulerLockFallback {

    private static final Logger log = LoggerFactory.getLogger(DayRolloverLockFallback.class);

    private final LiveSubscriptions live;

    DayRolloverLockFallback(LiveSubscriptions live) {
        this.live = live;
    }

    @Override
    public String lockName() {
        return SocketRevocations.DAY_ROLLOVER_LOCK;
    }

    @Override
    public void lockUnavailable(RuntimeException cause) {
        log.warn("The day-rollover recheck of the chat sockets could not take its lock; failing closed", cause);
        live.closeFollowing(ChatTopics::isConversationTopic,
                "the business day changed (not judged: the scheduler lock store failed)");
    }
}
