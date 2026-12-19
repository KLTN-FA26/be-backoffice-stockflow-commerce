package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Who makes the customers' printed goods (4A-1, kltn-docs 17 §4.3): the company's own workshop or a partner, handled
 * alike - they differ only in how a production order reaches them. Kept by the Production Coordinator, with the
 * producer's standard lead time (the days from sending an order to the goods at the warehouse, default 14, open
 * question B44), which the late warnings measure against (§4.12).
 *
 * <p>Never deleted: production orders name it. An INACTIVE producer takes no new production order.</p>
 *
 * <p>It declares the print methods its machines print, by id (design-3d-print plan §3.6, task 3.5;
 * {@code ordering.producer_print_method}). Declaring none means it takes every method: a producer registered before
 * methods existed, or one the coordinator has not asked yet, keeps receiving what it received. Which methods may be
 * declared (only ACTIVE ones) is the service's to check: the methods belong to {@code product}. For each method it
 * declares it may state its own minimum order quantity and lead time ({@link ProducerPrintTerms}); what it leaves
 * unstated is the method's default.</p>
 */
public final class Producer {

    /** 17 §4.3: a sheet (PDF) the coordinator hands over, or an e-mail the system sends; an API is for later. */
    public enum Channel { EMAIL, PDF }

    /** A producer as a production order shows it: its code, name and how to reach it (#526). */
    public record Contact(String code, String name, String channel, String email, String contactName,
                          String contactPhone) {
    }

    public enum Status { ACTIVE, INACTIVE }

    /** The default standard lead time (open question B44). */
    public static final int DEFAULT_LEAD_DAYS = 14;

    private static final BigDecimal MAX_LATITUDE = BigDecimal.valueOf(90);
    private static final BigDecimal MAX_LONGITUDE = BigDecimal.valueOf(180);

    private static final Pattern CODE =Pattern.compile("[A-Z0-9][A-Z0-9_-]{1,31}");

    private final UUID id;
    private final String code;
    private String name;
    private String contactName;
    private String contactPhone;
    private String email;
    private Channel channel;
    private int standardLeadDays;
    private Status status;
    private String note;
    /**
     * Where it prints (V20270421000200): what the Accountant prices a pricing request's freight from, so a route names
     * only a producer that has one. Null for a producer registered before it was asked; set by {@link #changeAddress} with its point.
     */
    private String address;
    /**
     * The point of {@link #address} as picked with Goong (V20270421009300), decimal degrees at 6 places: both or neither,
     * and only with an address ({@code ck_producer_coordinates_*}). Kept for the freight distance worked out later;
     * nothing reads them yet. Null for a producer whose address was given before they were asked.
     */
    private BigDecimal latitude;
    private BigDecimal longitude;
    /** The methods it declares, each with what it states for it; insertion order kept for a stable answer. */
    private Map<UUID, ProducerPrintTerms> printMethods;
    private final long version;

    /** Restores one as stored, with no address. */
    public Producer(UUID id, String code, String name, String contactName, String contactPhone, String email,
                    Channel channel, int standardLeadDays, Status status, String note,
                    Map<UUID, ProducerPrintTerms> printMethods, long version) {
        this(id, code, name, contactName, contactPhone, email, channel, standardLeadDays, status, note, null, null,
                null, printMethods, version);
    }

    /** Restores one as stored. */
    public Producer(UUID id, String code, String name, String contactName, String contactPhone, String email,
                    Channel channel, int standardLeadDays, Status status, String note, String address,
                    BigDecimal latitude, BigDecimal longitude,
                    Map<UUID, ProducerPrintTerms> printMethods, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.code = Objects.requireNonNull(code, "code");
        this.name = name;
        this.contactName = contactName;
        this.contactPhone = contactPhone;
        this.email = email;
        this.channel = Objects.requireNonNull(channel, "channel");
        this.standardLeadDays = standardLeadDays;
        this.status = Objects.requireNonNull(status, "status");
        this.note = note;
        this.address = address;
        this.latitude = latitude;
        this.longitude = longitude;
        this.printMethods = copy(Objects.requireNonNull(printMethods, "printMethods"));
        this.version = version;
    }

    /** What the coordinator enters for a producer. A null lead time is the default (B44). */
    public record Details(String name, String contactName, String contactPhone, String email, Channel channel,
                          Integer standardLeadDays, String note) {
    }

