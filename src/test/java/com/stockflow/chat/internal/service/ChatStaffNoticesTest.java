package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationStatus;
import com.stockflow.chat.internal.domain.InternalRequest;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The staff's chat bells (CHAT-HOP-DONG D10, B1-B12): who each goes to - never the person who did it - its dedupe key,
 * and that no title or body carries the customer's name (F29), only their code.
 */
class ChatStaffNoticesTest {

    private static final Instant T = Instant.parse("2026-12-02T03:00:00Z");
    private static final String NAME = "Cong ty Bao Bi Hoa Sen";
    private static final String TAX_CODE = "0312345678";
    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final UUID AGENT = UUID.randomUUID();
    private static final UUID SUPERVISOR = UUID.randomUUID();
    private static final UUID COLLEAGUE = UUID.randomUUID();

    private final Inbox inbox = mock(Inbox.class);
    private final CustomerService customers = mock(CustomerService.class);
    private final AgentDirectory agents = mock(AgentDirectory.class);
    private final ChatPresence presence = mock(ChatPresence.class);
    private final ChatProperties properties = mock(ChatProperties.class);
    private final List<Post> posts = new ArrayList<>();
    private ChatStaffNotices notices;

    private record Post(List<UUID> to, InboxMessage message) {
    }

    @BeforeEach
    void setUp() {
        when(customers.findById(CUSTOMER)).thenReturn(Optional.of(new CustomerSummary(CUSTOMER, UUID.randomUUID(),
                NAME, "a@b.vn", "0901234567", TAX_CODE, null, "ACTIVE", 0, T)));
        when(agents.names(anyCollection())).thenReturn(Map.of(AGENT, "Lan", SUPERVISOR, "Minh", COLLEAGUE, "Quan"));
        when(properties.staffNoticePeriod()).thenReturn(Duration.ofMinutes(15));
        when(inbox.post(anyCollection(), any())).thenAnswer(call -> {
            posts.add(new Post(List.copyOf((Collection<UUID>) call.getArgument(0)), call.getArgument(1)));
            return 1;
        });
        notices = new ChatStaffNotices(inbox, customers, agents, presence, properties);
    }

    private static Conversation active() {
        Conversation c = Conversation.open(UUID.randomUUID(), CUSTOMER, "Hoi gia", null,
                Actor.customer(UUID.randomUUID()), null, T, Conversation.Due.NONE, true);
        c.route(AGENT, T);
        c.acceptAgentMessage(Actor.agent(AGENT, false), T);
        return c;
    }

    private Post only() {
        assertThat(posts).hasSize(1);
        Post post = posts.get(0);
        assertThat(post.message().title() + post.message().body()).contains(TAX_CODE).doesNotContain(NAME);
        return post;
    }

    @Test
    @DisplayName("B1: the agent given the conversation, unless they took it themselves")
    void given() {
        Conversation c = active();
        notices.given(c, AGENT);
        assertThat(posts).isEmpty();
        notices.given(c, SUPERVISOR);
        Post post = only();
        assertThat(post.to()).containsExactly(AGENT);
        assertThat(post.message().dedupeKey()).startsWith("chat-given:" + c.id() + ":" + AGENT + ":");
        assertThat(post.message().link()).isEqualTo("/admin/chat/" + c.id());
    }

    @Test
    @DisplayName("B2: the customer wrote - the agent when away, once per period; not while online (O8)")
    void customerWrote() {
        Conversation c = active();
        when(presence.isOnline(AGENT)).thenReturn(true);
        notices.customerWrote(c, T);
        assertThat(posts).isEmpty();
        when(presence.isOnline(AGENT)).thenReturn(false);
        notices.customerWrote(c, T.plusSeconds(60));
        Post post = only();
        assertThat(post.to()).containsExactly(AGENT);
        assertThat(post.message().dedupeKey()).isEqualTo("chat-customer-wrote:" + c.id() + ":"
                + ChatStaffNotices.periodOf(T.plusSeconds(60), Duration.ofMinutes(15)));
    }

    @Test
    @DisplayName("B3/B4: the supervisor it was escalated to (WARN); its agent when it comes back")
    void escalation() {
        Conversation c = active();
        c.changeStatus(Actor.agent(AGENT, false), ConversationStatus.ESCALATED, "Giam gia", SUPERVISOR, T,
                Duration.ofDays(14), false);
        notices.escalated(c, AGENT);
        Post escalated = only();
        assertThat(escalated.to()).containsExactly(SUPERVISOR);
        assertThat(escalated.message().severity()).isEqualTo(InboxSeverity.WARN);
        assertThat(escalated.message().dedupeKey()).isEqualTo("chat-escalated:" + c.id() + ":" + T.getEpochSecond());
        posts.clear();
        c.changeStatus(Actor.agent(SUPERVISOR, true), ConversationStatus.ACTIVE, null, T.plusSeconds(5),
                Duration.ofDays(14));
        notices.escalationReturned(c, SUPERVISOR);
        Post returned = only();
        assertThat(returned.to()).containsExactly(AGENT);
        assertThat(returned.message().body()).as("the D1 label, never the raw status").contains("Đang trao đổi")
                .doesNotContain("ACTIVE");
    }

