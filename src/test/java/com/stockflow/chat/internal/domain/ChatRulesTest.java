package com.stockflow.chat.internal.domain;

import com.stockflow.common.domain.BusinessHours;
import com.stockflow.common.error.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.EnumSet;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The pure rules of package 3 (kltn-docs 16): business hours, masking (BR-08), the VietQR payload (BR-06), the
 * first-response alert once (BR-09), CSAT once, the edit window, and saved replies' variables.
 */
class ChatRulesTest {

    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final BusinessHours HOURS = new BusinessHours(VN, EnumSet.range(DayOfWeek.MONDAY,
            DayOfWeek.SATURDAY), LocalTime.of(8, 0), LocalTime.of(17, 30));
    private static final UUID AGENT_ID = UUID.randomUUID();
    private static final Actor AGENT = Actor.agent(AGENT_ID, false);
    private static final Actor PORTAL = Actor.customer(UUID.randomUUID());

    private static Instant at(int year, int month, int day, int hour, int minute) {
        return ZonedDateTime.of(year, month, day, hour, minute, 0, 0, VN).toInstant();
    }

    @Test
    @DisplayName("16 §4.1 step 3: 15 working minutes - asked on Saturday 17:25, due on Monday 08:10")
    void businessHours() {
        Instant saturdayLate = at(2026, 11, 14, 17, 25);
        assertThat(HOURS.plus(saturdayLate, Duration.ofMinutes(15))).isEqualTo(at(2026, 11, 16, 8, 10));
        assertThat(HOURS.plus(at(2026, 11, 13, 10, 0), Duration.ofMinutes(15))).isEqualTo(at(2026, 11, 13, 10, 15));
        assertThat(HOURS.plus(at(2026, 11, 15, 12, 0), Duration.ofMinutes(15))).as("Sunday").isEqualTo(
                at(2026, 11, 16, 8, 15));
        assertThat(HOURS.isOpenAt(at(2026, 11, 15, 10, 0))).isFalse();
        assertThat(HOURS.nextOpening(at(2026, 11, 13, 20, 0))).isEqualTo(at(2026, 11, 14, 8, 0));
        assertThat(HOURS.between(saturdayLate, at(2026, 11, 16, 8, 10))).isEqualTo(Duration.ofMinutes(15));
    }

    @Test
    @DisplayName("BR-08: card numbers (Luhn), CVV, passwords and OTPs are masked; document numbers and phones are not")
    void masking() {
        assertThat(SensitiveData.mask("so the 4111-1111-1111-1111 nhe")).isEqualTo("so the ****-****-****-1111 nhe");
        assertThat(SensitiveData.mask("4111111111111112")).as("fails Luhn").isEqualTo("4111111111111112");
        assertThat(SensitiveData.mask("don SO-20991231-000001, sdt 0901234567"))
                .isEqualTo("don SO-20991231-000001, sdt 0901234567");
        assertThat(SensitiveData.mask("CVV 123")).isEqualTo("CVV ***");
        assertThat(SensitiveData.mask("mật khẩu là Abc@123")).isEqualTo("mật khẩu là ********");
        assertThat(SensitiveData.mask("password: hunter2")).isEqualTo("password: ********");
        assertThat(SensitiveData.mask("OTP: 123456")).isEqualTo("OTP: ********");
        assertThat(SensitiveData.mask("passport ok, mkt team")).isEqualTo("passport ok, mkt team");
        ChatMessage text = ChatMessage.text(UUID.randomUUID(), UUID.randomUUID(), 1, PORTAL,
                "the 4111 1111 1111 1111", null, null, Instant.now());
        assertThat(text.body()).isEqualTo("the **** **** **** 1111");
        assertThat(text.sameText("the 4111 1111 1111 1111")).as("a retried send is still the same").isTrue();
    }

