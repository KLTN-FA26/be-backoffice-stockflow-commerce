package com.stockflow.product.internal.repository;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.JpaAuditingConfig;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.product.internal.domain.OverLimitPolicy;
import com.stockflow.product.internal.domain.PrintCellValues;
import com.stockflow.product.internal.domain.PrintConfigStatus;
import com.stockflow.product.internal.domain.PrintInkMode;
import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.domain.PrintMethod;
import com.stockflow.product.internal.domain.PrintMethodSpec;
import com.stockflow.product.internal.domain.PrintProductType;
import com.stockflow.product.internal.domain.PrintRuleChange;
import com.stockflow.product.internal.domain.PrintRuleChangeAction;
import com.stockflow.product.internal.domain.PrintRuleTier;
import com.stockflow.product.internal.domain.PrintShape;
import com.stockflow.product.internal.domain.PrintToneMode;
import com.stockflow.product.internal.domain.PrintVariantRule;
import com.stockflow.product.internal.domain.PrintVariantType;
import com.stockflow.product.internal.domain.SeamMode;
import com.stockflow.product.internal.domain.TaperedCupArtwork;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The print configuration's aggregates through their adapters on a migrated PostgreSQL (V20270410000100-300):
 * {@code ddl-auto=validate} over the new entities, the starting rows loading through the rehydration constructors, a
 * method and its cells saved and edited in place, a type's status carried into its material rows, an exception, a
 * manual type and a history row written.
 */
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaAuditingConfig.class, PostgresContainer.class, PrintMethodRepositoryAdapter.class,
        PrintProductTypeRepositoryAdapter.class, PrintVariantRuleRepositoryAdapter.class,
        PrintVariantTypeRepositoryAdapter.class, PrintRuleChangeRepositoryAdapter.class})
@Testcontainers(disabledWithoutDocker = true)
class PrintRulesPersistenceIntegrationTest {

    @Autowired EntityManager em;
    @Autowired PrintMethodRepositoryAdapter methods;
    @Autowired PrintProductTypeRepositoryAdapter types;
    @Autowired PrintVariantRuleRepositoryAdapter variantRules;
    @Autowired PrintVariantTypeRepositoryAdapter variantTypes;
    @Autowired PrintRuleChangeRepositoryAdapter changes;
    @MockitoBean CurrentUserProvider users;

    private static BigDecimal mm(String value) {
        return new BigDecimal(value);
    }

    private PrintProductType type(String code) {
        return types.findAll().stream().filter(t -> t.code().equals(code)).findFirst().orElseThrow();
    }

    @Test
    void theStartingConfigurationLoadsThroughTheAggregates() {
        assertThat(methods.findAll()).extracting(PrintMethod::code)
                .containsExactly("SCREEN", "DRY_OFFSET", "OFFSET", "FLEXO");
        PrintMethod screen = methods.findByCode("SCREEN").orElseThrow();
        assertThat(screen.cells()).hasSize(13);
        assertThat(screen.spec().maxColours()).isEqualTo(3);
        assertThat(screen.spec().minLineMm()).isEqualTo(mm("0.35"));
        assertThat(methods.findByCode("OFFSET").orElseThrow().cells()).hasSize(10)
                .filteredOn(cell -> cell.shape() == PrintShape.CUP)
                .allSatisfy(cell -> {
                    assertThat(cell.values().seamMode()).isEqualTo(SeamMode.GLUE);
                    assertThat(cell.values().bleedMm()).isEqualTo(mm("3.00"));
                });
        // The white box (V20270426000100): the lid alone or all six faces, bled like the bag it was copied from.
        assertThat(methods.findByCode("OFFSET").orElseThrow().cells())
                .filteredOn(cell -> cell.shape() == PrintShape.BOX).hasSize(2)
                .allSatisfy(cell -> assertThat(cell.values().bleedMm()).isEqualTo(mm("3.00")))
                .extracting(cell -> cell.layout())
                .containsExactlyInAnyOrder(PrintLayout.ONE_SIDE, PrintLayout.FULL_WRAP);

        assertThat(types.findAll()).extracting(PrintProductType::code).containsExactly("CUP_PAPER_WHITE",
                "CUP_KRAFT", "CUP_PET", "CUP_PP", "BAG_KRAFT_BROWN", "BAG_KRAFT_WHITE", "BOX_KRAFT_WHITE");
        assertThat(type("CUP_PAPER_WHITE").materials()).containsExactly("paper-white");
        assertThat(types.activeTypeTaking(PrintShape.CUP, "pet-clear", null)).contains("CUP_PET");
        assertThat(types.activeTypeTaking(PrintShape.BAG, "kraft-white", null)).contains("BAG_KRAFT_WHITE");
        assertThat(types.activeTypeTaking(PrintShape.BOX, "kraft-white", null)).contains("BOX_KRAFT_WHITE");
        assertThat(methods.nameTaken("in lụa", null)).isTrue();
    }

