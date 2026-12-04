package com.stockflow.customer.internal.controller;

import com.stockflow.customer.internal.controller.dto.SaveAddressRequest;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SaveAddressRequestValidationTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void rejectsInvalidPhoneAndMissingPostMergerAdministrativeFieldsBeforeSaving() {
        SaveAddressRequest request = new SaveAddressRequest("SHIPPING", "Minh", "not-a-phone",
                "12 Nguyen Hue", null, "", "Ben Nghe", "79", "Ho Chi Minh City", "VN", null,
                false, null, null, null, null);

        Set<String> fields = validator.validate(request).stream()
                .map(violation -> violation.getPropertyPath().toString())
                .collect(java.util.stream.Collectors.toSet());

        assertThat(fields).contains("phone", "wardCode");
    }

    @Test
    void rejectsPreMergerOrForeignAddressShapes() {
        SaveAddressRequest request = new SaveAddressRequest("DELIVERY", "Minh", "0901234567",
                "12 Nguyen Hue", null, "26734", "Ben Nghe", "79", "Ho Chi Minh City", "US", null,
                false, null, null, null, null);

        Set<String> fields = validator.validate(request).stream()
                .map(violation -> violation.getPropertyPath().toString())
                .collect(java.util.stream.Collectors.toSet());

        assertThat(fields).contains("type", "countryCode");
    }

    // kltn-docs 18 BR-13: coordinates come as a whole point of a picked suggestion, or not at all.

    @Test
    void acceptsAnAddressWithNoPointOrAWholeGoongPoint() {
        assertThat(fields(geo(null, null, null))).isEmpty();
        assertThat(fields(geo(new BigDecimal("21.180561"), new BigDecimal("105.762390"), "GOONG"))).isEmpty();
    }

    /** Owner decision 2026-12-04: a point the user dragged the map pin to. */
    @Test
    void acceptsAWholePinPoint() {
        assertThat(fields(geo(new BigDecimal("21.180561"), new BigDecimal("105.762390"), "PIN"))).isEmpty();
        assertThat(fields(geo(new BigDecimal("21.18"), null, "PIN"))).contains("geoWhole");
        assertThat(fields(geo(new BigDecimal("21.18"), new BigDecimal("105.76"), "MANUAL"))).contains("geoSource");
    }

    @Test
    void refusesHalfAPoint() {
        assertThat(fields(geo(new BigDecimal("21.18"), null, null))).contains("geoWhole");
        assertThat(fields(geo(new BigDecimal("21.18"), new BigDecimal("105.76"), null))).contains("geoWhole");
        assertThat(fields(geo(null, null, "GOONG"))).contains("geoWhole");
    }

    @Test
    void refusesAPointOutsideVietnamOrFromAnUnknownSource() {
        assertThat(fields(geo(new BigDecimal("105.76"), new BigDecimal("21.18"), "GOONG")))
                .contains("latitude", "longitude");
        assertThat(fields(geo(new BigDecimal("21.18"), new BigDecimal("105.76"), "GOOGLE"))).contains("geoSource");
    }

    private static SaveAddressRequest geo(BigDecimal latitude, BigDecimal longitude, String source) {
        return new SaveAddressRequest("SHIPPING", "Minh", "0901234567", "Lô CN3 KCN Quang Minh", null, "10507",
                "Xã Quang Minh", "01", "Hà Nội", "VN", null, false, null, latitude, longitude, source);
    }

    private Set<String> fields(SaveAddressRequest request) {
        return validator.validate(request).stream()
                .map(violation -> violation.getPropertyPath().toString())
                .collect(java.util.stream.Collectors.toSet());
    }
}