    @Test
    @DisplayName("BR-09: a late first answer alerts once; an answered conversation never")
    void firstResponseAlertOnce() {
        Instant t0 = Instant.parse("2026-11-13T03:00:00Z");
        Conversation c = Conversation.open(UUID.randomUUID(), UUID.randomUUID(), null, null, PORTAL, null, t0,
                t0.plusSeconds(900));
        c.route(AGENT_ID, t0);
        assertThat(c.alertFirstResponseOverdue(t0.plusSeconds(60))).isFalse();
        assertThat(c.alertFirstResponseOverdue(t0.plusSeconds(1000))).isTrue();
        assertThat(c.alertFirstResponseOverdue(t0.plusSeconds(2000))).isFalse();
        assertThat(c.pullLog()).extracting(LogEntry::type).containsOnlyOnce(ConversationEventType.FIRST_RESPONSE_OVERDUE);

        Conversation quiet = Conversation.open(UUID.randomUUID(), UUID.randomUUID(), null, null, Actor.system(), null,
                t0, (Instant) null);
        assertThat(quiet.alertFirstResponseOverdue(t0.plusSeconds(100_000))).as("no clock: nobody asked").isFalse();
        quiet.acceptCustomerMessage(PORTAL, t0, t0.plusSeconds(900));
        assertThat(quiet.firstResponseDueAt()).as("the customer's word starts it").isEqualTo(t0.plusSeconds(900));
    }

    @Test
    @DisplayName("BR-09: resolution due 2 working days on - Saturday 17:00 -> Tuesday 17:00; alerts once, not before, "
            + "never once resolved; a reopen starts the clock again")
    void resolutionAlertOnce() {
        assertThat(HOURS.plusWorkingDays(at(2026, 11, 14, 17, 0), 2)).isEqualTo(at(2026, 11, 17, 17, 0));
        assertThat(HOURS.plusWorkingDays(at(2026, 11, 16, 10, 0), 2)).as("Monday").isEqualTo(at(2026, 11, 18, 10, 0));
        assertThat(HOURS.plusWorkingDays(at(2026, 11, 15, 12, 0), 2)).as("Sunday: from Monday's opening")
                .isEqualTo(at(2026, 11, 17, 17, 30));

        Instant t0 = at(2026, 11, 14, 17, 0);
        Instant due = HOURS.plusWorkingDays(t0, 2);
        Conversation c = Conversation.open(UUID.randomUUID(), UUID.randomUUID(), null, null, PORTAL, null, t0,
                new Conversation.Due(t0.plusSeconds(900), due));
        c.route(AGENT_ID, t0);
        c.acceptAgentMessage(AGENT, t0.plusSeconds(60));
        assertThat(c.alertResolutionOverdue(at(2026, 11, 17, 16, 59))).as("not before the target").isFalse();
        assertThat(c.alertResolutionOverdue(at(2026, 11, 17, 17, 1))).isTrue();
        assertThat(c.alertResolutionOverdue(at(2026, 11, 17, 18, 0))).isFalse();
        assertThat(c.pullLog()).extracting(LogEntry::type).containsOnlyOnce(ConversationEventType.RESOLUTION_OVERDUE);

        Instant resolvedAt = at(2026, 11, 17, 18, 0);
        c.changeStatus(AGENT, ConversationStatus.RESOLVED, null, resolvedAt, Duration.ofDays(14));
        assertThat(c.resolutionOverdueAt(at(2026, 11, 20, 10, 0))).as("resolved: nothing is late").isFalse();
        Instant back = at(2026, 11, 18, 9, 0);
        c.acceptCustomerMessage(PORTAL, back, new Conversation.Due(back.plusSeconds(900),
                HOURS.plusWorkingDays(back, 2)));
        assertThat(c.status()).isEqualTo(ConversationStatus.REOPENED);
        assertThat(c.resolutionDueAt()).as("a new question to resolve").isEqualTo(at(2026, 11, 20, 9, 0));
        assertThat(c.alertResolutionOverdue(at(2026, 11, 20, 9, 1))).as("the new clock alerts again").isTrue();
    }

