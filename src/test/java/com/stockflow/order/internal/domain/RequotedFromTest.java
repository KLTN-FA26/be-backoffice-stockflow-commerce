package com.stockflow.order.internal.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** B3.1: a quote is drawn up again from exactly one quote or one order ({@code ck_quote_requote_source}). */
class RequotedFromTest {

    @Test
    @DisplayName("Exactly one source: a quote or an order, never both, never none")
    void exactlyOneSource() {
        UUID id = UUID.randomUUID();
        assertThat(Quote.RequotedFrom.quote(id)).isEqualTo(new Quote.RequotedFrom(id, null));
        assertThat(Quote.RequotedFrom.order(id)).isEqualTo(new Quote.RequotedFrom(null, id));
        assertThatThrownBy(() -> new Quote.RequotedFrom(null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Quote.RequotedFrom(id, UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Quote.RequotedFrom.quote(null)).isInstanceOf(NullPointerException.class);
    }
}
