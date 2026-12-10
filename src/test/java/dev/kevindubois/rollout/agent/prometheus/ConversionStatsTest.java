package dev.kevindubois.rollout.agent.prometheus;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class ConversionStatsTest {

    @Test
    void wilson95HandlesZeroAndNominalProportions() {
        var zero = ConversionStats.wilson95(0, 320);
        assertThat(zero.lower()).isEqualTo(0.0);
        assertThat(zero.upper()).isBetween(0.005, 0.02);

        var nominal = ConversionStats.wilson95(504, 1200);
        assertThat(nominal.lower()).isCloseTo(0.392, within(0.005));
        assertThat(nominal.upper()).isCloseTo(0.448, within(0.005));

        var empty = ConversionStats.wilson95(0, 0);
        assertThat(empty.lower()).isEqualTo(0.0);
        assertThat(empty.upper()).isEqualTo(1.0);
    }

    @Test
    void detectsStatisticallySignificantSignupDropAndSloBreach() {
        var stable = ConversionStats.CohortStats.of("stable", 1200, 504);
        var canary = ConversionStats.CohortStats.of("canary", 320, 0);

        var cmp = ConversionStats.compare(stable, canary, 0.30, 30);

        assertThat(cmp.zScore()).isLessThan(-10.0);
        assertThat(cmp.sloBreached()).isTrue();
        assertThat(cmp.significantDrop()).isTrue();
        assertThat(cmp.formatBusinessLine("signupConversionRate"))
                .contains("stable signupConversionRate=42.0% (504/1200")
                .contains("canary signupConversionRate=0.0% (0/320")
                .contains("SLO>=30.0%");
    }

    @Test
    void respectsMinSampleFloorForSmallEarlyCohorts() {
        var stable = ConversionStats.CohortStats.of("stable", 1000, 420);
        var thinCanary = ConversionStats.CohortStats.of("canary", 5, 0);

        var cmp = ConversionStats.compare(stable, thinCanary, 0.30, 30);

        assertThat(cmp.sloBreached()).isFalse();
        assertThat(cmp.significantDrop()).isFalse();
    }

    @Test
    void healthyCanaryMatchingStableDoesNotTriggerAlert() {
        var stable = ConversionStats.CohortStats.of("stable", 1200, 492);
        var canary = ConversionStats.CohortStats.of("canary", 600, 249);

        var cmp = ConversionStats.compare(stable, canary, 0.30, 30);

        assertThat(cmp.sloBreached()).isFalse();
        assertThat(cmp.significantDrop()).isFalse();
        assertThat(Math.abs(cmp.zScore())).isLessThan(1.0);
    }
}
