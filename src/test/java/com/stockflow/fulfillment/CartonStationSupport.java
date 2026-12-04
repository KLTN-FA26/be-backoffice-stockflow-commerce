package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.support.DemoData;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * What an integration test does at the carton check station (team plan 4C-6, kltn-docs 08 §4) to turn a picked task into
 * a shipment READY_TO_DISPATCH: start the check, issue the labels, scan the LPN and then the label of every carton the task picked, print the set (the scans stay while the endpoints do; "Đã kiểm thùng" needs only the print, XUAT3-KT), and complete.
 * It replaces the repack station's "open a package, scan the SKU, seal it" that every dispatch test used before.
 *
 * <p>A label is refused for a carton whose spec declares no size (08 BR-07). The demo cups' cartons are measured
 * (V20261206000100) but small; a test that needs the big carton its truck maths was written for makes a SKU of its own
 * and gives it that size ({@link #giveCartonsASize}). The demo SKUs themselves are never changed here.</p>
 */
final class CartonStationSupport {

    /** Sends a request as the worker of the test (each test class has its own token handling). */
    @FunctionalInterface
    interface Worker {
        ResultActions call(MockHttpServletRequestBuilder request) throws Exception;
    }

    static final String BASE = "/api/v1/fulfillment";

    private CartonStationSupport() { }

    /**
     * The size and full weight of the big carton the load tests were measured with (215 x 95 x 90 cm, 52.5 kg), on the
     * carton spec of {@code sku}: a SKU the test made itself ({@code CustomerSkuRows.like}), never a demo SKU - every
     * integration test shares one database, and a demo SKU resized here would change what the next class reads.
     */
    static void giveCartonsASize(TransactionTemplate tx, JdbcTemplate jdbc, String sku) {
        tx.executeWithoutResult(s -> size(jdbc, sku, "215", "95", "90", "52.5"));
    }

    /**
     * Heavy cartons of {@code sku} (say 1 200 kg), a SKU the test made itself: a 2.5 t truck (4 300 mm inside, a carton
     * is 2 150 mm long once {@link #giveCartonsASize} has run) carries two of them by weight and by length - not three -
     * so a shipment of four cartons needs two trucks with two cartons each. (A carton this long is too long for two to
     * stand side by side in a 1.25 t truck, which carries one: four trucks.)
     */
    static void giveHeavyCartons(TransactionTemplate tx, JdbcTemplate jdbc, String sku, BigDecimal kg) {
        requireOwn(sku);
        tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE inventory.uom_conversions u SET weight_kg = ?
                  FROM inventory.inventory_items i
                 WHERE i.variant_id = u.variant_id AND i.sku = ? AND u.active""", kg, sku));
    }

    /** The carton spec of {@code sku}, a SKU the test made itself, declares no size: for a test of unmeasured cartons. */
    static void clearCartonSize(TransactionTemplate tx, JdbcTemplate jdbc, String sku) {
        requireOwn(sku);
        tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE inventory.uom_conversions u SET length_cm = NULL, width_cm = NULL, height_cm = NULL, weight_kg = NULL
                  FROM inventory.inventory_items i
                 WHERE i.variant_id = u.variant_id AND i.sku = ? AND u.active""", sku));
    }

    /** The manager corrects the SKU's carton spec (08 edge case: the real carton differs from the declared one). */
    static void correctCartonSize(TransactionTemplate tx, JdbcTemplate jdbc, String sku, String length, String width,
                                  String height, String weight) {
        tx.executeWithoutResult(s -> size(jdbc, sku, length, width, height, weight));
    }

    private static void size(JdbcTemplate jdbc, String sku, String length, String width, String height, String weight) {
        requireOwn(sku);
        jdbc.update("""
                UPDATE inventory.uom_conversions u SET length_cm = ?::numeric, width_cm = ?::numeric,
                       height_cm = ?::numeric, weight_kg = ?::numeric
                  FROM inventory.inventory_items i
                 WHERE i.variant_id = u.variant_id AND i.sku = ? AND u.active""",
                length, width, height, weight, sku);
    }

    /** The demo SKUs are read by every class on the shared database: a fixture changes only a SKU of the test's own. */
    private static void requireOwn(String sku) {
        if (DemoData.SKU_STOCKED.equals(sku) || DemoData.SKU_QUARANTINED.equals(sku)
                || DemoData.BLANK_CUP.equals(sku)) {
            throw new IllegalArgumentException("A demo SKU is shared by every integration test; make one with "
                    + "CustomerSkuRows.like and change that: " + sku);
        }
    }

    /** The LPNs the task picked, in walking order. */
    static List<String> pickedLpns(JdbcTemplate jdbc, UUID task) {
        return jdbc.queryForList("SELECT lpn FROM fulfillment.pick_line WHERE pick_id = ? AND status = 'PICKED' "
                + "ORDER BY sequence_no, id", String.class, task);
    }

    static ResultActions post(Worker worker, String url, String body) throws Exception {
        return worker.call(body == null ? org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(url)
                : org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(url)
                .contentType("application/json").content(body));
    }

    /**
     * Starts the check - which issues the shipping labels itself (LC-MOBPHAT-0212); the {@code carton-labels} call the
     * web station still makes right after is a retry that changes nothing - and scans the LPN of every picked carton:
     * all of them are CHECKED, their labels printed and not yet scanned ({@link #labelAll}).
     */
    static void startAndScanAll(Worker worker, JdbcTemplate jdbc, UUID task) throws Exception {
        post(worker, BASE + "/tasks/" + task + "/packing-start", null).andExpect(status().isOk());
        post(worker, BASE + "/tasks/" + task + "/carton-labels", null).andExpect(status().isOk());
        for (String lpn : pickedLpns(jdbc, task)) {
            post(worker, BASE + "/tasks/" + task + "/carton-checks", "{\"lpn\":\"" + lpn + "\"}")
                    .andExpect(status().isOk());
        }
    }

    /**
     * The second scan of every carton the task picked and still holds (LC-KHOP-0212): its LPN, then the code on its
     * label ({@code <label code>-V<version>}); the carton is LABELED. Removed cartons are skipped.
     */
    static void labelAll(Worker worker, JdbcTemplate jdbc, UUID task) throws Exception {
        // Labels are issued at the start; a carton added since (a replacement) gets its own now, a repeat changes nothing.
        post(worker, BASE + "/tasks/" + task + "/carton-labels", null).andExpect(status().isOk());
        for (java.util.Map<String, Object> carton : jdbc.queryForList("SELECT p.lpn, p.label_code || '-V' || p.label_version AS barcode "
                + "FROM fulfillment.package p JOIN fulfillment.pack k ON k.id = p.pack_id WHERE k.pick_id = ? "
                + "AND p.status IN ('CHECKED', 'LABELED') AND p.label_version > 0 ORDER BY p.package_no", task)) {
            String lpn = (String) carton.get("lpn");
            post(worker, BASE + "/tasks/" + task + "/carton-checks", "{\"lpn\":\"" + lpn + "\"}")
                    .andExpect(status().isOk());
            post(worker, BASE + "/tasks/" + task + "/carton-label-scans", "{\"lpn\":\"" + lpn + "\",\"labelCode\":\""
                    + carton.get("barcode") + "\"}").andExpect(status().isOk());
        }
        printSet(worker, jdbc, task);
    }

    /**
     * "In bộ mẫu in" (XUAT3-KT): the session's set of labels printed, which "Đã kiểm thùng" asks for - once the check has
     * a carton to print (a task whose cartons all left, or were all removed, has none and is not asked).
     */
    static void printSet(Worker worker, JdbcTemplate jdbc, UUID task) throws Exception {
        Long toPrint = jdbc.queryForObject("SELECT count(*) FROM fulfillment.package p JOIN fulfillment.pack k "
                + "ON k.id = p.pack_id WHERE k.pick_id = ? AND p.status <> 'REMOVED' AND p.shipment_id IS NULL", Long.class,
                task);
        if (toPrint != null && toPrint > 0) {
            worker.call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .post(BASE + "/tasks/" + task + "/print-set").header("Accept", "application/pdf, application/json"))
                    .andExpect(status().isOk());
        }
    }

    /** What the label of the task's carton carries: {@code <label code>-V<version>}. */
    static String labelBarcode(JdbcTemplate jdbc, UUID task, String lpn) {
        return jdbc.queryForObject("SELECT p.label_code || '-V' || p.label_version FROM fulfillment.package p "
                + "JOIN fulfillment.pack k ON k.id = p.pack_id WHERE k.pick_id = ? AND p.lpn = ? AND p.label_version > 0",
                String.class, task, lpn);
    }

    /**
     * The whole station for a picked task: start, scan, label, complete with {@code completionBody} (null for a
     * complete order). Returns the completion's answer.
     */
    static JsonNode complete(Worker worker, JdbcTemplate jdbc, ObjectMapper json, UUID task, String completionBody)
            throws Exception {
        startAndScanAll(worker, jdbc, task);
        labelAll(worker, jdbc, task);
        return completeOnly(worker, json, task, completionBody);
    }

    /** Completes a task whose cartons are all labelled or removed already. */
    static JsonNode completeOnly(Worker worker, ObjectMapper json, UUID task, String completionBody) throws Exception {
        String reply = post(worker, BASE + "/tasks/" + task + "/packing-completion", completionBody == null ? "{}"
                : completionBody).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(reply).path("data");
    }

    /** {@link #complete} and the id of the shipment it made. */
    static UUID ship(Worker worker, JdbcTemplate jdbc, ObjectMapper json, UUID task, String completionBody)
            throws Exception {
        return UUID.fromString(complete(worker, jdbc, json, task, completionBody).path("shipmentId").asText());
    }

    /**
     * Several shipments of one order, which the old repack station made one completion at a time. At the check station
     * every carton the task picked is labelled before it completes and one completion ships them all, so a test that
     * needs the order to leave in parts completes once and lets this hand the cartons out to shipments of its own - the
     * way a delivery batch (team plan 4B-8) will - by the plain rows a completion writes: a shipment READY_TO_DISPATCH
     * and the {@code shipment_id} of its cartons.
     *
     * <p>{@link #ship} takes the next {@code cartons} cartons of the task. The first call runs the station for the
     * whole task and keeps that shipment for its own cartons; the cartons left over wait without a shipment until a
     * later call claims them. Every shipment but the last is partial, with a note.</p>
     */
    static final class Parts {

        private final Worker worker;
        private final TransactionTemplate tx;
        private final JdbcTemplate jdbc;
        private final ObjectMapper json;
        private final java.util.Map<UUID, Integer> shipped = new java.util.HashMap<>();
        private final java.util.Map<UUID, UUID> first = new java.util.HashMap<>();

        Parts(Worker worker, TransactionTemplate tx, JdbcTemplate jdbc, ObjectMapper json) {
            this.worker = worker;
            this.tx = tx;
            this.jdbc = jdbc;
            this.json = json;
        }

        /** The next shipment of the task: {@code cartons} of its cartons, partial when some are left for later. */
        UUID ship(UUID task, int cartons) throws Exception {
            boolean firstCall = !first.containsKey(task);
            if (firstCall) {
                first.put(task, CartonStationSupport.ship(worker, jdbc, json, task, null));
            }
            UUID whole = first.get(task);
            List<UUID> all = jdbc.queryForList("SELECT p.id FROM fulfillment.package p JOIN fulfillment.pack k ON k.id = p.pack_id "
                    + "WHERE k.pick_id = ? AND p.status = 'LABELED' ORDER BY p.package_no", UUID.class, task);
            int done = shipped.getOrDefault(task, 0);
            List<UUID> mine = all.subList(done, Math.min(all.size(), done + cartons));
            if (mine.isEmpty()) {
                throw new IllegalStateException("The task has no carton left to ship");
            }
            boolean more = done + mine.size() < all.size();
            UUID shipment = firstCall ? whole : UUID.randomUUID();
            tx.executeWithoutResult(t -> {
            if (firstCall) {
                jdbc.update("UPDATE fulfillment.package SET shipment_id = NULL WHERE shipment_id = ?", whole);
            } else {
                jdbc.update("""
                        INSERT INTO fulfillment.shipment (id, pack_id, order_id, status, code, warehouse_id, ready_at, ready_by,
                                                          package_count, created_at)
                        SELECT ?, pack_id, order_id, 'READY_TO_DISPATCH', substr(code, 1, length(code) - 1) || ?,
                               warehouse_id, NOW(), ready_by, 1, NOW()
                          FROM fulfillment.shipment WHERE id = ?""", shipment, String.valueOf(done + 1), whole);
                jdbc.update("""
                        INSERT INTO fulfillment.shipment_event (id, shipment_id, status, occurred_at, source)
                        VALUES (gen_random_uuid(), ?, 'READY_TO_DISPATCH', NOW(), 'MANUAL')""", shipment);
            }
            for (UUID carton : mine) {
                jdbc.update("UPDATE fulfillment.package SET shipment_id = ? WHERE id = ?", shipment, carton);
            }
            jdbc.update("UPDATE fulfillment.shipment SET package_count = ?, partial = ?, partial_note = ? WHERE id = ?",
                    mine.size(), more, more ? "part of the order (test)" : null, shipment);
            });
            shipped.put(task, done + mine.size());
            return shipment;
        }
    }
}
