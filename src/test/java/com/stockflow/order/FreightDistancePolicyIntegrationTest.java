package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.domain.FreightDistancePolicy;
import com.stockflow.order.internal.service.FreightDistancePolicyService;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The shipping fee by distance band x m3 over HTTP with security on (pricing plan 2026-12-03 section 2): the policy the
 * Sales Manager keeps as versions (its change log), the warehouses' departure points, and the estimate Sales ask for.
 * The versions are append-only, so a test that changes the figures leaves a version putting the plan's figures back;
 * the departure point and the kept distances a test writes are deleted afterwards. Goong has no key in tests, so a
 * distance not kept is UNAVAILABLE.
 */
@SecuredIntegrationTest
class FreightDistancePolicyIntegrationTest {

    private static final String POLICY = "/api/v1/freight-settings/distance-policy";
    private static final String ORIGINS = "/api/v1/freight-settings/origins";
    private static final BigDecimal ORIGIN_LAT = new BigDecimal("10.800000");
    private static final BigDecimal ORIGIN_LNG = new BigDecimal("106.650000");
    private static final BigDecimal DEST_LAT = new BigDecimal("10.776889");
    private static final BigDecimal DEST_LNG = new BigDecimal("106.700806");

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired FreightDistancePolicyService service;

    private SecuredMvc http;
    private StaffFixtures staff;
    private UUID manager;
    private UUID sales;
    private UUID warehouse;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        staff = new StaffFixtures(jdbc, tx, entityManager);
        manager = staff.staff("SALES_MANAGER");
        sales = staff.staff("SALES_STAFF");
        warehouse = staff.hcm();
        cleanUp();
        planFigures();
    }

    @AfterEach
    void tearDown() {
        cleanUp();
        planFigures();
    }

    /** The plan's figures in force (a save of the same figures writes nothing). */
    private void planFigures() {
        service.save(service.current().versionNo(), List.of(
                new FreightDistancePolicy.BandSpec("A", new BigDecimal("10"), new BigDecimal("30000"),
                        new BigDecimal("120000"), null),
                new FreightDistancePolicy.BandSpec("B", new BigDecimal("20"), new BigDecimal("50000"),
                        new BigDecimal("150000"), null),
                new FreightDistancePolicy.BandSpec("C", null, new BigDecimal("80000"), new BigDecimal("180000"),
                        new BigDecimal("4000"))), new BigDecimal("50000"), new BigDecimal("1000"),
                "test: the plan's figures back", manager);
    }

    private void cleanUp() {
        tx.executeWithoutResult(s -> {
            jdbc.update("DELETE FROM ordering.freight_origin WHERE warehouse_id = ?", warehouse);
            jdbc.update("DELETE FROM ordering.freight_road_distance WHERE origin_latitude = ? AND origin_longitude = ?",
                    ORIGIN_LAT, ORIGIN_LNG);
        });
    }

    // ---- the policy (2.3) ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("2.3: Sales read the policy and its versions but may not save one; a warehouse role reads nothing")
    void salesRead() throws Exception {
        int versionNo = service.current().versionNo();
        JsonNode current = data(as(Role.SALES_STAFF, sales, get(POLICY), null).andExpect(status().isOk()));
        assertThat(current.at("/versionNo").asInt()).isEqualTo(versionNo);
        assertThat(current.at("/bands")).hasSize(3);
        assertThat(current.at("/bands/0/fromKm").decimalValue()).isEqualByComparingTo("0");
        assertThat(current.at("/bands/2/toKm").isNull() || current.at("/bands/2/toKm").isMissingNode()).isTrue();
        assertThat(current.at("/bands/2/pricePerExtraKm").decimalValue()).isEqualByComparingTo("4000");
        as(Role.SALES_STAFF, sales, get(POLICY + "/versions"), null).andExpect(status().isOk());
        as(Role.SALES_STAFF, sales, put(POLICY), save(versionNo, "60000", "why")).andExpect(status().isForbidden());
        as(Role.WAREHOUSE_STAFF, staff.staff("WAREHOUSE_STAFF"), get(POLICY), null).andExpect(status().isForbidden());
        assertThat(service.current().versionNo()).isEqualTo(versionNo);
    }

    @Test
    @DisplayName("2.3: a save is a new version - who, when, why - and the old one stays readable; same figures, nothing")
    void managerSavesAVersion() throws Exception {
        int versionNo = service.current().versionNo();

        JsonNode saved = data(as(Role.SALES_MANAGER, manager, put(POLICY), save(versionNo, "60000", "Fuel went up"))
                .andExpect(status().isOk()));
        assertThat(saved.at("/versionNo").asInt()).isEqualTo(versionNo + 1);
        assertThat(saved.at("/minimumFee").decimalValue()).isEqualByComparingTo("60000");
        assertThat(saved.at("/note").asText()).isEqualTo("Fuel went up");
        assertThat(saved.at("/savedByName").asText()).isNotBlank();
        assertThat(saved.at("/savedAt").asText()).isNotBlank();

        JsonNode versions = data(as(Role.SALES_STAFF, sales, get(POLICY + "/versions").param("size", "2"), null)
                .andExpect(status().isOk()));
        assertThat(versions.at("/items/0/versionNo").asInt()).isEqualTo(versionNo + 1);
        assertThat(versions.at("/items/1/versionNo").asInt()).isEqualTo(versionNo);
        assertThat(versions.at("/items/1/minimumFee").decimalValue()).isEqualByComparingTo("50000");

        // The same figures again: 200, no new version.
        as(Role.SALES_MANAGER, manager, put(POLICY), save(versionNo + 1, "60000", "again"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.versionNo").value(versionNo + 1));
        assertThat(service.current().versionNo()).isEqualTo(versionNo + 1);
    }

    @Test
    @DisplayName("2.3: a stale version is 409; no reason, band ends that do not rise, or a 0 step are 400")
    void saveRefusals() throws Exception {
        int versionNo = service.current().versionNo();
        as(Role.SALES_MANAGER, manager, put(POLICY), save(versionNo + 5, "60000", "stale"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));

        as(Role.SALES_MANAGER, manager, put(POLICY), save(versionNo, "60000", "   ")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));

        Map<String, Object> notRising = save(versionNo, "60000", "bad ends");
        bandsOf(notRising).get(1).put("toKm", new BigDecimal("5"));
        as(Role.SALES_MANAGER, manager, put(POLICY), notRising).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));

        Map<String, Object> zeroStep = save(versionNo, "60000", "bad step");
        zeroStep.put("roundingStep", BigDecimal.ZERO);
        as(Role.SALES_MANAGER, manager, put(POLICY), zeroStep).andExpect(status().isBadRequest());

        assertThat(service.current().versionNo()).isEqualTo(versionNo);
    }

    // ---- departure points and the estimate (2.1, 2.2) -----------------------------------------------------------------

    @Test
    @DisplayName("2.2: the Sales Manager sets a warehouse's departure point once; a second set is 409 "
            + "FREIGHT_ORIGIN_LOCKED; Sales may not set it")
    void origins() throws Exception {
        JsonNode before = originOf(data(as(Role.SALES_STAFF, sales, get(ORIGINS), null).andExpect(status().isOk())));
        assertThat(before.at("/version").isNull() || before.at("/version").isMissingNode()).isTrue();

        as(Role.SALES_STAFF, sales, put(ORIGINS + "/" + warehouse), origin(null)).andExpect(status().isForbidden());
        JsonNode set = data(as(Role.SALES_MANAGER, manager, put(ORIGINS + "/" + warehouse), origin(null))
                .andExpect(status().isOk()));
        assertThat(set.at("/latitude").decimalValue()).isEqualByComparingTo(ORIGIN_LAT);
        assertThat(set.at("/geoSource").asText()).isEqualTo("GOONG");
        assertThat(set.at("/updatedByName").asText()).isNotBlank();

        // Owner decision 2026-12-04: set once. The same point again, another point, a dragged pin, with or without
        // the version read: all refused, and the point stays.
        as(Role.SALES_MANAGER, manager, put(ORIGINS + "/" + warehouse), origin(null))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("FREIGHT_ORIGIN_LOCKED"));
        Map<String, Object> moved = origin(set.at("/version").asLong());
        moved.put("latitude", new BigDecimal("10.900000"));
        moved.put("geoSource", "PIN");
        as(Role.SALES_MANAGER, manager, put(ORIGINS + "/" + warehouse), moved)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("FREIGHT_ORIGIN_LOCKED"));
        JsonNode after = originOf(data(as(Role.SALES_STAFF, sales, get(ORIGINS), null).andExpect(status().isOk())));
        assertThat(after.at("/latitude").decimalValue()).isEqualByComparingTo(ORIGIN_LAT);
        assertThat(after.at("/geoSource").asText()).isEqualTo("GOONG");
        assertThat(after.at("/version").asLong()).isEqualTo(set.at("/version").asLong());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.freight_origin_change WHERE warehouse_id = ?",
                Long.class, warehouse)).isEqualTo(1L);
        // The database says the same (tg_freight_origin_set_once).
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.freight_origin SET latitude = 10.9 WHERE warehouse_id = ?", warehouse))))
                .hasMessageContaining("tg_freight_origin_set_once");

        as(Role.SALES_MANAGER, manager, put(ORIGINS + "/" + Identifiers.newId()), origin(null))
                .andExpect(status().isNotFound());
        Map<String, Object> abroad = origin(set.at("/version").asLong());
        abroad.put("latitude", new BigDecimal("48.85"));
        abroad.put("longitude", new BigDecimal("2.35"));
        as(Role.SALES_MANAGER, manager, put(ORIGINS + "/" + warehouse), abroad).andExpect(status().isBadRequest());

        // Pricing round 2 item 9: the point set is logged - no point before, the point after, who set it.
        JsonNode changes = data(as(Role.SALES_MANAGER, manager, get(ORIGINS + "/changes"), null)
                .andExpect(status().isOk()));
        JsonNode logged = null;
        for (JsonNode row : changes) {
            if (row.at("/warehouseId").asText().equals(warehouse.toString())) {
                logged = row;
                break;
            }
        }
        assertThat(logged).as("the change of warehouse %s logged", warehouse).isNotNull();
        assertThat(logged.at("/latitudeAfter").decimalValue()).isEqualByComparingTo(ORIGIN_LAT);
        assertThat(logged.at("/latitudeBefore").isNull() || logged.at("/latitudeBefore").isMissingNode()).isTrue();
        assertThat(logged.at("/changedBy").asText()).isEqualTo(manager.toString());
    }

    @Test
    @DisplayName("2.2: no departure point, no destination point or no Goong answer give no fee, only why")
    void noDistance() throws Exception {
        JsonNode noOrigin = estimate(warehouse, DEST_LAT, DEST_LNG, null, batch("10.58"));
        assertThat(noOrigin.at("/distanceStatus").asText()).isEqualTo("NO_ORIGIN");
        assertThat(noOrigin.at("/total").isNull() || noOrigin.at("/total").isMissingNode()).isTrue();

        setOrigin();
        JsonNode noDestination = estimate(warehouse, null, null, null, batch("10.58"));
        assertThat(noDestination.at("/distanceStatus").asText()).isEqualTo("NO_DESTINATION");
        JsonNode unavailable = estimate(warehouse, DEST_LAT, DEST_LNG, null, batch("10.58"));
        assertThat(unavailable.at("/distanceStatus").asText()).isEqualTo("UNAVAILABLE");
        assertThat(unavailable.at("/total").isNull() || unavailable.at("/total").isMissingNode()).isTrue();
    }

    @Test
    @DisplayName("2.1: a kept road distance of 14 km prices the plan's example at 1,637,000; a chosen band charges no km")
    void estimates() throws Exception {
        setOrigin();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.freight_road_distance (id, origin_latitude, origin_longitude, destination_latitude,
                       destination_longitude, distance_m, source, fetched_at)
                VALUES (?, ?, ?, ?, ?, 14000, 'GOONG', NOW())""", Identifiers.newId(), ORIGIN_LAT, ORIGIN_LNG,
                DEST_LAT, DEST_LNG));

        JsonNode road = estimate(warehouse, DEST_LAT, DEST_LNG, null, batch("10.58"), batch("0.05"));
        assertThat(road.at("/distanceStatus").asText()).isEqualTo("ROAD");
        assertThat(road.at("/distanceKm").decimalValue()).isEqualByComparingTo("14.0");
        assertThat(road.at("/bandCode").asText()).isEqualTo("B");
        assertThat(road.at("/policyVersionNo").asInt()).isEqualTo(service.current().versionNo());
        assertThat(road.at("/batches/0/fee").decimalValue()).isEqualByComparingTo("1637000");
        // 50,000 + 150,000 x 0.05 = 57,500: above the minimum, rounded up to 58,000.
        assertThat(road.at("/batches/1/minimumApplied").asBoolean()).isFalse();
        assertThat(road.at("/batches/1/fee").decimalValue()).isEqualByComparingTo("58000");
        assertThat(road.at("/total").decimalValue()).isEqualByComparingTo("1695000");

        // 50,000 + 150,000 x 1 = 200,000.
        JsonNode chosen = estimate(null, null, null, "B", batch("1"));
        assertThat(chosen.at("/bandChosenByHand").asBoolean()).isTrue();
        assertThat(chosen.at("/distanceStatus").isNull() || chosen.at("/distanceStatus").isMissingNode()).isTrue();
        assertThat(chosen.at("/total").decimalValue()).isEqualByComparingTo("200000");

        // Pricing round 2 item 6: the open band C charges per km - by hand it has no km, so it is refused; and a band by
        // hand over a route with a road distance is refused too.
        as(Role.SALES_STAFF, sales, post(POLICY + "/estimate"), estimateBody(null, null, null, "C", batch("1")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("bandCode"));
        as(Role.SALES_STAFF, sales, post(POLICY + "/estimate"),
                estimateBody(warehouse, DEST_LAT, DEST_LNG, "A", batch("1")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("distanceBandCode"));

        // An unknown band, neither warehouse nor band, or a batch of 0 m3: 400.
        for (Map<String, Object> bad : List.of(estimateBody(null, null, null, "Z", batch("1")),
                estimateBody(null, null, null, null, batch("1")),
                estimateBody(null, null, null, "A", batch("0")))) {
            as(Role.SALES_STAFF, sales, post(POLICY + "/estimate"), bad).andExpect(status().isBadRequest());
        }
    }

    @Test
    @DisplayName("2.1: a batch given by cartons takes each SKU's carton L x W x H; a carton with no size is 400")
    void cartons() throws Exception {
        UUID customerId = Identifiers.newId();
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                VALUES (?, ?, 'Cong ty Van Chuyen', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                customerId, portalUser, "freight-" + customerId + "@example.com"));
        CustomerSkuRows.Issued issued = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 50);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE inventory.uom_conversions SET length_cm = NULL,"
                + " width_cm = NULL, height_cm = NULL WHERE id = ?", issued.uomConversionId()));

        Map<String, Object> byCartons = new LinkedHashMap<>();
        byCartons.put("cartons", Map.of(issued.sku(), 200));
        as(Role.SALES_STAFF, sales, post(POLICY + "/estimate"), estimateBody(null, null, null, "B", byCartons))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));

        // 46 x 46 x 25 cm = 0.0529 m3; 200 cartons = 10.58 m3 - the plan's example.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE inventory.uom_conversions SET length_cm = 46, width_cm = 46,"
                + " height_cm = 25 WHERE id = ?", issued.uomConversionId()));
        JsonNode priced = estimate(null, null, null, "B", byCartons);
        assertThat(priced.at("/batches/0/volumeM3").decimalValue()).isEqualByComparingTo("10.58");
        assertThat(priced.at("/total").decimalValue()).isEqualByComparingTo("1637000");
    }

    @Test
    @DisplayName("2026-12-04: a point the Sales Manager dragged the pin to is set as PIN")
    void pinIsAccepted() throws Exception {
        Map<String, Object> pin = origin(null);
        pin.put("geoSource", "PIN");
        JsonNode set = data(as(Role.SALES_MANAGER, manager, put(ORIGINS + "/" + warehouse), pin)
                .andExpect(status().isOk()));
        assertThat(set.at("/geoSource").asText()).isEqualTo("PIN");
        assertThat(jdbc.queryForObject("SELECT geo_source FROM ordering.freight_origin WHERE warehouse_id = ?",
                String.class, warehouse)).isEqualTo("PIN");
        Map<String, Object> other = origin(null);
        other.put("geoSource", "MANUAL");
        tx.executeWithoutResult(s -> jdbc.update("DELETE FROM ordering.freight_origin WHERE warehouse_id = ?",
                warehouse));
        as(Role.SALES_MANAGER, manager, put(ORIGINS + "/" + warehouse), other).andExpect(status().isBadRequest());
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    private void setOrigin() throws Exception {
        as(Role.SALES_MANAGER, manager, put(ORIGINS + "/" + warehouse), origin(null)).andExpect(status().isOk());
    }

    private JsonNode originOf(JsonNode list) {
        for (JsonNode row : list) {
            if (row.at("/warehouseId").asText().equals(warehouse.toString())) {
                return row;
            }
        }
        throw new AssertionError("warehouse " + warehouse + " not listed");
    }

    private static Map<String, Object> save(int versionNo, String minimumFee, String note) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("versionNo", versionNo);
        body.put("bands", new ArrayList<>(List.of(band("A", "10", "30000", "120000", null),
                band("B", "20", "50000", "150000", null), band("C", null, "80000", "180000", "4000"))));
        body.put("minimumFee", new BigDecimal(minimumFee));
        body.put("roundingStep", new BigDecimal("1000"));
        body.put("note", note);
        return body;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> bandsOf(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("bands");
    }

    private static Map<String, Object> band(String code, String toKm, String drop, String m3, String extraKm) {
        Map<String, Object> band = new LinkedHashMap<>();
        band.put("code", code);
        band.put("toKm", toKm == null ? null : new BigDecimal(toKm));
        band.put("dropFee", new BigDecimal(drop));
        band.put("pricePerM3", new BigDecimal(m3));
        band.put("pricePerExtraKm", extraKm == null ? null : new BigDecimal(extraKm));
        return band;
    }

    private static Map<String, Object> origin(Long version) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("address", "Kho HCM");
        body.put("latitude", ORIGIN_LAT);
        body.put("longitude", ORIGIN_LNG);
        body.put("geoSource", "GOONG");
        return body;
    }

    private static Map<String, Object> batch(String m3) {
        Map<String, Object> batch = new LinkedHashMap<>();
        batch.put("volumeM3", new BigDecimal(m3));
        return batch;
    }

    @SafeVarargs
    private static Map<String, Object> estimateBody(UUID warehouseId, BigDecimal lat, BigDecimal lng, String band,
                                                    Map<String, Object>... batches) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("warehouseId", warehouseId);
        body.put("latitude", lat);
        body.put("longitude", lng);
        body.put("geoSource", lat == null ? null : "GOONG");
        body.put("bandCode", band);
        body.put("batches", List.of(batches));
        return body;
    }

    @SafeVarargs
    private JsonNode estimate(UUID warehouseId, BigDecimal lat, BigDecimal lng, String band,
                              Map<String, Object>... batches) throws Exception {
        return data(as(Role.SALES_STAFF, sales, post(POLICY + "/estimate"),
                estimateBody(warehouseId, lat, lng, band, batches)).andExpect(status().isOk()));
    }

    private ResultActions as(Role role, UUID user, MockHttpServletRequestBuilder request, Object body)
            throws Exception {
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
        }
        return http.asRole(role, user, request);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsString()).at("/data");
    }
}
