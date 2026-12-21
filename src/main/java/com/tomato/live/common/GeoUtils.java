package com.tomato.live.common;

/**
 * Pure Java geospatial helpers: Haversine distance, ETA estimate, and base32 geohash encoding.
 */
public final class GeoUtils {

    private static final double EARTH_RADIUS_KM = 6371.0088;
    private static final double DEFAULT_URBAN_SPEED_KMPH = 22.0;
    private static final int MIN_ETA_SECONDS = 60;
    private static final char[] BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz".toCharArray();

    private GeoUtils() {}

    public static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double rLat1 = Math.toRadians(lat1);
        double rLat2 = Math.toRadians(lat2);

        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(rLat1) * Math.cos(rLat2) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_KM * c;
    }

    /**
     * Estimates travel time in seconds, falling back to a realistic urban speed when speed is unknown/tiny.
     */
    public static int estimateEtaSeconds(double distanceKm, Double speedKmph) {
        double effectiveSpeed = (speedKmph != null && speedKmph >= 5.0 && speedKmph <= 80.0)
                ? speedKmph
                : DEFAULT_URBAN_SPEED_KMPH;
        int travelSeconds = (int) Math.ceil((Math.max(distanceKm, 0.0) / effectiveSpeed) * 3600.0);
        return Math.max(MIN_ETA_SECONDS, travelSeconds);
    }

    /**
     * Encodes coordinates into a standard base32 geohash (precision 6 ≈ 1.2 km × 0.6 km).
     */
    public static String encodeGeohash(double lat, double lng, int precision) {
        if (precision <= 0 || precision > 12) {
            throw new IllegalArgumentException("Geohash precision must be between 1 and 12");
        }
        double latMin = -90.0;
        double latMax = 90.0;
        double lngMin = -180.0;
        double lngMax = 180.0;
        boolean evenBit = true;
        int bit = 0;
        int ch = 0;
        StringBuilder hash = new StringBuilder(precision);

        while (hash.length() < precision) {
            if (evenBit) {
                double mid = (lngMin + lngMax) / 2.0;
                if (lng >= mid) {
                    ch = (ch << 1) | 1;
                    lngMin = mid;
                } else {
                    ch <<= 1;
                    lngMax = mid;
                }
            } else {
                double mid = (latMin + latMax) / 2.0;
                if (lat >= mid) {
                    ch = (ch << 1) | 1;
                    latMin = mid;
                } else {
                    ch <<= 1;
                    latMax = mid;
                }
            }
            evenBit = !evenBit;
            if (++bit == 5) {
                hash.append(BASE32[ch]);
                bit = 0;
                ch = 0;
            }
        }
        return hash.toString();
    }
}
