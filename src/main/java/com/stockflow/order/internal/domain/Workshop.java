package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A workshop of a warehouse (owner decision 2026-12-22, ADR-0023): it prints the production orders the Production
 * Coordinator gives it, into the warehouse it stands in, and keeps the plate sets it prints with. An internal unit, not a
 * partner: no address, no channel, nothing is sent to it from the system. A warehouse may have several; it prints what one
 * of its ACTIVE ones prints ({@code WarehousePrintCapability}).
 *
 * <p>It prints <b>only</b> the methods it declares, each with the minimum order quantity and lead time it may state
 * ({@link WorkshopPrintTerms}); what it leaves unstated is the method's default. Which methods may be declared (only ACTIVE
 * ones) is the service's to check: the methods belong to {@code product}. Its standard lead time - the days from sending a
 * production order to the goods in stock, default 14, open question B44 - is what the late warnings measure against (17
 * §4.12).</p>
 *
 * <p>Its warehouse and its code never change ({@code tg_workshop_kept}), and it is never deleted: production orders, plate
 * sets and their history name it. An INACTIVE one is given no new production order and is sent none; what it was sent
 * before goes on.</p>
 */
public final class Workshop {

    public enum Status { ACTIVE, INACTIVE }

    /** The default standard lead time (open question B44). */
    public static final int DEFAULT_LEAD_DAYS = 14;

    private static final int NAME_LENGTH = 200;
    private static final int PHONE_LENGTH = 32;
    private static final Pattern CODE = Pattern.compile("[A-Z0-9][A-Z0-9_-]{1,31}");

    private final UUID id;
    private final UUID warehouseId;
    private final String code;
    private String name;
    private String managerName;
    private String managerPhone;
    private int standardLeadDays;
    private Status status;
    /** The methods it prints, each with what it states for it; insertion order kept for a stable answer. */
    private Map<UUID, WorkshopPrintTerms> printMethods;
    /** Null while never stored. */
    private final Long version;

    /** Restores one as stored. */
    @SuppressWarnings("java:S107")
    public Workshop(UUID id, UUID warehouseId, String code, String name, String managerName, String managerPhone,
                    int standardLeadDays, Status status, Map<UUID, WorkshopPrintTerms> printMethods, Long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.warehouseId = Objects.requireNonNull(warehouseId, "warehouseId");
        this.code = Objects.requireNonNull(code, "code");
        this.name = name;
        this.managerName = managerName;
        this.managerPhone = managerPhone;
        this.standardLeadDays = standardLeadDays;
        this.status = Objects.requireNonNull(status, "status");
        this.printMethods = copy(printMethods);
        this.version = version;
    }

    /**
     * What the coordinator enters for a workshop.
     *
     * @param standardLeadDays null for the default (B44)
     * @param printMethods     what it prints, with what it states for each (null terms: nothing); empty: nothing
     */
    public record Details(String name, String managerName, String managerPhone, Integer standardLeadDays,
                          Map<UUID, WorkshopPrintTerms> printMethods) {
    }

    /**
     * A new workshop of {@code warehouseId}, ACTIVE. The code is upper-cased and is its own for good.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} for a code that is not 2-32 letters, digits, '-' or '_', or
     *         details that break a rule ({@link #change})
     */
    public static Workshop create(UUID warehouseId, String code, Details details) {
        String normalized = code == null ? "" : code.strip().toUpperCase(Locale.ROOT);
        if (!CODE.matcher(normalized).matches()) {
            throw invalid("A workshop's code is 2 to 32 letters, digits, '-' or '_', starting with a letter or digit");
        }
        Workshop workshop = new Workshop(Identifiers.newId(), warehouseId, normalized, null, null, null,
                DEFAULT_LEAD_DAYS, Status.ACTIVE, Map.of(), null);
        workshop.change(details);
        return workshop;
    }

    /**
     * New details, methods and figures replaced whole.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} for no name, a text too long, a lead time out of 1-365 days or a
     *         null method id
     */
    public void change(Details details) {
        String newName = text(details.name(), NAME_LENGTH, "name");
        if (newName == null) {
            throw invalid("A workshop has a name");
        }
        String newManager = text(details.managerName(), NAME_LENGTH, "manager's name");
        String newPhone = text(details.managerPhone(), PHONE_LENGTH, "manager's phone");
        int lead = details.standardLeadDays() == null ? DEFAULT_LEAD_DAYS : details.standardLeadDays();
        if (lead < 1 || lead > WorkshopPrintTerms.MAX_LEAD_TIME_DAYS) {
            throw invalid("The standard lead time is 1 to 365 days");
        }
        this.printMethods = copy(details.printMethods());
        this.name = newName;
        this.managerName = newManager;
        this.managerPhone = newPhone;
        this.standardLeadDays = lead;
    }

    /** Taken out of use, whatever it is still printing; nothing happens to one that is out of use already. */
    public void deactivate() {
        this.status = Status.INACTIVE;
    }

    public void activate() {
        this.status = Status.ACTIVE;
    }

    /** Whether it prints by the method of id {@code methodId}: only when it declares it. */
    public boolean prints(UUID methodId) {
        return printMethods.containsKey(methodId);
    }

    public boolean active() {
        return status == Status.ACTIVE;
    }

    private static Map<UUID, WorkshopPrintTerms> copy(Map<UUID, WorkshopPrintTerms> methods) {
        Map<UUID, WorkshopPrintTerms> copied = new LinkedHashMap<>();
        Objects.requireNonNull(methods, "printMethods").forEach((methodId, terms) -> {
            if (methodId == null) {
                throw invalid("A print method is named by its id");
            }
            copied.put(methodId, terms == null ? WorkshopPrintTerms.NONE : terms);
        });
        return Collections.unmodifiableMap(copied);
    }

    private static String text(String value, int max, String what) {
        String text = value == null || value.isBlank() ? null : value.strip();
        if (text != null && text.length() > max) {
            throw invalid("A workshop's " + what + " is at most " + max + " characters");
        }
        return text;
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, message);
    }

    public UUID id() { return id; }
    public UUID warehouseId() { return warehouseId; }
    public String code() { return code; }
    public String name() { return name; }
    /** Who runs it, printed on the production slip; null when not given. */
    public String managerName() { return managerName; }
    public String managerPhone() { return managerPhone; }
    public int standardLeadDays() { return standardLeadDays; }
    public Status status() { return status; }
    /** The print methods it prints with what it states for each; empty when it prints nothing. */
    public Map<UUID, WorkshopPrintTerms> printMethods() { return printMethods; }
    /** Null while never stored. */
    public Long version() { return version; }
}