    @Test
    @DisplayName("B5/B6/B7: the person asked (to the question's page), the asker on the answer, the person asked on "
            + "a withdrawal")
    void internalQuestions() {
        Conversation c = active();
        InternalRequest r = InternalRequest.ask(UUID.randomUUID(), c.id(), AGENT, COLLEAGUE, null, "Cong no?", null, T);
        notices.asked(r, c);
        Post asked = only();
        assertThat(asked.to()).containsExactly(COLLEAGUE);
        assertThat(asked.message().link()).isEqualTo("/admin/chat/requests/" + r.id());
        assertThat(asked.message().title()).contains("Lan").doesNotContain("Cong no?");
        assertThat(asked.message().dedupeKey()).isEqualTo("chat-ireq:" + r.id());
        posts.clear();
        r.answer(COLLEAGUE, "Het no", UUID.randomUUID(), T);
        notices.answered(r, c);
        Post answered = only();
        assertThat(answered.to()).containsExactly(AGENT);
        assertThat(answered.message().title() + answered.message().body()).doesNotContain("Het no");
        assertThat(answered.message().dedupeKey()).isEqualTo("chat-ireq-answered:" + r.id());
        posts.clear();
        InternalRequest other = InternalRequest.ask(UUID.randomUUID(), c.id(), AGENT, COLLEAGUE, null, "Kho?", null, T);
        other.withdraw(AGENT, InternalRequest.WithdrawReason.BY_STAFF, T);
        notices.withdrawn(other, c);
        Post withdrawn = only();
        assertThat(withdrawn.to()).containsExactly(COLLEAGUE);
        assertThat(withdrawn.message().dedupeKey()).isEqualTo("chat-ireq-withdrawn:" + other.id());
    }

    @Test
    @DisplayName("B8: each colleague mentioned but the author; B9: the snoozer; B10: the source's agent unless they "
            + "merged it or have the target; B12: the agent it lands with")
    void theOthers() {
        Conversation c = active();
        UUID note = UUID.randomUUID();
        notices.mentioned(c, note, AGENT, Set.of(AGENT, COLLEAGUE));
        Post mention = only();
        assertThat(mention.to()).containsExactly(COLLEAGUE);
        assertThat(mention.message().dedupeKey()).isEqualTo("chat-mention:" + note + ":" + COLLEAGUE);
        posts.clear();

        notices.snoozeDue(c, AGENT, T);
        Post snooze = only();
        assertThat(snooze.to()).containsExactly(AGENT);
        assertThat(snooze.message().dedupeKey()).isEqualTo("chat-snooze:" + c.id() + ":" + T.getEpochSecond());
        posts.clear();

        Conversation target = active();
        notices.merged(c, AGENT, target, SUPERVISOR);
        assertThat(posts).as("the target is theirs too").isEmpty();
        Conversation othersTarget = Conversation.open(UUID.randomUUID(), CUSTOMER, null, null,
                Actor.customer(UUID.randomUUID()), null, T, Conversation.Due.NONE, true);
        othersTarget.route(COLLEAGUE, T);
        notices.merged(c, AGENT, othersTarget, AGENT);
        assertThat(posts).as("they merged it").isEmpty();
        notices.merged(c, AGENT, othersTarget, SUPERVISOR);
        Post merged = only();
        assertThat(merged.to()).containsExactly(AGENT);
        assertThat(merged.message().dedupeKey()).isEqualTo("chat-merged:" + c.id());
        posts.clear();

        notices.reopened(c);
        Post reopened = only();
        assertThat(reopened.to()).containsExactly(AGENT);
        assertThat(reopened.message().dedupeKey()).startsWith("chat-reopened:" + c.id() + ":");
    }

    @Test
    @DisplayName("B11: the SLA alerts reach the supervisors and the agent, the agent's under its own key")
    void slaAlertsReachTheAgent() {
        IdentityService identity = mock(IdentityService.class);
        when(identity.notificationRecipientsHolding(eq(ChatCallers.SUPERVISION + ":UPDATE"), isNull()))
                .thenReturn(List.of(new StaffContact(SUPERVISOR, "s@x.vn")));
        ChatProperties sla = mock(ChatProperties.class);
        when(sla.businessZone()).thenReturn("Asia/Ho_Chi_Minh");
        ChatNotifier notifier = new ChatNotifier(inbox, identity, presence, event -> { }, sla);
        Conversation c = Conversation.open(UUID.randomUUID(), CUSTOMER, null, null, Actor.customer(UUID.randomUUID()),
                null, T, new Conversation.Due(T.plusSeconds(60), T.plusSeconds(3600)), true);
        c.route(AGENT, T);
        notifier.firstResponseOverdue(c);
        notifier.resolutionOverdue(c);
        assertThat(posts).extracting(Post::to).containsExactly(List.of(SUPERVISOR), List.of(AGENT),
                List.of(SUPERVISOR), List.of(AGENT));
        assertThat(posts.get(1).message().dedupeKey()).isEqualTo("chat-first-response-overdue:" + c.id() + ":" + AGENT);
        assertThat(posts).allSatisfy(post -> assertThat(post.message().title() + post.message().body())
                .doesNotContain(NAME));
        verify(inbox, never()).post(eq(List.of()), any());
    }
}
