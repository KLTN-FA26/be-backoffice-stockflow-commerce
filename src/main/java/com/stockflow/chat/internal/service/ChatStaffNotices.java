package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.InternalRequest;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.UUID;

/**
 * The staff's chat bells (CHAT-HOP-DONG D10, B1-B10 and B12; B11 is {@link ChatNotifier}'s): the people a conversation
 * now waits for are told on the bell, not only by a live socket they may not have open (F7, F8) - the agent a
 * conversation was given to, the agent whose customer wrote while they were away, the supervisor an escalation names,
 * the colleague asked an internal question and the one who asked it, a colleague mentioned in a note, the agent whose
 * reminder is due or whose conversation was merged away.
 *
 * <p>Every notice is posted through {@code notification :: api} {@link Inbox} in the caller's transaction (a write
 * rolled back tells nobody), deduplicated by the key D10 gives it, so a retried request or a redelivered event tells
 * nobody twice. Titles and bodies are the system's own words from the Vietnamese bundle, with the customer's
 * <b>code</b> - never their name (F29: the {@code InboxMessage} contract forbids names) - and staff display names,
 * which are system data. Nobody is told of what they did themselves.</p>
 */
@Component
public class ChatStaffNotices {

    static final String CATEGORY = "CHAT";
    static final String SOURCE = "CHAT_CONVERSATION";
    static final String REQUEST_SOURCE = "CHAT_INTERNAL_REQUEST";
    /** Where the back office opens an internal question (D4): the question's own page, never the conversation. */
    static final String REQUEST_LINK = "/admin/chat/requests/";

    private final Inbox inbox;
    private final CustomerService customers;
    private final AgentDirectory agents;
    private final ChatPresence presence;
    private final ChatProperties properties;

    public ChatStaffNotices(Inbox inbox, CustomerService customers, AgentDirectory agents, ChatPresence presence,
                            ChatProperties properties) {
        this.inbox = inbox;
        this.customers = customers;
        this.agents = agents;
        this.presence = presence;
        this.properties = properties;
    }

    /** B1: the conversation was given to its agent - routed, assigned, transferred, followed the owner, rerouted. */
    public void given(Conversation c, UUID by) {
        UUID agent = c.assignedAgentId();
        if (agent == null || agent.equals(by) || c.status().isEnded()) {
            return;
        }
        Instant at = c.snapshot().assignedAt();
        post(List.of(agent), InboxSeverity.INFO, "given", new Object[] {code(c)}, new Object[0], c,
                "chat-given:" + c.id() + ":" + agent + ":" + (at == null ? 0 : at.getEpochSecond()));
    }

    /**
     * B2: the customer wrote and the agent is away (D10 [OWNER] O8: not while online, the live badge tells them), at
     * most once per conversation per {@link ChatProperties#staffNoticePeriod}.
     */
    public void customerWrote(Conversation c, Instant at) {
        UUID agent = c.assignedAgentId();
        if (agent == null || (!properties.staffNoticeWhenOnline() && presence.isOnline(agent))) {
            return;
        }
        long seconds = properties.staffNoticePeriod().getSeconds();
        long period = at.getEpochSecond() - Math.floorMod(at.getEpochSecond(), seconds);
        post(List.of(agent), InboxSeverity.INFO, "customerWrote", new Object[] {code(c)}, new Object[0], c,
                "chat-customer-wrote:" + c.id() + ":" + period);
    }

    /** B3: the conversation was escalated to its named supervisor (D6). */
    public void escalated(Conversation c, UUID by) {
        UUID target = c.escalatedToId();
        if (target == null || target.equals(by) || c.escalatedAt() == null) {
            return;
        }
        post(List.of(target), InboxSeverity.WARN, "escalated", new Object[] {code(c)}, new Object[] {name(by)}, c,
                "chat-escalated:" + c.id() + ":" + c.escalatedAt().getEpochSecond());
    }

    /** B4: a supervisor took the conversation out of ESCALATED (to ACTIVE or RESOLVED): its agent hears of it. */
    public void escalationReturned(Conversation c, UUID by) {
        UUID agent = c.assignedAgentId();
        if (agent == null || agent.equals(by)) {
            return;
        }
        // The status as the back office names it (D1), never the raw constant.
        post(List.of(agent), InboxSeverity.INFO, "escalationReturned", new Object[] {code(c)},
                new Object[] {bundle().getString("chat.status." + c.status().name())}, c,
                "chat-escalation-returned:" + c.id() + ":" + c.statusChangedAt().getEpochSecond());
    }

    /** B5: a colleague is asked an internal question (D4), linked to the question's page. */
    public void asked(InternalRequest r, Conversation c) {
        postRequest(List.of(r.assigneeId()), "ireq", new Object[] {name(r.askedBy()), code(c)}, new Object[0], r, c,
                "chat-ireq:" + r.id(), REQUEST_LINK + r.id());
    }

