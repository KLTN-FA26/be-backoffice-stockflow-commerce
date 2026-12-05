package com.stockflow.payment.internal.domain;

import com.stockflow.common.id.Identifiers;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HandoverGrantTest {
    @Test
    void requiresReasonAndCompleteChronologicalRevocation() {
        var id = Identifiers.newId();
        var now = Instant.parse("2026-12-05T01:00:00Z");
        assertThatThrownBy(() -> new HandoverGrant(id, id, id, " ", id, now, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HandoverGrant(id, id, id, "a".repeat(501), id, now, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HandoverGrant(id, id, id, "Customer commitment", id, now, id, null))
                .isInstanceOf(IllegalArgumentException.class);
        var grant = new HandoverGrant(id, id, id, "Customer commitment", id, now, null, null);
        assertThatThrownBy(() -> grant.revoke(id, now.minusSeconds(1))).isInstanceOf(IllegalArgumentException.class);
        var revoked = grant.revoke(id, now.plusSeconds(1));
        assertThat(revoked.reason()).isEqualTo(grant.reason());
        assertThat(revoked.revokedAt()).isEqualTo(now.plusSeconds(1));
        assertThatThrownBy(() -> revoked.revoke(id, now.plusSeconds(2))).isInstanceOf(IllegalStateException.class);
    }
}
