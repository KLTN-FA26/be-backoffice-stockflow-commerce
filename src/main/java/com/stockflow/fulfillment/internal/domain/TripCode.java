package com.stockflow.fulfillment.internal.domain;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The trip code the system makes when a load plan is confirmed, one per trip (kltn-docs 09 §4.1, §4.4, BR-24; XR-2,
 * 10/12/2026), in the layout the waybill number had (owner decisions NC-2 and NC-2c, 04/12/2026):
 *
 * <pre>{@code <company>-<warehouse prefix>-<YYMMDD>-<3-digit sequence of the warehouse that day>-<check digit>}</pre>
 *
 * for example {@code SFC-HAN-261204-007-7}. The check digit is the Luhn digit of the digits of the date and the
 * sequence, {@code YYMMDD} and {@code 007} (the company and the warehouse code are not in it; owner decision NC-2c): a
 * code typed or scanned wrongly is then refused instead of finding another trip. Trips of before keep their
 * {@code LD-yyyyMMdd-nnnn} code, and their waybill numbers (this layout, or whatever was typed) stay as history;
 * {@link #hasShape} tells the kinds apart, so only a code of this shape is checked.
 *
 * <p>Pure Java. The sequence is the service's: one counter row per warehouse and day ({@code trip_code_counter}),
 * locked by the plan's confirmation.</p>
 */
public final class TripCode {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyMMdd", Locale.ROOT);

    /** {@code <company>-<prefix>-<YYMMDD>-<sequence>-<check digit>}; the sequence is 3 digits, wider past 999. */
    private static final Pattern SHAPE = Pattern.compile("^([A-Z0-9]{1,10})-([A-Z0-9]{1,10})-(\\d{6})-(\\d{3,})-(\\d)$");

    private TripCode() {
    }

    /**
     * @param company         the short code of the company ({@code stockflow.fulfillment.trip-code.company-code})
     * @param warehousePrefix the warehouse's prefix
     * @param day             the day the code is made (the plan confirmed), in Vietnam
     * @param sequence        1, 2, 3 ... of that warehouse on that day
     */
    public static String make(String company, String warehousePrefix, LocalDate day, int sequence) {
        if (sequence < 1) {
            throw new IllegalArgumentException("a sequence starts at 1");
        }
        String date = DAY.format(day);
        String body = "%s-%s-%s-%03d".formatted(company.toUpperCase(Locale.ROOT),
                warehousePrefix.toUpperCase(Locale.ROOT), date, sequence);
        return body + "-" + checkDigit(date + "%03d".formatted(sequence));
    }

    /** The Luhn digit of the digits in {@code text}, the rightmost of them doubled first (the digit itself is not in it). */
    public static int checkDigit(String text) {
        int sum = 0;
        boolean doubled = true;
        for (int i = text.length() - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                continue;
            }
            int digit = c - '0';
            if (doubled) {
                digit *= 2;
                if (digit > 9) {
                    digit -= 9;
                }
            }
            sum += digit;
            doubled = !doubled;
        }
        return (10 - sum % 10) % 10;
    }

    /** Whether {@code text} is laid out as a code the system makes (its check digit may still be wrong). */
    public static boolean hasShape(String text) {
        return text != null && SHAPE.matcher(text.strip().toUpperCase(Locale.ROOT)).matches();
    }

    /**
     * Whether {@code text} is a code the system made: the shape, and the check digit that goes with the rest.
     * False for a code of the old kind, whatever it says; ask {@link #hasShape} first to tell a wrong digit from
     * another kind of number.
     */
    public static boolean isValid(String text) {
        if (text == null) {
            return false;
        }
        String number = text.strip().toUpperCase(Locale.ROOT);
        Matcher m = SHAPE.matcher(number);
        if (!m.matches()) {
            return false;
        }
        return checkDigit(m.group(3) + m.group(4)) == Integer.parseInt(m.group(5));
    }
}