    /** B6: the colleague answered: the asker reads it in the conversation. */
    public void answered(InternalRequest r, Conversation c) {
        if (r.askedBy().equals(r.answeredBy())) {
            return;
        }
        postRequest(List.of(r.askedBy()), "ireqAnswered", new Object[] {name(r.assigneeId()), code(c)}, new Object[0],
                r, c, "chat-ireq-answered:" + r.id(), ChatNotifier.STAFF_LINK + c.id());
    }

    /** B7: the question was withdrawn: the person asked need not answer it. */
    public void withdrawn(InternalRequest r, Conversation c) {
        if (r.assigneeId().equals(r.withdrawnBy())) {
            return;
        }
        String why = r.withdrawnReason() == null ? "" : bundle().getString("chat.withdrawnReason."
                + r.withdrawnReason().name());
        postRequest(List.of(r.assigneeId()), "ireqWithdrawn", new Object[0], new Object[] {code(c), why}, r, c,
                "chat-ireq-withdrawn:" + r.id(), REQUEST_LINK + r.id());
    }

    /** B8: colleagues mentioned in a note, the author left out (they read the conversation, QUYET-DINH A4). */
    public void mentioned(Conversation c, UUID messageId, UUID author, Collection<UUID> mentioned) {
        String code = code(c);
        String by = name(author);
        for (UUID user : mentioned) {
            if (user == null || user.equals(author)) {
                continue;
            }
            post(List.of(user), InboxSeverity.INFO, "mention", new Object[] {by, code}, new Object[0], c,
                    "chat-mention:" + messageId + ":" + user);
        }
    }

    /** B9: the agent's reminder is due (D8). */
    public void snoozeDue(Conversation c, UUID agent, Instant until) {
        if (agent == null) {
            return;
        }
        post(List.of(agent), InboxSeverity.INFO, "snooze", new Object[] {code(c)}, new Object[0], c,
                "chat-snooze:" + c.id() + ":" + until.getEpochSecond());
    }

    /**
     * B10: the source's agent, when they neither merged it nor have the target, learns where their conversation went.
     * Linked to the target, which they may not read: the link then answers 404 as any other.
     */
    public void merged(Conversation source, UUID sourceAgent, Conversation target, UUID by) {
        if (sourceAgent == null || sourceAgent.equals(by) || sourceAgent.equals(target.assignedAgentId())) {
            return;
        }
        post(List.of(sourceAgent), InboxSeverity.INFO, "merged", new Object[] {code(target)}, new Object[] {name(by)},
                target, "chat-merged:" + source.id());
    }

    /** B12: the customer reopened the conversation (the button, without a message): the agent it lands with. */
    public void reopened(Conversation c) {
        UUID agent = c.assignedAgentId();
        if (agent == null) {
            return;
        }
        post(List.of(agent), InboxSeverity.INFO, "reopened", new Object[] {code(c)}, new Object[0], c,
                "chat-reopened:" + c.id() + ":" + c.statusChangedAt().getEpochSecond());
    }

    /** The customer's code (D10, F29), never their name; "?" for a customer that is gone. */
    String code(Conversation c) {
        return customers.findById(c.customerId()).map(CustomerSummary::code).orElse("?");
    }

    private String name(UUID userId) {
        if (userId == null) {
            return "?";
        }
        return Objects.requireNonNullElse(agents.names(List.of(userId)).get(userId), "?");
    }

    private void post(List<UUID> to, InboxSeverity severity, String key, Object[] title, Object[] body,
                      Conversation c, String dedupe) {
        ResourceBundle m = bundle();
        inbox.post(to, new InboxMessage(CATEGORY, severity, m.getString("inbox.chat." + key + ".title")
                .formatted(title), m.getString("inbox.chat." + key + ".body").formatted(body),
                ChatNotifier.STAFF_LINK + c.id(), SOURCE, c.id().toString(), dedupe));
    }

    private void postRequest(List<UUID> to, String key, Object[] title, Object[] body, InternalRequest r,
                             Conversation c, String dedupe, String link) {
        ResourceBundle m = bundle();
        inbox.post(to, new InboxMessage(CATEGORY, InboxSeverity.INFO, m.getString("inbox.chat." + key + ".title")
                .formatted(title), m.getString("inbox.chat." + key + ".body").formatted(body), link, REQUEST_SOURCE,
                r.id().toString(), dedupe));
    }

    private static ResourceBundle bundle() {
        return ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
    }

    /** For tests: the period a customer's message falls in. */
    static long periodOf(Instant at, Duration period) {
        long seconds = period.getSeconds();
        return at.getEpochSecond() - Math.floorMod(at.getEpochSecond(), seconds);
    }
}