    @Test
    @DisplayName("CSAT: 1-5, once, while resolved")
    void csatOnce() {
        Instant t0 = Instant.parse("2026-11-13T03:00:00Z");
        Conversation c = Conversation.open(UUID.randomUUID(), UUID.randomUUID(), null, null, PORTAL, null, t0,
                Duration.ofMinutes(15));
        c.route(AGENT_ID, t0);
        c.acceptAgentMessage(AGENT, t0);
        assertThatThrownBy(() -> c.rate(PORTAL, 5, null, t0)).isInstanceOf(BusinessException.class)
                .hasMessageContaining("rated");
        c.changeStatus(AGENT, ConversationStatus.RESOLVED, null, t0, Duration.ofDays(14));
        assertThatThrownBy(() -> c.rate(PORTAL, 6, null, t0)).isInstanceOf(BusinessException.class);
        c.rate(PORTAL, 4, " Nhanh ", t0);
        assertThat(c.csatScore()).isEqualTo(4);
        assertThat(c.csatComment()).isEqualTo("Nhanh");
        assertThatThrownBy(() -> c.rate(PORTAL, 5, null, t0)).isInstanceOf(BusinessException.class)
                .hasMessageContaining("already");
    }

    @Test
    @DisplayName("Edit window: the author, 5 minutes, text or note; a card never")
    void editWindow() {
        Instant sent = Instant.parse("2026-11-13T03:00:00Z");
        Duration window = Duration.ofMinutes(5);
        ChatMessage text = ChatMessage.text(UUID.randomUUID(), UUID.randomUUID(), 1, PORTAL, "500 thung", null, null,
                sent);
        assertThat(text.edit(PORTAL, "600 thung", sent.plusSeconds(60), window).body()).isEqualTo("600 thung");
        assertThatThrownBy(() -> text.edit(PORTAL, "700", sent.plusSeconds(301), window))
                .isInstanceOf(BusinessException.class).hasMessageContaining("passed");
        assertThatThrownBy(() -> text.delete(AGENT, sent.plusSeconds(10), window))
                .isInstanceOf(BusinessException.class);
        assertThat(text.delete(PORTAL, sent.plusSeconds(10), window).deletedAt()).isNotNull();
        ChatMessage card = ChatMessage.card(UUID.randomUUID(), UUID.randomUUID(), 2, Actor.system(), CardKind.QUOTE,
                "{}", null, null, sent);
        assertThatThrownBy(() -> card.delete(Actor.system(), sent, window)).isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("Saved replies: known variables filled, an unknown one left as written; shared ones are the supervisor's")
    void cannedResponse() {
        CannedResponse reply = new CannedResponse(UUID.randomUUID(), null, "Bao gia", "Chao {customerName}, bao gia"
                + " {quoteCode} da gui. {orderCode}{other}", "bao-gia", null, null, 0);
        assertThat(reply.render(Map.of("customerName", "Cong ty A", "quoteCode", "QT-1")))
                .isEqualTo("Chao Cong ty A, bao gia QT-1 da gui. {other}");
        assertThatThrownBy(() -> reply.requireChangeableBy(AGENT)).isInstanceOf(BusinessException.class);
        reply.requireChangeableBy(Actor.agent(UUID.randomUUID(), true));
        assertThatThrownBy(() -> new CannedResponse(UUID.randomUUID(), null, "x", "y", "Bad Shortcut", null, null, 0))
                .isInstanceOf(BusinessException.class);
    }

    // ---- CHAT-HOP-DONG §3.7: the overhaul's rules on the aggregate -------------------------------------------------

    private static final Instant T = Instant.parse("2026-12-02T03:00:00Z");
    private static final Duration WINDOW = Duration.ofDays(14);
    private static final Actor SUPERVISOR = Actor.agent(UUID.randomUUID(), true);
    private static final Actor OTHER_SUPERVISOR = Actor.agent(UUID.randomUUID(), true);
    private static final Actor COLLEAGUE = Actor.agent(UUID.randomUUID(), false);

    /** An ACTIVE conversation of {@link #AGENT}, answered once. */
    private static Conversation active() {
        Conversation c = Conversation.open(UUID.randomUUID(), UUID.randomUUID(), "Hoi hang", null, PORTAL, null, T,
                new Conversation.Due(T.plusSeconds(900), null), null);
        c.route(AGENT_ID, T);
        c.acceptAgentMessage(AGENT, T);
        return c;
    }

    @Test
    @DisplayName("D5: a customer message brings WAITING_ON_INTERNAL (and WAITING_ON_CUSTOMER) back to ACTIVE; "
            + "ESCALATED stays the supervisor's")
    void customerMessageReturnsToActive() {
        Conversation internal = active();
        internal.changeStatus(AGENT, ConversationStatus.WAITING_ON_INTERNAL, null, null, T, WINDOW, true);
        internal.acceptCustomerMessage(PORTAL, T.plusSeconds(5));
        assertThat(internal.status()).isEqualTo(ConversationStatus.ACTIVE);
        assertThat(internal.pullLog()).filteredOn(e -> e.type() == ConversationEventType.STATUS_CHANGED)
                .last().satisfies(e -> {
                    assertThat(e.from()).isEqualTo(ConversationStatus.WAITING_ON_INTERNAL);
                    assertThat(e.note()).isEqualTo(Conversation.CUSTOMER_WROTE_NOTE);
                });

        Conversation escalated = active();
        escalated.changeStatus(AGENT, ConversationStatus.ESCALATED, "Vuot han muc", SUPERVISOR.userId(), T, WINDOW,
                false);
        escalated.acceptCustomerMessage(PORTAL, T.plusSeconds(5));
        assertThat(escalated.status()).isEqualTo(ConversationStatus.ESCALATED);
    }

    @Test
    @DisplayName("D4: WAITING_ON_INTERNAL needs an open internal question; the last one closing brings it back")
    void waitingOnInternalNeedsAQuestion() {
        Conversation c = active();
        assertThatThrownBy(() -> c.changeStatus(AGENT, ConversationStatus.WAITING_ON_INTERNAL, null, null, T, WINDOW,
                false)).extracting("errorCode").isEqualTo(com.stockflow.common.error.ErrorCode.CHAT_INTERNAL_REQUEST_REQUIRED);
        c.changeStatus(AGENT, ConversationStatus.WAITING_ON_INTERNAL, null, null, T, WINDOW, true);
        assertThat(c.internalRequestsClosed(T.plusSeconds(1))).isTrue();
        assertThat(c.status()).isEqualTo(ConversationStatus.ACTIVE);
        assertThat(c.internalRequestsClosed(T.plusSeconds(2))).as("nothing waits any more").isFalse();
    }

    @Test
    @DisplayName("D6: an escalation names its supervisor, records when, and its log line names them")
    void escalationNamesItsSupervisor() {
        Conversation c = active();
        c.pullLog();
        assertThatThrownBy(() -> c.changeStatus(AGENT, ConversationStatus.ESCALATED, "Vuot han muc", null, T, WINDOW,
                false)).extracting("errorCode")
                .isEqualTo(com.stockflow.common.error.ErrorCode.CHAT_ESCALATION_TARGET_INVALID);
        c.changeStatus(AGENT, ConversationStatus.ESCALATED, "Vuot han muc", SUPERVISOR.userId(), T, WINDOW, false);
        assertThat(c.escalatedToId()).isEqualTo(SUPERVISOR.userId());
        assertThat(c.escalatedAt()).isEqualTo(T);
        assertThat(c.pullLog()).filteredOn(e -> e.type() == ConversationEventType.STATUS_CHANGED).singleElement()
                .satisfies(e -> assertThat(e.targetUserId()).isEqualTo(SUPERVISOR.userId()));
    }

    @Test
    @DisplayName("D12.1: awaitingReplySince - set by the customer, kept by a system card, cleared by a staff answer, a "
            + "staff card, resolving")
    void awaitingReply() {
        Conversation c = active();
        assertThat(c.awaitingReplySince()).isNull();
        c.acceptCustomerMessage(PORTAL, T.plusSeconds(10));
        c.acceptCustomerMessage(PORTAL, T.plusSeconds(20));
        assertThat(c.awaitingReplySince()).as("the first unanswered message").isEqualTo(T.plusSeconds(10));
        c.acceptCard(Actor.system(), T.plusSeconds(30));
        assertThat(c.awaitingReplySince()).as("a card the system drew answers nothing").isEqualTo(T.plusSeconds(10));
        c.acceptInternalNote(COLLEAGUE, T.plusSeconds(35));
        assertThat(c.awaitingReplySince()).as("a note the customer does not see answers nothing").isNotNull();
        c.acceptCard(AGENT, T.plusSeconds(40));
        assertThat(c.awaitingReplySince()).as("a card staff sent speaks to the customer").isNull();
        c.acceptCustomerMessage(PORTAL, T.plusSeconds(50));
        c.acceptAgentMessage(AGENT, T.plusSeconds(60));
        assertThat(c.awaitingReplySince()).isNull();
        c.acceptCustomerMessage(PORTAL, T.plusSeconds(70));
        c.changeStatus(AGENT, ConversationStatus.RESOLVED, null, T.plusSeconds(80), WINDOW);
        assertThat(c.awaitingReplySince()).as("nobody waits in an ended conversation").isNull();
    }

    @Test
    @DisplayName("D6.3: the agent answers; a supervisor answers only escalated-to-them or agentless; anyone else is "
            + "told to take it over; both steer")
    void answersAndSteers() {
        Conversation c = active();
        assertThat(c.answers(AGENT)).isTrue();
        assertThat(c.steers(AGENT)).isTrue();
        assertThat(c.answers(SUPERVISOR)).isFalse();
        assertThat(c.steers(SUPERVISOR)).isTrue();
        assertThat(c.takeOverOpenTo(SUPERVISOR)).isTrue();
        assertThat(c.answers(COLLEAGUE) || c.steers(COLLEAGUE)).isFalse();
        assertThat(c.takeOverOpenTo(COLLEAGUE)).isFalse();
        assertThatThrownBy(() -> c.acceptAgentMessage(SUPERVISOR, T)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.messageKey()).isEqualTo("refusal.chat.supervisorTakeOver"));

        c.changeStatus(AGENT, ConversationStatus.ESCALATED, "Vuot han muc", SUPERVISOR.userId(), T, WINDOW, false);
        assertThat(c.answers(SUPERVISOR)).as("escalated to them").isTrue();
        assertThat(c.answers(OTHER_SUPERVISOR)).as("escalated to someone else").isFalse();
        assertThat(c.answers(AGENT)).as("F34: the agent still answers while it is escalated").isTrue();

        Conversation queued = Conversation.open(UUID.randomUUID(), UUID.randomUUID(), null, null, PORTAL, null, T,
                Conversation.Due.NONE, null);
        queued.route(null, T);
        assertThat(queued.answers(SUPERVISOR)).as("no agent: a supervisor answers").isTrue();
        assertThat(queued.answers(AGENT)).isFalse();

        // Taking it over is the existing assignment to oneself: then they answer.
        c.handTo(SUPERVISOR, OTHER_SUPERVISOR.userId(), null, T);
        assertThat(c.answers(OTHER_SUPERVISOR)).isTrue();
    }

