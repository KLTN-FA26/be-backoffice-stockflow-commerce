package com.stockflow.fulfillment.internal.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.stockflow.fulfillment.internal.domain.LoadPlanPreviewKind;
import com.stockflow.fulfillment.internal.domain.loadplanning.CargoPackage;
import com.stockflow.fulfillment.internal.domain.loadplanning.KitDistribution;
import com.stockflow.fulfillment.internal.domain.loadplanning.KitWarning;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanMeta;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanRequest;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanResult;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanner;
import com.stockflow.fulfillment.internal.domain.loadplanning.SelectionMode;
import com.stockflow.fulfillment.internal.domain.loadplanning.VehicleKind;
import com.stockflow.fulfillment.internal.domain.loadplanning.VehicleSpec;
import com.stockflow.fulfillment.internal.entity.LoadPlanPreviewJpaEntity;
import com.stockflow.fulfillment.internal.repository.LoadPlanPreviewJpaRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What a stored preview keeps is the planner's own answer (XEP-THU): stored and read back it is the same
 * {@link LoadPlanResult}, so accepting a preview applies exactly what was shown and no field of the planner's records is
 * rebuilt from a guess. The application's {@code ObjectMapper} writes it (nulls left out, as
 * {@code spring.jackson.default-property-inclusion: non_null} does); the database's jsonb hands it back through a plain
 * mapper that reads decimals as doubles, which is checked too. Equal in value: a JSON tree does not keep the trailing
 * zeros of a decimal (14.50 comes back 14.5), and nothing that is applied reads a weight from the stored answer - the
 * vehicle's usage is computed again from the cartons ({@code LoadPlan#applyCalculation}).
 */
class LoadPlanPreviewStoreTest {

    private static final ObjectMapper APP = JsonMapper.builder().findAndAddModules()
            .serializationInclusion(JsonInclude.Include.NON_NULL).build();
    private static final Instant NOW = Instant.parse("2026-12-04T03:00:00Z");

    private final LoadPlanPreviewJpaRepository rows = mock(LoadPlanPreviewJpaRepository.class);
    private final LoadPlanPreviewStore store = new LoadPlanPreviewStore(rows, APP, Duration.ofMinutes(30));

    private static VehicleSpec truck(String code, int length, int count) {
        return new VehicleSpec(UUID.randomUUID(), code, VehicleKind.TRUCK, length, 1000, 1000, new BigDecimal("1500.50"),
                count, 100, 900, 950);
    }

    /** A real answer: several vehicle types, decimal weights, parcels that do not fit, a kit. */
    private static LoadPlanResult solved(List<VehicleSpec> specs) {
        List<CargoPackage> cartons = new ArrayList<>();
        for (int i = 0; i < 14; i++) {
            cartons.add(new CargoPackage(UUID.randomUUID().toString(), null, 400 + 50 * (i % 5), 300 + 40 * (i % 3),
                    250 + 30 * (i % 4), new BigDecimal("12.50").add(new BigDecimal(i)), i % 2 == 0,
                    i % 3 == 0 ? "A" : "B", i < 4 ? "kit-1" : null, "ship-1", false));
        }
        cartons.add(new CargoPackage(UUID.randomUUID().toString(), null, 9000, 900, 900, new BigDecimal("40.25"),
                false, "BIG", null, "ship-1", false));
        return new LoadPlanner().plan(new LoadPlanRequest(cartons, specs, SelectionMode.FEWEST_VEHICLES, List.of(),
                KitDistribution.AUTO, false, null, 0L, Duration.ofSeconds(2)));
    }

    private LoadPlanPreviewJpaEntity stored(LoadPlanPreviewStore.StoredPreview preview) {
        when(rows.save(any())).thenAnswer(call -> call.getArgument(0));
        store.replace(UUID.randomUUID(), UUID.randomUUID(), LoadPlanPreviewKind.PLAN, null, 17, null, preview,
                UUID.randomUUID(), NOW);
        ArgumentCaptor<LoadPlanPreviewJpaEntity> saved = ArgumentCaptor.forClass(LoadPlanPreviewJpaEntity.class);
        verify(rows).save(saved.capture());
        return saved.getValue();
    }

