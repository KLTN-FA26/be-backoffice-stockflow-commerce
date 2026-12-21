package com.stockflow.identity.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PasswordResetLinkTest {

    private static final Instant NOW = Instant.parse("2026-12-21T03:00:00Z");
    private final UUID userId = UUID.randomUUID();
    private final AccountLinkToken token = AccountLinkToken.generate(userId);

    private PasswordResetLink issued() {
        return PasswordResetLink.issue(UUID.randomUUID(), token, NOW, Duration.ofMinutes(30));
    }

    @Test
    void keepsOnlyTheDigestAndWorksOnceWithinItsLifetime() {
        PasswordResetLink link = issued();
        assertThat(link.tokenDigest()).isEqualTo(token.digest()).doesNotContain(token.value());
        assertThat(link.redeemableBy(token, NOW.plusSeconds(60))).isTrue();
        assertThat(link.redeemableBy(token, NOW.plus(Duration.ofMinutes(30)))).isFalse();
        link.consume(token, NOW.plusSeconds(60));
        assertThatThrownBy(() -> link.consume(token, NOW.plusSeconds(61)))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.PASSWORD_RESET_INVALID);
    }

    @Test
    void anotherTokenOrAnotherAccountNeverRedeems() {
        PasswordResetLink link = issued();
        assertThat(link.redeemableBy(AccountLinkToken.generate(userId), NOW.plusSeconds(1))).isFalse();
        assertThat(link.redeemableBy(AccountLinkToken.generate(UUID.randomUUID()), NOW.plusSeconds(1))).isFalse();
    }

    @Test
    void coolsDownOnlyWhileOpenAndYoung() {
        PasswordResetLink link = issued();
        assertThat(link.coolingDown(NOW.plusSeconds(30), Duration.ofMinutes(1))).isTrue();
        assertThat(link.coolingDown(NOW.plusSeconds(61), Duration.ofMinutes(1))).isFalse();
        link.revoke(NOW.plusSeconds(10));
        assertThat(link.coolingDown(NOW.plusSeconds(30), Duration.ofMinutes(1))).isFalse();
        assertThat(link.redeemableBy(token, NOW.plusSeconds(30))).isFalse();
        assertThatThrownBy(() -> link.revoke(NOW.plusSeconds(40))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void livesBetweenAMinuteAndADay() {
        assertThatThrownBy(() -> PasswordResetLink.issue(UUID.randomUUID(), token, NOW, Duration.ofSeconds(30)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PasswordResetLink.issue(UUID.randomUUID(), token, NOW, Duration.ofHours(25)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
