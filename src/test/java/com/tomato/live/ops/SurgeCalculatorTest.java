package com.tomato.live.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class SurgeCalculatorTest {

    @Test
    void computeMultiplier_scalesWithDemandSupplyRatioAndRespectsCap() {
        assertThat(SurgeCalculator.computeMultiplier(0, 5, 2.5)).isEqualByComparingTo("1.00");
        assertThat(SurgeCalculator.computeMultiplier(5, 5, 2.5)).isEqualByComparingTo("1.00");
        assertThat(SurgeCalculator.computeMultiplier(8, 5, 2.5)).isEqualByComparingTo("1.25");
        assertThat(SurgeCalculator.computeMultiplier(12, 5, 2.5)).isEqualByComparingTo("1.50");
        assertThat(SurgeCalculator.computeMultiplier(18, 5, 2.5)).isEqualByComparingTo("2.00");
        assertThat(SurgeCalculator.computeMultiplier(30, 5, 2.5)).isEqualByComparingTo("2.50");
        assertThat(SurgeCalculator.computeMultiplier(30, 5, 1.75)).isEqualByComparingTo("1.75");
    }

    @Test
    void dispatchPriority_boostsSurgeInitiallyButPreventsStarvation() {
        double freshHighSurge = SurgeCalculator.dispatchPriority(2.0, 5);
        double freshNormal = SurgeCalculator.dispatchPriority(1.0, 5);
        double agedNormal = SurgeCalculator.dispatchPriority(1.0, 60);

        assertThat(freshHighSurge).isGreaterThan(freshNormal);
        assertThat(agedNormal).isGreaterThan(freshHighSurge);
        assertThat(SurgeCalculator.demandSupplyRatio(5, 0)).isEqualTo(5.0);
        assertThat(BigDecimal.valueOf(SurgeCalculator.demandSupplyRatio(0, 0))).isEqualByComparingTo("0");
    }
}
