package com.stockflow.inventory.internal.controller;

import com.stockflow.inventory.internal.controller.dto.StockPackageListRequest;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** An LPN list chooses its cartons one way: a location or LPNs, never both - else the LPNs would be silently ignored. */
class StockPackageListRequestValidationTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void refusesALocationAndLpnsTogether() {
        assertThat(fields(new StockPackageListRequest("RCV01", List.of("LPN-20261201-000001"))))
                .contains("oneSelector");
    }

    @Test
    void acceptsEitherSelectorAloneAndTheEmptyHalfAFormAlwaysSends() {
        assertThat(fields(new StockPackageListRequest("RCV01", null))).isEmpty();
        assertThat(fields(new StockPackageListRequest("RCV01", List.of()))).isEmpty();
        assertThat(fields(new StockPackageListRequest(null, List.of("LPN-20261201-000001")))).isEmpty();
        assertThat(fields(new StockPackageListRequest(" ", List.of("LPN-20261201-000001")))).isEmpty();
    }

    @Test
    void refusesABlankLpn() {
        assertThat(fields(new StockPackageListRequest(null, List.of(" ")))).isNotEmpty();
    }

    private Set<String> fields(StockPackageListRequest request) {
        return validator.validate(request).stream().map(violation -> violation.getPropertyPath().toString())
                .collect(Collectors.toSet());
    }
}