    @Test
    void aMethodIsSavedWithItsCellsAndEditedInPlace() {
        UUID petId = type("CUP_PET").id();
        UUID bagId = type("BAG_KRAFT_BROWN").id();
        PrintMethod uv = PrintMethod.create(Identifiers.newId(), "QA_UV", new PrintMethodSpec("QA in UV",
                PrintInkMode.PROCESS, 4, true, true, false, PrintToneMode.PHOTO, mm("0.1"), mm("6"), mm("0.15"),
                mm("7"), false, OverLimitPolicy.REVIEW, TaperedCupArtwork.RECT_MEDIAN, "Đơn nhỏ", 50));
        UUID cellId = Identifiers.newId();
        uv.putCell(cellId, petId, PrintShape.CUP, PrintLayout.TWO_SIDES,
                new PrintCellValues(null, mm("60"), null, null, null, mm("3"), mm("3"), mm("3"), mm("0")), 0);
        uv.putCell(Identifiers.newId(), bagId, PrintShape.BAG, PrintLayout.ONE_SIDE,
                new PrintCellValues(2, null, null, null, null, mm("0"), mm("0"), mm("0"), mm("3")), 0);
        methods.save(uv);
        em.clear();

        PrintMethod loaded = methods.findById(uv.id()).orElseThrow();
        assertThat(loaded.cells()).hasSize(2);
        assertThat(loaded.spec().customerNote()).isEqualTo("Đơn nhỏ");
        loaded.putCell(Identifiers.newId(), petId, PrintShape.CUP, PrintLayout.TWO_SIDES,
                new PrintCellValues(null, mm("55"), mm("80"), null, null, mm("3"), mm("3"), mm("3"), mm("0")), 0);
        loaded.removeCell(bagId, PrintLayout.ONE_SIDE);
        loaded.deactivate(loaded.version());
        methods.save(loaded);
        em.clear();

        PrintMethod edited = methods.findByCode("QA_UV").orElseThrow();
        assertThat(edited.status()).isEqualTo(PrintConfigStatus.INACTIVE);
        assertThat(edited.cells()).singleElement().satisfies(cell -> {
            assertThat(cell.id()).isEqualTo(cellId);
            assertThat(cell.version()).isEqualTo(1);
            assertThat(cell.values().frameWidthMm()).isEqualTo(mm("55.00"));
            assertThat(cell.values().frameHeightMm()).isEqualTo(mm("80.00"));
        });
    }

    @Test
    void aTypesStatusTravelsIntoItsMaterialsAndARivalCannotBeReactivated() {
        PrintProductType pet = type("CUP_PET");
        pet.deactivate(pet.version());
        types.save(pet);
        assertThat(materialStatus(pet.id())).isEqualTo("INACTIVE");
        assertThat(types.activeTypeTaking(PrintShape.CUP, "pet-clear", null)).isEmpty();

        PrintProductType rival = PrintProductType.create(Identifiers.newId(), "QA_CUP_PET2", PrintShape.CUP,
                "QA ly PET 2", 99, List.of("pet-clear"));
        types.save(rival);
        assertThat(materialStatus(rival.id())).isEqualTo("ACTIVE");
        em.clear();

        PrintProductType back = types.findById(pet.id()).orElseThrow();
        back.activate(back.version());
        // The adapter answers the index's refusal with the error code the editor sees.
        assertThatThrownBy(() -> types.save(back)).isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).errorCode())
                .isEqualTo(ErrorCode.PRINT_PRODUCT_TYPE_MATERIAL_TAKEN);
    }

    @Test
    void anExceptionAManualTypeAndAHistoryRowAreWritten() {
        UUID variantId = ReferenceRows.product(em).variantId();
        UUID screenId = methods.findByCode("SCREEN").orElseThrow().id();
        PrintVariantRule off = PrintVariantRule.switchOff(Identifiers.newId(), variantId, screenId,
                PrintLayout.ONE_SIDE, "Thành ly quá mỏng");
        variantRules.save(off);
        PrintVariantRule on = PrintVariantRule.allow(Identifiers.newId(), variantId, screenId, PrintLayout.TWO_SIDES,
                new PrintCellValues(1, mm("50"), null, null, null, null, null, null, null), "Khung hẹp");
        variantRules.save(on);
        em.clear();
        assertThat(variantRules.findByVariant(variantId)).hasSize(2)
                .filteredOn(PrintVariantRule::allowed).singleElement()
                .satisfies(rule -> assertThat(rule.values().maxColours()).isEqualTo(1));

        PrintVariantType choice = PrintVariantType.choose(Identifiers.newId(), variantId, type("BAG_KRAFT_BROWN"),
                List.of());
        variantTypes.save(choice);
        em.clear();
        PrintVariantType stored = variantTypes.findByVariant(variantId).orElseThrow();
        stored.moveTo(stored.version(), type("BAG_KRAFT_WHITE"), List.of());
        variantTypes.save(stored);
        assertThat(variantTypes.findByVariant(variantId).orElseThrow().printProductTypeId())
                .isEqualTo(type("BAG_KRAFT_WHITE").id());
        variantTypes.delete(stored);
        assertThat(variantTypes.findByVariant(variantId)).isEmpty();

        UUID user = ReferenceRows.user(em);
        UUID changeSet = Identifiers.newId();
        Map<String, Object> before = new java.util.HashMap<>();
        before.put("allowed", true);
        before.put("maxColours", null);
        changes.appendAll(List.of(new PrintRuleChange(Identifiers.newId(), changeSet, PrintRuleTier.VARIANT_RULE,
                PrintRuleChangeAction.UPDATE, screenId, null, variantId, PrintLayout.TWO_SIDES, before,
                Map.of("allowed", true, "maxColours", 1), "Khách chỉ in một màu", user, Instant.now())));
        em.flush();
        Number rows = (Number) em.createNativeQuery("""
                        select count(*) from product.print_rule_changes
                         where change_set_id = ?1 and after ->> 'maxColours' = '1' and jsonb_typeof(before -> 'maxColours') = 'null'""")
                .setParameter(1, changeSet).getSingleResult();
        assertThat(rows.intValue()).isEqualTo(1);
    }

    private String materialStatus(UUID typeId) {
        em.flush();
        return (String) em.createNativeQuery(
                        "select type_status from product.print_product_type_materials where print_product_type_id = ?1")
                .setParameter(1, typeId).getSingleResult();
    }
}
