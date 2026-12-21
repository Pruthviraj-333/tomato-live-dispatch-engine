package com.tomato.live.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

class GeoUtilsTest {

    @Test
    void haversineDistance_samePointIsZero() {
        assertThat(GeoUtils.haversineKm(12.9716, 77.5946, 12.9716, 77.5946)).isCloseTo(0.0, within(0.0001));
    }

    @Test
    void haversineDistance_matchesKnownCityDistance() {
        // Bengaluru (MG Road) to Mysuru is ~128 km straight-line
        double km = GeoUtils.haversineKm(12.9716, 77.5946, 12.2958, 76.6394);
        assertThat(km).isCloseTo(128.0, within(2.0));
    }

    @Test
    void estimateEtaSeconds_respectsMinimumAndSpeed() {
        assertThat(GeoUtils.estimateEtaSeconds(0.0, 20.0)).isEqualTo(60);
        // 5.5 km at 22 km/h = 0.25 h = 900 seconds
        assertThat(GeoUtils.estimateEtaSeconds(5.5, 22.0)).isEqualTo(900);
        // Unknown/tiny speed falls back to default urban speed (22 km/h)
        assertThat(GeoUtils.estimateEtaSeconds(5.5, 0.5)).isEqualTo(900);
    }

    @Test
    void encodeGeohash_producesValidPrecisionAndKnownPrefix() {
        // Bengaluru center starts with "tdr1"
        String hash = GeoUtils.encodeGeohash(12.9716, 77.5946, 6);
        assertThat(hash).hasSize(6).startsWith("tdr1");
        assertThatThrownBy(() -> GeoUtils.encodeGeohash(12.97, 77.59, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
