package dev.kevindubois.rollout.agent.prometheus;

import java.util.Locale;

/**
 * Deterministic binomial conversion statistics computed in Java from Prometheus
 * cohort counters before handing summaries to the LLM and System One grader.
 */
public final class ConversionStats {

    /** 95% two-sided normal critical value (z_{0.975}). */
    static final double Z_95 = 1.959963984540054;

    private ConversionStats() {
    }

    /** 95% Wilson score confidence interval for a binomial proportion in [0, 1]. */
    public record WilsonInterval(double lower, double upper) {
    }

    /** Conversion summary for a single rollout cohort (e.g. stable, canary, or experiment variant). */
    public record CohortStats(String label, long attempts, long completed, double rate, WilsonInterval ci95) {

        public static CohortStats of(String label, long attempts, long completed) {
            long safeAttempts = Math.max(0L, attempts);
            long safeCompleted = Math.max(0L, Math.min(completed, safeAttempts));
            double rate = safeAttempts > 0 ? (double) safeCompleted / safeAttempts : 0.0;
            return new CohortStats(label, safeAttempts, safeCompleted, rate, wilson95(safeCompleted, safeAttempts));
        }
    }

    /** Comparison of a candidate cohort against a baseline cohort and business SLO. */
    public record Comparison(
            CohortStats baseline,
            CohortStats candidate,
            double zScore,
            double sloRate,
            int minSample,
            boolean sloBreached,
            boolean significantDrop
    ) {
        /**
         * Formats a single concise line consumed by both {@code AnalysisAgent} and
         * {@code AnalysisGrader.extractMetricChecks}.
         */
        public String formatBusinessLine(String metricLabel) {
            return String.format(Locale.ROOT,
                    "BUSINESS METRICS: %s %s=%.1f%% (%d/%d, CI95=[%.1f%%,%.1f%%]), "
                            + "%s %s=%.1f%% (%d/%d, CI95=[%.1f%%,%.1f%%]), z=%.2f, SLO>=%.1f%%",
                    baseline.label(), metricLabel, baseline.rate() * 100.0,
                    baseline.completed(), baseline.attempts(),
                    baseline.ci95().lower() * 100.0, baseline.ci95().upper() * 100.0,
                    candidate.label(), metricLabel, candidate.rate() * 100.0,
                    candidate.completed(), candidate.attempts(),
                    candidate.ci95().lower() * 100.0, candidate.ci95().upper() * 100.0,
                    zScore, sloRate * 100.0);
        }
    }

    /**
     * Computes the 95% Wilson score interval for {@code successes} out of {@code trials}.
     * Stable for small samples and boundary proportions (0% and 100%).
     */
    public static WilsonInterval wilson95(long successes, long trials) {
        if (trials <= 0) {
            return new WilsonInterval(0.0, 1.0);
        }
        double n = trials;
        double p = Math.max(0.0, Math.min(1.0, (double) successes / n));
        double z2 = Z_95 * Z_95;
        double denom = 1.0 + z2 / n;
        double center = (p + z2 / (2.0 * n)) / denom;
        double margin = (Z_95 / denom) * Math.sqrt((p * (1.0 - p) + z2 / (4.0 * n)) / n);
        return new WilsonInterval(Math.max(0.0, center - margin), Math.min(1.0, center + margin));
    }

    /**
     * Computes the two-proportion pooled z-score comparing {@code candidate} against
     * {@code baseline}. Negative values indicate a drop in candidate conversion rate.
     */
    public static double twoProportionZScore(long baselineCompleted, long baselineAttempts,
                                             long candidateCompleted, long candidateAttempts) {
        if (baselineAttempts <= 0 || candidateAttempts <= 0) {
            return 0.0;
        }
        double n1 = baselineAttempts;
        double n2 = candidateAttempts;
        double p1 = Math.max(0.0, Math.min(1.0, (double) baselineCompleted / n1));
        double p2 = Math.max(0.0, Math.min(1.0, (double) candidateCompleted / n2));
        double pooled = (baselineCompleted + candidateCompleted) / (n1 + n2);
        double variance = pooled * (1.0 - pooled) * (1.0 / n1 + 1.0 / n2);
        if (variance <= 0.0) {
            return 0.0;
        }
        return (p2 - p1) / Math.sqrt(variance);
    }

    /**
     * Compares candidate conversion against baseline conversion and the declared SLO.
     */
    public static Comparison compare(CohortStats baseline, CohortStats candidate, double sloRate, int minSample) {
        double z = twoProportionZScore(baseline.completed(), baseline.attempts(),
                candidate.completed(), candidate.attempts());
        boolean enoughCandidate = candidate.attempts() >= minSample;
        boolean enoughBoth = enoughCandidate && baseline.attempts() >= minSample;
        boolean sloBreached = enoughCandidate && candidate.rate() < sloRate;
        boolean significantDrop = enoughBoth && candidate.rate() < baseline.rate() && z <= -Z_95;
        return new Comparison(baseline, candidate, z, sloRate, minSample, sloBreached, significantDrop);
    }
}
