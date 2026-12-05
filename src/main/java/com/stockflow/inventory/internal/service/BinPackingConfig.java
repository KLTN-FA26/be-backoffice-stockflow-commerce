package com.stockflow.inventory.internal.service;

import com.stockflow.inventory.internal.domain.BinPacker;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The one {@link BinPacker} every room check and every 3D view of a bin uses, so they cannot judge with different
 * gaps. The clearance is the owner's 10 mm (decided 2026-12-04); a warehouse that measures its bins inside the gap
 * already may set it lower. A negative value stops the start-up ({@link BinPacker} refuses it).
 */
@Configuration
class BinPackingConfig {

    @Bean
    BinPacker binPacker(@Value("${stockflow.inventory.bin-packing.clearance-mm:10}") int clearanceMm) {
        return new BinPacker(clearanceMm);
    }
}