    /**
     * A new producer, ACTIVE. The code is upper-cased; it identifies the producer for good.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} for a code that is not 2-32 letters, digits, '-' or '_', or
     *         details that break a rule ({@link #edit})
     */
    public static Producer register(String code, Details details) {
        String normalized = code == null ? "" : code.strip().toUpperCase(Locale.ROOT);
        if (!CODE.matcher(normalized).matches()) {
            throw invalid("A producer's code is 2 to 32 letters, digits, '-' or '_', starting with a letter or digit");
        }
        Producer producer = new Producer(Identifiers.newId(), normalized, null, null, null, null, Channel.EMAIL,
                DEFAULT_LEAD_DAYS, Status.ACTIVE, null, Map.of(), 0L);
        producer.edit(details);
        return producer;
    }

    /**
     * New details: a name, a channel - an e-mail address when orders go by e-mail - and a lead time of 1 to 365 days.
     *
     * @throws BusinessException {@code VALIDATION_FAILED}
     */
    public void edit(Details details) {
        Objects.requireNonNull(details, "details");
        String newName = text(details.name(), 200);
        if (newName == null) {
            throw invalid("A producer has a name of at most 200 characters");
        }
        String newEmail = text(details.email(), 254);
        if (newEmail != null && !isEmail(newEmail)) {
            throw invalid("The e-mail address is not one");
        }
        Channel newChannel = details.channel() == null ? Channel.EMAIL : details.channel();
        if (newChannel == Channel.EMAIL && newEmail == null) {
            throw invalid("Orders go to the producer by e-mail: give its address, or choose the PDF channel");
        }
        int lead = details.standardLeadDays() == null ? DEFAULT_LEAD_DAYS : details.standardLeadDays();
        if (lead < 1 || lead > 365) {
            throw invalid("The standard lead time is 1 to 365 days");
        }
        this.name = newName;
        this.contactName = text(details.contactName(), 200);
        this.contactPhone = text(details.contactPhone(), 32);
        this.email = newEmail;
        this.channel = newChannel;
        this.standardLeadDays = lead;
        this.note = text(details.note(), 500);
    }

    /**
     * The print methods it can do from now on, replacing those declared; an empty set declares none, so it takes every
     * method again. What it stated for a method it keeps declaring is kept: a screen that sends only the ids must not
     * wipe the figures another screen entered. A method newly declared states nothing.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} for a null id among them
     */
    public void declarePrintMethods(Set<UUID> methodIds) {
        Objects.requireNonNull(methodIds, "methodIds");
        Map<UUID, ProducerPrintTerms> declared = new LinkedHashMap<>();
        for (UUID methodId : methodIds) {
            declared.put(methodId, printMethods.getOrDefault(methodId, ProducerPrintTerms.NONE));
        }
        declarePrintMethods(declared);
    }

    /**
     * The print methods it can do from now on, each with what it states for it (null terms: nothing stated), replacing
     * those declared and their figures whole; an empty map declares none.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} for a null id among them
     */
    public void declarePrintMethods(Map<UUID, ProducerPrintTerms> methods) {
        Objects.requireNonNull(methods, "methods");
        this.printMethods = copy(methods);
    }

    /**
     * What it states for the method of id {@code methodId}: {@link ProducerPrintTerms#NONE} when it states nothing,
     * does not declare the method, or declares none at all.
     */
    public ProducerPrintTerms printTermsOf(UUID methodId) {
        return printMethods.getOrDefault(methodId, ProducerPrintTerms.NONE);
    }

    private static Map<UUID, ProducerPrintTerms> copy(Map<UUID, ProducerPrintTerms> methods) {
        Map<UUID, ProducerPrintTerms> copied = new LinkedHashMap<>();
        methods.forEach((methodId, terms) -> {
            if (methodId == null) {
                throw invalid("A print method is named by its id");
            }
            copied.put(methodId, terms == null ? ProducerPrintTerms.NONE : terms);
        });
        return Collections.unmodifiableMap(copied);
    }

    /**
     * Whether it can print by the method of id {@code methodId}: always when it declares none (every method), else when
     * the method is among those it declares.
     */
    public boolean prints(UUID methodId) {
        return printMethods.isEmpty() || printMethods.containsKey(methodId);
    }

