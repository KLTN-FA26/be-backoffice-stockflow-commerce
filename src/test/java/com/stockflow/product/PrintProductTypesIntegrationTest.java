package com.stockflow.product;

import com.stockflow.product.api.PrintProductTypeSummary;
import com.stockflow.product.api.PrintProductTypes;
import com.stockflow.product.internal.service.PrintOptionService;
import com.stockflow.product.internal.service.PrintProductTypeService;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code product :: api PrintProductTypes} against the database (ADR-0021; B2.1b): the type of a variant is the type the
 * print options find for its active template - the same answer as the type tab's - a manual choice moves it and the
 * automatic match brings it back.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
class PrintProductTypesIntegrationTest {

    private static final String DEMO_VARIANT = "LY-GIAY-DEMO-12OZ";

    @Autowired PrintProductTypes printProductTypes;
    @Autowired PrintOptionService printOptions;
    @Autowired PrintProductTypeService typeService;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    @Test
    @DisplayName("Every variant with an active template reads the type its print options resolve")
    void sameAnswerAsThePrintOptions() {
        List<PrintOptionService.TemplateRule> active = printOptions.everyTemplate().stream()
                .filter(PrintOptionService.TemplateRule::active).toList();
        assertThat(active).isNotEmpty();
        Set<UUID> variants = active.stream().map(PrintOptionService.TemplateRule::variantId)
                .collect(Collectors.toSet());

        Map<UUID, PrintProductTypeSummary> types = printProductTypes.ofVariants(variants);

        for (PrintOptionService.TemplateRule rule : active) {
            var resolved = rule.resolution().type() != null ? rule.resolution().type()
                    : rule.resolution().manualType();
            if (resolved == null) {
                assertThat(types).as(rule.code()).doesNotContainKey(rule.variantId());
            } else {
                assertThat(types.get(rule.variantId()).id()).as(rule.code()).isEqualTo(resolved.id());
            }
        }
        assertThat(printProductTypes.ofVariants(Set.of())).isEmpty();
        assertThat(printProductTypes.ofVariants(Set.of(UUID.randomUUID()))).isEmpty();
        assertThat(printProductTypes.all()).extracting(PrintProductTypeSummary::code).contains("CUP_PAPER_WHITE",
                "BAG_KRAFT_WHITE");
    }

    @Test
    @DisplayName("A manual type moves the demo cup; the automatic match brings it back to paper cups")
    void manualAndBack() {
        UUID variant = jdbc.queryForObject("SELECT id FROM product.variants WHERE sku = ?", UUID.class, DEMO_VARIANT);
        UUID kraft = jdbc.queryForObject("SELECT id FROM product.print_product_types WHERE code = 'CUP_KRAFT'",
                UUID.class);
        UUID actor = tx.execute(s -> ReferenceRows.user(entityManager));
        assertThat(printProductTypes.ofVariants(Set.of(variant)).get(variant).code()).isEqualTo("CUP_PAPER_WHITE");

        PrintProductTypeService.VariantTypeView chosen = typeService.chooseType(variant, kraft, null, "test", actor);
        try {
            assertThat(printProductTypes.ofVariants(Set.of(variant)).get(variant).code()).isEqualTo("CUP_KRAFT");
            assertThat(printProductTypes.find(kraft)).get().extracting(PrintProductTypeSummary::active)
                    .isEqualTo(true);
        } finally {
            typeService.automatic(variant, chosen.choice().version(), "test back", actor);
        }
        assertThat(printProductTypes.ofVariants(Set.of(variant)).get(variant).code()).isEqualTo("CUP_PAPER_WHITE");
    }
}
