package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.contracts.CustomerChatReplied;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.UUID;

/**
 * Who the chat tells, outside the conversation itself, through the bell ({@code notification :: api}):
 * <ul>
 *   <li><b>the customer</b>, when Sales answer while no chat of theirs is open (16 §4.1 step 3, edge case "khách rời
 *       trang giữa chừng") - at most once per conversation per {@link ChatProperties#customerNoticePeriod}, however
 *       many replies come in it: the inbox's dedupe key names the period. The first notice of a period also asks the
 *       notification module to e-mail them ({@link CustomerChatReplied}), sent only where customer mail is on;</li>
 *   <li><b>the chat supervisors and the assigned agent</b> (CHAT-HOP-DONG D10 B11: the agent was never told, F27),
 *       when a first answer is late (BR-09), once per conversation; and when a conversation is not resolved by its
 *       resolution target, once per run of its clock (a reopened conversation's new clock may alert again: the dedupe
 *       key names the due time). The agent's copy has its own key ({@code :agent}), so a supervisor who is also the
 *       agent is told once each way.</li>
 * </ul>
 * The staff's other chat bells (a conversation given, escalated, an internal question...) are
 * {@link ChatStaffNotices}'s.
 * Every notice is posted in the caller's transaction: a reply rolled back tells nobody. Titles and bodies are the
 * system's own words - never what anyone typed, which the bell would show to someone else.
 */
@Component
public class ChatNotifier {

    /**
     * Where each app opens a conversation: the storefront's page is {@code /chat/{id}}, the back office's
     * {@code /admin/chat/{id}}. The API path {@code /chat/conversations/{id}} is neither, and both bells led to a 404.
     */
    static final String CUSTOMER_LINK = "/chat/";
    static final String STAFF_LINK = "/admin/chat/";

    private static final String ANSWERS_ESCALATIONS = ChatCallers.SUPERVISION + ":UPDATE";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy");

    private final Inbox inbox;
    private final IdentityService identity;
    private final ChatPresence presence;
    private final ApplicationEventPublisher events;
    private final ChatProperties properties;

    public ChatNotifier(Inbox inbox, IdentityService identity, ChatPresence presence,
                        ApplicationEventPublisher events, ChatProperties properties) {
        this.inbox = inbox;
        this.identity = identity;
        this.presence = presence;
        this.events = events;
        this.properties = properties;
    }

    /**
     * Sales said something to the customer: tell them, unless a chat of theirs is open now.
     *
     * @param customerAccounts the customer's portal account(s); none means nobody to tell
     */
    public void salesReplied(Conversation c, List<UUID> customerAccounts, Instant at) {
        List<UUID> away = customerAccounts.stream().filter(user -> !presence.isCustomerOnline(user)).toList();
        if (away.isEmpty()) {
            return;
        }
        Instant period = periodOf(at);
        ResourceBundle m = bundle();
        int told = inbox.post(away, new InboxMessage("CHAT", InboxSeverity.INFO, m.getString("inbox.chat.reply.title"),
                m.getString("inbox.chat.reply.body"), CUSTOMER_LINK + c.id(), "CHAT_CONVERSATION",
                c.id().toString(), "chat-reply:" + c.id() + ":" + period.getEpochSecond()));
        if (told > 0) {
            events.publishEvent(new CustomerChatReplied(c.id(), c.customerId(), period, at));
        }
    }

    /**
     * The first answer of {@code c} is late: the chat supervisors and its agent hear of it, once (the job marks it
     * told).
     */
    public void firstResponseOverdue(Conversation c) {
        List<UUID> supervisors = identity.notificationRecipientsHolding(ANSWERS_ESCALATIONS, null).stream()
                .map(StaffContact::userId).toList();
        ResourceBundle m = bundle();
        String due = c.firstResponseDueAt() == null ? "" : TIME.withZone(ZoneId.of(properties.businessZone()))
                .format(c.firstResponseDueAt());
        String key = "chat-first-response-overdue:" + c.id();
        slaAlert(supervisors, c, m.getString("inbox.chat.overdue.title"),
                m.getString("inbox.chat.overdue.body").formatted(due), key);
        agentAlert(c, m.getString("inbox.chat.overdue.title"), m.getString("inbox.chat.overdue.body").formatted(due),
                key);
    }

    private void slaAlert(List<UUID> to, Conversation c, String title, String body, String key) {
        if (!to.isEmpty()) {
            inbox.post(to, new InboxMessage("CHAT_SLA", InboxSeverity.WARN, title, body, STAFF_LINK + c.id(),
                    "CHAT_CONVERSATION", c.id().toString(), key));
        }
    }

    /** D10 B11: the agent on the conversation hears of its SLA alert too, under the alert's key plus their id. */
    private void agentAlert(Conversation c, String title, String body, String key) {
        UUID agent = c.assignedAgentId();
        if (agent != null) {
            slaAlert(List.of(agent), c, title, body, key + ":" + agent);
        }
    }

    /** {@code c} is not resolved by its target: the chat supervisors and its agent hear of it, once per due time. */
    public void resolutionOverdue(Conversation c) {
        if (c.resolutionDueAt() == null) {
            return;
        }
        List<UUID> supervisors = identity.notificationRecipientsHolding(ANSWERS_ESCALATIONS, null).stream()
                .map(StaffContact::userId).toList();
        ResourceBundle m = bundle();
        String due = TIME.withZone(ZoneId.of(properties.businessZone())).format(c.resolutionDueAt());
        String title = m.getString("inbox.chat.resolution-overdue.title");
        String body = m.getString("inbox.chat.resolution-overdue.body").formatted(due);
        String key = "chat-resolution-overdue:" + c.id() + ":" + c.resolutionDueAt().getEpochSecond();
        slaAlert(supervisors, c, title, body, key);
        agentAlert(c, title, body, key);
    }

    /** The start of the notice period {@code at} falls in: periods are counted from the epoch, so all agree on them. */
    Instant periodOf(Instant at) {
        Duration period = properties.customerNoticePeriod();
        long seconds = period.getSeconds();
        return Instant.ofEpochSecond(at.getEpochSecond() - Math.floorMod(at.getEpochSecond(), seconds));
    }

    private static ResourceBundle bundle() {
        return ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
    }
}