    @Test
    @DisplayName("a whole-plan answer, stored and read back, is the same: vehicles, placements, unplaced, meta, specs")
    void roundTrip() {
        List<VehicleSpec> specs = List.of(truck("T-SMALL", 1500, 3), truck("T-LARGE", 3000, 2));
        LoadPlanResult result = solved(specs);
        assertThat(result.vehicles()).isNotEmpty();
        assertThat(result.unplaced()).as("the oversize carton is left over").isNotEmpty();
        Map<UUID, VehicleSpec> bySpec = new LinkedHashMap<>();
        specs.forEach(s -> bySpec.put(s.typeId(), s));
        var preview = new LoadPlanPreviewStore.StoredPreview(result, bySpec, null, null);

        LoadPlanPreviewJpaEntity row = stored(preview);

        assertThat(store.resultOf(row)).usingRecursiveComparison().withComparatorForType(BigDecimal::compareTo,
                BigDecimal.class).isEqualTo(preview);
        assertThat(row.getResult().path("result").path("vehicles")).hasSize(result.vehicles().size());
        assertThat(row.getExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(30)));
        assertThat(row.getBaseVersion()).isEqualTo(17);
    }

    @Test
    @DisplayName("every field of the meta survives: the kit warnings, the balance, the target, the clocks")
    void theWholeMetaSurvives() {
        List<VehicleSpec> specs = List.of(truck("T-SMALL", 1500, 3));
        LoadPlanResult solved = solved(specs);
        LoadPlanMeta meta = new LoadPlanMeta("greedy+ems", 3, 2, 2, true, "AUTO", List.of(Map.of("A", 1, "B", 2)),
                List.of(new KitWarning("SET-1", KitWarning.Type.NO_COMPLETE_SET, "A", 2),
                        new KitWarning("SET-2", KitWarning.Type.FILL_IN_SET, null, 0)), "combo-3", true, true, 99L,
                1234L, 567L);
        var preview = new LoadPlanPreviewStore.StoredPreview(new LoadPlanResult(solved.vehicles(), solved.unplaced(),
                meta), Map.of(specs.getFirst().typeId(), specs.getFirst()), List.of(UUID.randomUUID()),
                List.of(UUID.randomUUID()));

        assertThat(store.resultOf(stored(preview))).usingRecursiveComparison()
                .withComparatorForType(BigDecimal::compareTo, BigDecimal.class).isEqualTo(preview);
    }

    @Test
    @DisplayName("read back from the database's jsonb (decimals as doubles), the answer is still equal in value")
    void throughTheDatabasesJson() throws Exception {
        List<VehicleSpec> specs = List.of(truck("T-SMALL", 1500, 3), truck("T-LARGE", 3000, 2));
        Map<UUID, VehicleSpec> bySpec = new LinkedHashMap<>();
        specs.forEach(s -> bySpec.put(s.typeId(), s));
        var preview = new LoadPlanPreviewStore.StoredPreview(solved(specs), bySpec, null, null);
        LoadPlanPreviewJpaEntity row = stored(preview);
        JsonNode viaText = new ObjectMapper().findAndRegisterModules().readTree(row.getResult().toString());
        LoadPlanPreviewJpaEntity reread = new LoadPlanPreviewJpaEntity(row.getId(), row.getLoadPlanId(), row.getKind(),
                null, row.getBaseVersion(), null, viaText, row.getCreatedBy(), row.getCreatedAt(), row.getExpiresAt());

        assertThat(store.resultOf(reread)).usingRecursiveComparison()
                .withComparatorForType(BigDecimal::compareTo, BigDecimal.class).isEqualTo(preview);
    }

    @Test
    @DisplayName("the inputs of a preview with inputs come back as given, a missing list stays missing")
    void inputsRoundTrip() {
        when(rows.save(any())).thenAnswer(call -> call.getArgument(0));
        var inputs = new LoadPlanPreviewStore.StoredInputs(List.of(UUID.randomUUID(), UUID.randomUUID()),
                List.of(UUID.randomUUID()), "PRIORITY_FILL", null);
        var preview = new LoadPlanPreviewStore.StoredPreview(new LoadPlanResult(List.of(), List.of(), null), Map.of(),
                null, null);

        LoadPlanPreviewJpaEntity row = store.replace(UUID.randomUUID(), UUID.randomUUID(),
                LoadPlanPreviewKind.PLAN_WITH_INPUTS, null, 3, inputs, preview, UUID.randomUUID(), NOW);

        assertThat(store.inputsOf(row)).isEqualTo(inputs);
        assertThat(store.inputsOf(row).fillOrderLineIds()).isNull();
    }

    @Test
    @DisplayName("a row states its kind as the table's CHECKs do: a vehicle names its vehicle, inputs belong to their kind")
    void theRowRefusesWhatTheTableRefuses() {
        JsonNode any = APP.createObjectNode();
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> new LoadPlanPreviewJpaEntity(id, id, LoadPlanPreviewKind.VEHICLE, null, 1, null, any,
                id, NOW, NOW.plusSeconds(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoadPlanPreviewJpaEntity(id, id, LoadPlanPreviewKind.PLAN, 2, 1, null, any,
                id, NOW, NOW.plusSeconds(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoadPlanPreviewJpaEntity(id, id, LoadPlanPreviewKind.PLAN_WITH_INPUTS, null, 1,
                null, any, id, NOW, NOW.plusSeconds(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoadPlanPreviewJpaEntity(id, id, LoadPlanPreviewKind.PLAN, null, 1, any, any,
                id, NOW, NOW.plusSeconds(1))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("the time to live must be positive")
    void ttlMustBePositive() {
        assertThatThrownBy(() -> new LoadPlanPreviewStore(rows, APP, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoadPlanPreviewStore(rows, APP, Duration.ofMinutes(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
