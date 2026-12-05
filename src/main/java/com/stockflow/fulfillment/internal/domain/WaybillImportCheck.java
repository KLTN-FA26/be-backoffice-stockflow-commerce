package com.stockflow.fulfillment.internal.domain;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Checks each line of a vehicle import against the loads it names (kltn-docs 09 §4.4 step 2, BR-25; E18: the valid
 * lines are applied, the others kept with their reason; owner decision 04/12/2026: a line is a booking - load code,
 * plate, driver, phone and agreed price - and the system makes the waybill number). Pure: the service reads the
 * facts, and applies each line through the booking itself.
 *
 * <p>In order, a line is an error when: a cell is missing, a cell is too long, the price is not a whole number of VND;
 * no load has the code, or the load is of a warehouse the importer is not assigned to; another line names the same
 * load; the load is cancelled, has left or is loading; its plan is not confirmed; it would change a booking the
 * dispatcher did not confirm changing (BR-25: an overwrite is shown in the preview first). Otherwise it is
 * {@link Outcome#NEW} (the vehicle is booked), {@link Outcome#OVERWRITE} (a booked vehicle's details are replaced) or
 * {@link Outcome#SAME} (nothing changes).</p>
 *
 * <p>Only a line that names a load the importer may see, with every cell well formed, counts towards another line
 * being a repeat: a line refused for something else neither refuses a good line nor tells the importer anything about
 * a load of another warehouse.</p>
 */
public final class WaybillImportCheck {

    private static final int PLATE_MAX = 20;
    private static final int NAME_MAX = 120;
    private static final int PHONE_MAX = 32;
    /** Whole VND, with or without thousands separators ("1500000", "1.500.000", "1,500,000"), at most 13 digits. */
    private static final Pattern PRICE = Pattern.compile("^(\\d{1,13}|\\d{1,3}([.,]\\d{3}){1,4})$");

    private WaybillImportCheck() {
    }

    /** What a line comes to. */
    public enum Outcome { NEW, OVERWRITE, SAME, ERROR }

    /**
     * Why a line is not applied. The values of the waybill import of before (INVALID_WAYBILL, LOAD_NOT_BOOKED,
     * DUPLICATE_IN_FILE, DUPLICATE_IN_CARRIER, WAYBILL_FROM_CARRIER_API) are history only: rows already written have
     * them.
     */
    public enum Problem {
        MISSING_FIELDS, INVALID_VEHICLE_DETAILS, INVALID_PRICE, LOAD_NOT_FOUND, LOAD_OUT_OF_SCOPE, LOAD_REPEATED,
        LOAD_CANCELLED, LOAD_LEFT, LOAD_LOADING, PLAN_NOT_CONFIRMED, OVERWRITE_NOT_CONFIRMED
    }

    /**
     * What a line needs to know of its load.
     *
     * @param planConfirmed the load's plan is CONFIRMED (a vehicle is booked only then)
     * @param inScope       of the warehouse the importer chose and is assigned to
     */
    public record LoadFacts(UUID loadId, String code, LoadStatus status, String vehiclePlate, String driverName,
                            String driverPhone, BigDecimal bookedPrice, String waybillNo, boolean planConfirmed,
                            boolean inScope) {
    }

    /**
     * A line's verdict.
     *
     * @param load    its load when one has the code and is in scope; null otherwise
     * @param problem why it is not applied; null unless {@link Outcome#ERROR}
     * @param price   the agreed price the line gives, when it is well formed
     */
    public record Verdict(WaybillImportFile.Row row, Outcome outcome, Problem problem, LoadFacts load,
                          BigDecimal price) {

        public boolean applies() {
            return outcome != Outcome.ERROR;
        }
    }

    /**
     * @param loads               the loads the file names, by code (a code missing here names no load)
     * @param confirmedOverwrites the lines whose overwrite the dispatcher confirmed after the preview; null on the
     *                            preview itself, where an overwrite is shown, not refused
     */
    public static List<Verdict> check(List<WaybillImportFile.Row> rows, Map<String, LoadFacts> loads,
                                      Set<Integer> confirmedOverwrites) {
        Map<String, Integer> perLoad = new HashMap<>();
        for (WaybillImportFile.Row row : rows) {
            LoadFacts load = row.loadCode() == null ? null : loads.get(row.loadCode());
            if (early(row, load) == null) {
                perLoad.merge(load.code(), 1, Integer::sum);
            }
        }
        List<Verdict> verdicts = new ArrayList<>();
        for (WaybillImportFile.Row row : rows) {
            verdicts.add(verdict(row, loads, perLoad, confirmedOverwrites));
        }
        return verdicts;
    }

    /** The agreed price of a cell: whole VND, or null when it is not one. */
    public static BigDecimal price(String cell) {
        if (cell == null || !PRICE.matcher(cell.strip()).matches()) {
            return null;
        }
        return new BigDecimal(cell.strip().replace(".", "").replace(",", ""));
    }

    /** The problems a line has on its own, before any other line or load is looked at; null when it has none. */
    private static Problem early(WaybillImportFile.Row row, LoadFacts load) {
        if (row.loadCode() == null || row.vehiclePlate() == null || row.driverName() == null
                || row.driverPhone() == null || row.agreedPrice() == null) {
            return Problem.MISSING_FIELDS;
        }
        if (tooLong(row.vehiclePlate(), PLATE_MAX) || tooLong(row.driverName(), NAME_MAX)
                || tooLong(row.driverPhone(), PHONE_MAX)) {
            return Problem.INVALID_VEHICLE_DETAILS;
        }
        if (price(row.agreedPrice()) == null) {
            return Problem.INVALID_PRICE;
        }
        if (load == null) {
            return Problem.LOAD_NOT_FOUND;
        }
        return load.inScope() ? null : Problem.LOAD_OUT_OF_SCOPE;
    }

    private static Verdict verdict(WaybillImportFile.Row row, Map<String, LoadFacts> loads,
                                   Map<String, Integer> perLoad, Set<Integer> confirmedOverwrites) {
        LoadFacts load = row.loadCode() == null ? null : loads.get(row.loadCode());
        Problem early = early(row, load);
        if (early != null) {
            return error(row, early, null);
        }
        if (perLoad.getOrDefault(load.code(), 0) > 1) {
            return error(row, Problem.LOAD_REPEATED, load);
        }
        if (load.status() == LoadStatus.CANCELLED) {
            return error(row, Problem.LOAD_CANCELLED, load);
        }
        if (load.status() == LoadStatus.DISPATCHED) {
            return error(row, Problem.LOAD_LEFT, load);
        }
        if (load.status() == LoadStatus.LOADING) {
            return error(row, Problem.LOAD_LOADING, load);
        }
        if (!load.planConfirmed()) {
            return error(row, Problem.PLAN_NOT_CONFIRMED, load);
        }
        BigDecimal price = price(row.agreedPrice());
        Outcome outcome = load.status() == LoadStatus.PLANNED ? Outcome.NEW
                : same(row, load, price) ? Outcome.SAME : Outcome.OVERWRITE;
        if (outcome == Outcome.OVERWRITE && confirmedOverwrites != null
                && !confirmedOverwrites.contains(row.line())) {
            return error(row, Problem.OVERWRITE_NOT_CONFIRMED, load);
        }
        return new Verdict(row, outcome, null, load, price);
    }

    private static boolean same(WaybillImportFile.Row row, LoadFacts load, BigDecimal price) {
        return Objects.equals(row.vehiclePlate().strip(), load.vehiclePlate())
                && Objects.equals(row.driverName().strip(), load.driverName())
                && Objects.equals(row.driverPhone().strip(), load.driverPhone())
                && load.bookedPrice() != null && load.bookedPrice().compareTo(price) == 0;
    }

    private static Verdict error(WaybillImportFile.Row row, Problem problem, LoadFacts load) {
        return new Verdict(row, Outcome.ERROR, problem, load, null);
    }

    private static boolean tooLong(String value, int max) {
        return value != null && value.length() > max;
    }
}
