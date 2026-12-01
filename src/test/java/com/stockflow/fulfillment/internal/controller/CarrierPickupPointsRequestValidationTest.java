package com.stockflow.fulfillment.internal.controller;

import com.stockflow.fulfillment.internal.controller.dto.CarrierPickupPointsRequest;
import com.stockflow.fulfillment.internal.controller.dto.CarrierPickupPointsRequest.PickupPoint;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** A pickup point's coordinates (kltn-docs 09 BR-29, 18 BR-13): a whole Goong point, or none. */
class CarrierPickupPointsRequestValidationTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void acceptsAPointWithNoCoordinatesOrAWholeGoongPoint() {
        assertThat(fields(point(null, null, null))).isEmpty();
        assertThat(fields(point(new BigDecimal("21.180561"), new BigDecimal("105.762390"), "GOONG"))).isEmpty();
    }

    @Test
    void refusesHalfAPoint() {
        assertThat(fields(point(new BigDecimal("21.18"), null, null))).contains("pickupPoints[0].geoWhole");
        assertThat(fields(point(null, new BigDecimal("105.76"), "GOONG"))).contains("pickupPoints[0].geoWhole");
        assertThat(fields(point(new BigDecimal("21.18"), new BigDecimal("105.76"), null)))
                .contains("pickupPoints[0].geoWhole");
        assertThat(fields(point(null, null, "GOONG"))).contains("pickupPoints[0].geoWhole");
    }

    @Test
    void refusesAPointOutsideVietnamOrFromAnUnknownSource() {
        assertThat(fields(point(new BigDecimal("105.76"), new BigDecimal("21.18"), "GOONG")))
                .contains("pickupPoints[0].latitude", "pickupPoints[0].longitude");
        assertThat(fields(point(new BigDecimal("21.18"), new BigDecimal("105.76"), "GOOGLE")))
                .contains("pickupPoints[0].geoSource");
    }

    private static PickupPoint point(BigDecimal latitude, BigDecimal longitude, String source) {
        return new PickupPoint(UUID.randomUUID(), "01", "Lô CN3, KCN Quang Minh, Mê Linh, Hà Nội", null, null,
                latitude, longitude, source);
    }

    private Set<String> fields(PickupPoint point) {
        return validator.validate(new CarrierPickupPointsRequest(List.of(point))).stream()
                .map(violation -> violation.getPropertyPath().toString())
                .map(path -> path.replace(".<list element>", ""))
                .collect(Collectors.toSet());
    }
}
