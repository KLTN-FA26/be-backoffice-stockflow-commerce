package com.stockflow.chat.internal.service;

import com.stockflow.chat.api.ChatCardKind;
import com.stockflow.chat.internal.domain.CardKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The chat api's card kinds name exactly the chat's own (CHAT-HOP-DONG D11): the transcript and a posted card map one
 * onto the other by name, so a kind the api lacked would fail a transcript holding such a card.
 */
class ChatCardKindTest {

    @Test
    @DisplayName("ChatCardKind and CardKind have the same names, the three after-sales kinds included")
    void theSameKinds() {
        assertThat(Arrays.stream(ChatCardKind.values()).map(Enum::name))
                .containsExactlyInAnyOrderElementsOf(Arrays.stream(CardKind.values()).map(Enum::name).toList())
                .contains("CANCELLATION_REQUEST", "RETURN_REQUEST", "DELIVERY_FAILURE");
        for (CardKind kind : CardKind.values()) {
            assertThat(CardKind.valueOf(ChatCardKind.valueOf(kind.name()).name())).isEqualTo(kind);
        }
    }
}