    /**
     * Where it prints from now on: 1 to 500 characters ({@code ck_producer_address}), with the point Goong gave it -
     * both coordinates or neither ({@code ck_producer_coordinates_pair}), latitude -90..90 and longitude -180..180
     * ({@code ck_producer_coordinates_range}), kept at 6 decimal places as stored. A producer's address is never taken
     * away once given - a route may name it - so a blank one is refused, not stored as none. A new address replaces
     * the point too: a point kept from the old text would place the new one wrongly.
     *
     * @throws BusinessException {@code VALIDATION_FAILED}
     */
    public void changeAddress(String newAddress, BigDecimal newLatitude, BigDecimal newLongitude) {
        String given = text(newAddress, 500);
        if (given == null) {
            throw invalid("A producer's address is 1 to 500 characters");
        }
        if (newLatitude == null && newLongitude == null) {
            this.address = given;
            this.latitude = null;
            this.longitude = null;
            return;
        }
        if (newLatitude == null || newLongitude == null) {
            throw invalid("A producer's address has both coordinates or neither");
        }
        if (newLatitude.abs().compareTo(MAX_LATITUDE) > 0 || newLongitude.abs().compareTo(MAX_LONGITUDE) > 0) {
            throw invalid("Latitude is -90 to 90 and longitude -180 to 180 degrees");
        }
        this.address = given;
        this.latitude = newLatitude.setScale(6, RoundingMode.HALF_UP);
        this.longitude = newLongitude.setScale(6, RoundingMode.HALF_UP);
    }

    /** Whether a pricing request's route may name it: ACTIVE, with an address to price the freight from. */
    public boolean routable() {
        return status == Status.ACTIVE && address != null;
    }

    /** Takes no new production order while INACTIVE; those it has are kept. */
    public void changeStatus(Status newStatus) {
        this.status = Objects.requireNonNull(newStatus, "status");
    }

    /** Whether a new production order may name it. */
    public boolean takesOrders() {
        return status == Status.ACTIVE;
    }

    /**
     * The shape {@code [^@\s]+@[^@\s]+\.[^@\s]+}: no whitespace, exactly one '@' with something before it, and a dot
     * after it with something on both sides. Checked in one pass over the characters rather than by that regular
     * expression, whose two {@code [^@\s]+} around the dot backtrack over each other: quadratic on a domain of many
     * dots (CodeQL {@code java/polynomial-redos}). The 254-character bound kept it cheap; this keeps it linear.
     */
    static boolean isEmail(String value) {
        int at = -1;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            // Java's \s: space, tab, line feed, vertical tab, form feed, carriage return.
            if (c == ' ' || c == '\t' || c == '\n' || c == '\013' || c == '\f' || c == '\r') {
                return false;
            }
            if (c == '@') {
                if (at >= 0) {
                    return false;
                }
                at = i;
            }
        }
        if (at < 1) {
            return false;
        }
        // A dot with at least one character of the domain before it and one after it.
        for (int i = at + 2; i < value.length() - 1; i++) {
            if (value.charAt(i) == '.') {
                return true;
            }
        }
        return false;
    }

    /** Trimmed, null when blank; refused when longer than {@code max}. */
    private static String text(String value, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.strip();
        if (trimmed.length() > max) {
            throw invalid("A text field is at most %d characters".formatted(max));
        }
        return trimmed;
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, message);
    }

    public UUID id() { return id; }
    public String code() { return code; }
    public String name() { return name; }
    public String contactName() { return contactName; }
    public String contactPhone() { return contactPhone; }
    public String email() { return email; }
    public Channel channel() { return channel; }
    public int standardLeadDays() { return standardLeadDays; }
    public Status status() { return status; }
    public String note() { return note; }
    public String address() { return address; }
    public BigDecimal latitude() { return latitude; }
    public BigDecimal longitude() { return longitude; }
    /** The print methods it declares; empty when it takes every method. */
    public Set<UUID> printMethodIds() { return printMethods.keySet(); }
    /** The print methods it declares with what it states for each; empty when it takes every method. */
    public Map<UUID, ProducerPrintTerms> printMethods() { return printMethods; }
    public long version() { return version; }
}
