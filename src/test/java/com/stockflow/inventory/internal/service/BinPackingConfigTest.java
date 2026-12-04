package com.stockflow.inventory.internal.service;

import com.stockflow.inventory.internal.domain.BinPacker;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/** The packer's clearance comes from {@code stockflow.inventory.bin-packing.clearance-mm}, 10 mm unless set. */
class BinPackingConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(BinPackingConfig.class);

    @Test
    void tenMillimetresByDefault() {
        runner.run(context -> assertThat(context.getBean(BinPacker.class).clearanceMm()).isEqualTo(10));
    }

    @Test
    void overridden() {
        runner.withPropertyValues("stockflow.inventory.bin-packing.clearance-mm=0")
                .run(context -> assertThat(context.getBean(BinPacker.class).clearanceMm()).isZero());
    }

    @Test
    void negativeStopsTheStart() {
        runner.withPropertyValues("stockflow.inventory.bin-packing.clearance-mm=-1")
                .run(context -> assertThat(context).hasFailed());
    }
}
