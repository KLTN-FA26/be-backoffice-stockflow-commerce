package com.stockflow.common.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;

/**
 * Where an address is on the map: a latitude, a longitude and where the pair came from (kltn-docs 18 BR-13).
 *
 * <p>Lives in the shared kernel because one address crosses three modules: the customer's address book keeps it, the
 * order copies it into its delivery address (14 BR-24, 17 BR-32), and fulfilment sends it to an API carrier with the
 * address text (09 BR-29) - the pickup point carries its own. Holding a {@code GeoPoint} means holding a whole one:
 * "no coordinates" is a null {@code GeoPoint}, never a half-filled one, so no layer has to check the pair again.</p>
 *
 * <p>Coordinates come only from an address suggestion the user picked, never from geocoding the text they typed: a
 * blind lookup of an ambiguous address answers a wrong place without saying so. That is why the only source is
 * {@link Source#GOONG} and why nothing in the system turns text into a {@code GeoPoint}.</p>
 *
 * <p>The bounds are Vietnam's, islands included, with a margin: the system keeps Vietnamese addresses only, and a pair
 * outside them is a swapped or garbled value. The database states the same bounds and scale ({@code numeric(9,6)},
 * about 11 cm) on every table that keeps a pair.</p>
 */
public record GeoPoint(BigDecimal latitude, BigDecimal longitude, Source source) {

    /** Decimal places kept, as {@code numeric(9,6)} keeps them: a value read back equals the value written. */
    public static final int SCALE = 6;
    public static final BigDecimal MIN_LATITUDE = new BigDecimal("6");
    public static final BigDecimal MAX_LATITUDE = new BigDecimal("24");
    public static final BigDecimal MIN_LONGITUDE = new BigDecimal("102");
    public static final BigDecimal MAX_LONGITUDE = new BigDecimal("118");

    /** Where a pair came from. Only an address suggestion the user picked, for now. */
    public enum Source { GOONG }

    public GeoPoint {
        if (latitude == null || longitude == null || source == null) {
            throw new IllegalArgumentException("latitude, longitude and source go together");
        }
        latitude = latitude.setScale(SCALE, RoundingMode.HALF_UP);
        longitude = longitude.setScale(SCALE, RoundingMode.HALF_UP);
        if (latitude.compareTo(MIN_LATITUDE) < 0 || latitude.compareTo(MAX_LATITUDE) > 0) {
            throw new IllegalArgumentException("latitude is outside Vietnam");
        }
        if (longitude.compareTo(MIN_LONGITUDE) < 0 || longitude.compareTo(MAX_LONGITUDE) > 0) {
            throw new IllegalArgumentException("longitude is outside Vietnam");
        }
    }

    /**
     * The point of three nullable values as a request or a row carries them: null when all three are absent, else a
     * whole point.
     *
     * @throws IllegalArgumentException when only some are present, a value is out of bounds, or the source is unknown
     */
    public static GeoPoint ofNullable(BigDecimal latitude, BigDecimal longitude, String source) {
        boolean noSource = source == null || source.isBlank();
        if (latitude == null && longitude == null && noSource) {
            return null;
        }
        if (latitude == null || longitude == null || noSource) {
            throw new IllegalArgumentException("latitude, longitude and geoSource are all given or all left out");
        }
        Source parsed;
        try {
            parsed = Source.valueOf(source.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            throw new IllegalArgumentException("geoSource is not one of GOONG");
        }
        return new GeoPoint(latitude, longitude, parsed);
    }

    /** The source's name for a row or a response; null for no point. */
    public static String sourceOf(GeoPoint point) {
        return point == null ? null : point.source().name();
    }

    public static BigDecimal latitudeOf(GeoPoint point) {
        return point == null ? null : point.latitude();
    }

    public static BigDecimal longitudeOf(GeoPoint point) {
        return point == null ? null : point.longitude();
    }
}
