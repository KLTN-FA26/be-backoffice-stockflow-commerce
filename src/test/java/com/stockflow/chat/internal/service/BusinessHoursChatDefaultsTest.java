package com.stockflow.chat.internal.service;

import com.stockflow.common.domain.BusinessHours;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The chat's hours default to the shared calendar other modules count in ({@link BusinessHours#standard()}): the two
 * were one decision (2026-11-13) and must not drift apart while nobody configures {@code stockflow.chat.business-*}.
 */
class BusinessHoursChatDefaultsTest {

    @Test
    @DisplayName("stockflow.chat with nothing set counts in BusinessHours.standard()")
    void chatDefaultsAreTheStandardCalendar() {
        ChatProperties defaults = new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("stockflow.chat", ChatProperties.class);

        assertThat(defaults.businessHours()).isEqualTo(BusinessHours.standard());
    }
}
