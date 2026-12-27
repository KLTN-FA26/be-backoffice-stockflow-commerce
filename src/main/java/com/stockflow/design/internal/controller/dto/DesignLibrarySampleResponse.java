package com.stockflow.design.internal.controller.dto;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.stockflow.design.internal.domain.LibrarySample;
import com.stockflow.design.internal.domain.LibraryStatus;
import com.stockflow.design.internal.service.DesignLibrarySampleService.SampleView;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A finished sample as the back office reads it: what it is made of beside its name, as the form sends it. */
public record DesignLibrarySampleResponse(UUID id, String name, @JsonUnwrapped LibrarySample sample,
                                          LibraryStatus status, long version, Instant lastModifiedAt) {

    public static DesignLibrarySampleResponse of(SampleView view) {
        return new DesignLibrarySampleResponse(view.id(), view.name(), view.sample(), view.status(), view.version(),
                view.lastModifiedAt());
    }

    /** The shown samples for the studio, which orders them itself for the product it is for. */
    public record Studio(List<Item> items) {

        public static Studio of(List<SampleView> shown) {
            return new Studio(shown.stream().map(view -> new Item(view.id(), view.name(), view.sample())).toList());
        }
    }

    public record Item(UUID id, String name, @JsonUnwrapped LibrarySample sample) {
    }
}
