package com.stockflow.chat.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * An internal question's own rules (CHAT-HOP-DONG D4), the aggregate's half of what {@code chat.internal_request}'s
 * CHECKs and {@code tg_internal_request} state again: nobody asks themselves, only the person asked answers, a closed
 * question does not change, a question is masked like a message.
 */
class InternalRequestTest {

    private static final Instant T = Instant.parse("2026-12-02T03:00:00Z");
    private static final UUID ASKER = UUID.randomUUID();
    private static final UUID ASKED = UUID.randomUUID();

    private static InternalRequest open() {
        return InternalRequest.ask(UUID.randomUUID(), UUID.randomUUID(), ASKER, ASKED, null, "Khach con no bao nhieu?",
                UUID.randomUUID(), T);
    }

    @Test
    @DisplayName("asked of a colleague, never of oneself; the question is said, at most 2000 characters, masked")
    void asking() {
        assertThat(open().status()).isEqualTo(InternalRequestStatus.OPEN);
        assertThatThrownBy(() -> InternalRequest.ask(UUID.randomUUID(), UUID.randomUUID(), ASKER, ASKER, null, "x",
                null, T)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.messageKey()).isEqualTo("refusal.chat.askSelf"));
        assertThatThrownBy(() -> InternalRequest.ask(UUID.randomUUID(), UUID.randomUUID(), ASKER, ASKED, null, "  ",
                null, T)).extracting("errorCode").isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> InternalRequest.ask(UUID.randomUUID(), UUID.randomUUID(), ASKER, ASKED, null,
                "x".repeat(InternalRequest.MAX_QUESTION + 1), null, T)).extracting("errorCode")
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(InternalRequest.ask(UUID.randomUUID(), UUID.randomUUID(), ASKER, ASKED, null,
                "the 4111 1111 1111 1111 co hop le?", null, T).question()).doesNotContain("4111 1111 1111 1111");
    }

    @Test
    @DisplayName("only the person asked answers, once; an answered question does not change")
    void answering() {
        InternalRequest r = open();
        assertThatThrownBy(() -> r.answer(ASKER, "Con 5 trieu", UUID.randomUUID(), T))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.CHAT_NOT_ASSIGNEE);
                    assertThat(e.messageKey()).isEqualTo("refusal.chat.notAskedOfYou");
                });
        assertThatThrownBy(() -> r.answer(ASKED, " ", UUID.randomUUID(), T)).extracting("errorCode")
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        r.answer(ASKED, "Con 5 trieu", UUID.randomUUID(), T);
        assertThat(r.status()).isEqualTo(InternalRequestStatus.ANSWERED);
        assertThat(r.answeredBy()).isEqualTo(ASKED);
        assertThatThrownBy(() -> r.answer(ASKED, "Khac", UUID.randomUUID(), T)).extracting("errorCode")
                .isEqualTo(ErrorCode.CHAT_INTERNAL_REQUEST_CLOSED);
        assertThatThrownBy(() -> r.withdraw(ASKER, InternalRequest.WithdrawReason.BY_STAFF, T))
                .extracting("errorCode").isEqualTo(ErrorCode.CHAT_INTERNAL_REQUEST_CLOSED);
        assertThatThrownBy(() -> r.moveTo(UUID.randomUUID(), null)).extracting("errorCode")
                .isEqualTo(ErrorCode.CHAT_INTERNAL_REQUEST_CLOSED);
    }

    @Test
    @DisplayName("withdrawn with its reason; an open one follows its conversation's merge")
    void withdrawingAndMoving() {
        InternalRequest moved = open();
        UUID target = UUID.randomUUID();
        UUID context = UUID.randomUUID();
        moved.moveTo(target, context);
        assertThat(moved.conversationId()).isEqualTo(target);
        assertThat(moved.contextId()).isEqualTo(context);

        InternalRequest r = open();
        r.withdraw(ASKER, InternalRequest.WithdrawReason.CONVERSATION_ENDED, T);
        assertThat(r.status()).isEqualTo(InternalRequestStatus.WITHDRAWN);
        assertThat(r.withdrawnReason()).isEqualTo(InternalRequest.WithdrawReason.CONVERSATION_ENDED);
        assertThat(r.isOpen()).isFalse();
    }
}