    @Test
    @DisplayName("D8: only the assigned agent snoozes, inside the window; every wake path clears it")
    void snoozeAndItsWakes() {
        Duration min = Duration.ofMinutes(5);
        Duration max = Duration.ofDays(30);
        Conversation c = active();
        assertThatThrownBy(() -> c.snooze(SUPERVISOR, T.plusSeconds(3600), T, min, max)).extracting("errorCode")
                .isEqualTo(com.stockflow.common.error.ErrorCode.CHAT_SNOOZE_NOT_ALLOWED);
        assertThatThrownBy(() -> c.snooze(AGENT, T.plusSeconds(60), T, min, max))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.messageKey()).isEqualTo("refusal.chat.snoozeWindow"));
        assertThatThrownBy(() -> c.snooze(AGENT, T.plus(Duration.ofDays(31)), T, min, max))
                .isInstanceOf(BusinessException.class);

        c.snooze(AGENT, T.plusSeconds(3600), T, min, max);
        assertThat(c.snoozedBy()).isEqualTo(AGENT_ID);
        assertThat(c.wakeIfDue(T.plusSeconds(60))).as("not due yet").isNull();
        assertThat(c.wakeIfDue(T.plusSeconds(3600))).isEqualTo(T.plusSeconds(3600));
        assertThat(c.snoozedUntil()).isNull();

        c.snooze(AGENT, T.plusSeconds(3600), T, min, max);
        c.acceptCustomerMessage(PORTAL, T.plusSeconds(10));
        assertThat(c.snoozedUntil()).as("the customer wrote").isNull();

        c.snooze(AGENT, T.plusSeconds(3600), T, min, max);
        assertThatThrownBy(() -> c.unsnooze(COLLEAGUE, T)).isInstanceOf(BusinessException.class);
        c.unsnooze(AGENT, T);
        assertThat(c.snoozedUntil()).isNull();

        c.snooze(AGENT, T.plusSeconds(3600), T, min, max);
        c.handTo(AGENT, COLLEAGUE.userId(), null, T);
        assertThat(c.snoozedUntil()).as("it changed hands").isNull();

        Conversation ended = active();
        ended.snooze(AGENT, T.plusSeconds(3600), T, min, max);
        ended.changeStatus(AGENT, ConversationStatus.RESOLVED, null, T, WINDOW);
        assertThat(ended.snoozedUntil()).as("it ended").isNull();
        assertThat(ended.pullLog()).filteredOn(e -> e.type() == ConversationEventType.UNSNOOZED).isNotEmpty();
    }

    @Test
    @DisplayName("D9: Sales reopen inside the window (REOPENED, then ACTIVE), the resolution clock not restarted; not "
            + "past it, not someone else's")
    void salesReopen() {
        Conversation c = active();
        Instant due = c.resolutionDueAt();
        c.changeStatus(AGENT, ConversationStatus.RESOLVED, null, T, WINDOW);
        assertThatThrownBy(() -> c.reopenByStaff(COLLEAGUE, T.plusSeconds(10))).extracting("errorCode")
                .isEqualTo(com.stockflow.common.error.ErrorCode.CHAT_NOT_ASSIGNEE);
        c.reopenByStaff(AGENT, T.plusSeconds(10));
        assertThat(c.status()).isEqualTo(ConversationStatus.REOPENED);
        c.resumeAfterReopen(AGENT, T.plusSeconds(10));
        assertThat(c.status()).isEqualTo(ConversationStatus.ACTIVE);
        assertThat(c.resolutionDueAt()).isEqualTo(due);

        Conversation late = active();
        late.changeStatus(AGENT, ConversationStatus.RESOLVED, null, T, WINDOW);
        assertThatThrownBy(() -> late.reopenByStaff(AGENT, T.plus(WINDOW).plusSeconds(1))).extracting("errorCode")
                .isEqualTo(com.stockflow.common.error.ErrorCode.CHAT_TRANSITION_NOT_ALLOWED);
    }

    @Test
    @DisplayName("D7: a merge closes the source into an open one of the same customer, by its agent or a supervisor; "
            + "the target takes its wait; a merged one is merged for good")
    void merge() {
        UUID customer = UUID.randomUUID();
        Conversation source = Conversation.open(UUID.randomUUID(), customer, "Hoi gia", null, PORTAL, null, T,
                Conversation.Due.NONE, null);
        source.route(AGENT_ID, T);
        source.acceptCustomerMessage(PORTAL, T.plusSeconds(5));
        Conversation target = Conversation.open(UUID.randomUUID(), customer, "Hoi don", null, PORTAL, null, T,
                Conversation.Due.NONE, null);
        target.route(AGENT_ID, T);
        target.acceptAgentMessage(AGENT, T);
        target.changeStatus(AGENT, ConversationStatus.WAITING_ON_CUSTOMER, null, T, WINDOW);
        Conversation other = Conversation.open(UUID.randomUUID(), UUID.randomUUID(), null, null, PORTAL, null, T,
                Conversation.Due.NONE, null);
        other.route(AGENT_ID, T);

        assertThat(source.mergeRefusal(AGENT, source)).isEqualTo("mergeSelf");
        assertThat(source.mergeRefusal(AGENT, other)).isEqualTo("mergeOtherCustomer");
        // Audit round 2 C1: one conversation per project - a project's conversation merges only into its project's.
        Conversation ofProject = Conversation.open(UUID.randomUUID(), customer, "Du an", null, PORTAL, null, T,
                Conversation.Due.NONE, UUID.randomUUID());
        ofProject.route(AGENT_ID, T);
        assertThat(source.mergeRefusal(SUPERVISOR, ofProject)).isEqualTo("mergeOtherProject");
        assertThat(ofProject.mergeRefusal(SUPERVISOR, target)).isEqualTo("mergeOtherProject");
        assertThat(source.mergeRefusal(COLLEAGUE, target)).isEqualTo("mergeNotInCharge");
        assertThat(source.mergeRefusal(SUPERVISOR, target)).isNull();
        assertThat(source.mergeRefusal(AGENT, target)).as("the same agent on both").isNull();

        Conversation.MergeFacts facts = source.mergeFacts();
        target.absorb(AGENT, facts, "{}", T.plusSeconds(10));
        source.mergeInto(AGENT, target, "{}", T.plusSeconds(10));
        assertThat(source.status()).isEqualTo(ConversationStatus.CLOSED);
        assertThat(source.mergedIntoId()).isEqualTo(target.id());
        assertThat(source.mergedBy()).isEqualTo(AGENT_ID);
        assertThat(source.awaitingReplySince()).isNull();
        assertThat(target.awaitingReplySince()).isEqualTo(T.plusSeconds(5));
        assertThat(target.status()).as("the source's customer waits for an answer").isEqualTo(ConversationStatus.ACTIVE);
        assertThat(source.pullLog()).extracting(LogEntry::type).contains(ConversationEventType.MERGED);
        assertThat(source.mergeRefusal(SUPERVISOR, target)).isEqualTo("mergeAlreadyMerged");
        assertThatThrownBy(() -> source.mergeInto(SUPERVISOR, target, "{}", T)).extracting("errorCode")
                .isEqualTo(com.stockflow.common.error.ErrorCode.CHAT_MERGE_NOT_ALLOWED);
        assertThat(ConversationStatus.CLOSED.closesByMerge()).isFalse();
        assertThat(ConversationStatus.ESCALATED.closesByMerge()).isTrue();
    }

    @Test
    @DisplayName("D12.1: whom a conversation waits on, since when")
    void waitingOn() {
        Conversation queued = Conversation.open(UUID.randomUUID(), UUID.randomUUID(), null, null, PORTAL, null, T,
                Conversation.Due.NONE, null);
        queued.route(null, T);
        assertThat(queued.waitingOn(null, null).on()).isEqualTo(Conversation.WaitingOn.SALES_CLAIM);
        Conversation c = active();
        assertThat(c.waitingOn(null, null).on()).isEqualTo(Conversation.WaitingOn.NONE);
        c.acceptCustomerMessage(PORTAL, T.plusSeconds(5));
        assertThat(c.waitingOn(null, null)).isEqualTo(new Conversation.Waiting(Conversation.WaitingOn.SALES,
                T.plusSeconds(5), AGENT_ID));
        c.changeStatus(AGENT, ConversationStatus.WAITING_ON_INTERNAL, null, null, T.plusSeconds(6), WINDOW, true);
        assertThat(c.waitingOn(T.plusSeconds(6), COLLEAGUE.userId())).isEqualTo(new Conversation.Waiting(
                Conversation.WaitingOn.INTERNAL, T.plusSeconds(6), COLLEAGUE.userId()));
    }
}
