package dev.kevindubois.rollout.agent.analysis;

import java.util.Map;

/**
 * Raw atomic answers returned by the System One decision model in a single
 * parallel {@code /v1/systemone} call.
 *
 * @param contradicted             P(conclusion_contradicted = true) in [0, 1]
 * @param sufficient               P(evidence_sufficient = true) in [0, 1]
 * @param failureMode              selected {@code failure_mode} choice
 * @param failureModeConfidence    confidence in the selected failure mode in [0, 1]
 * @param failureModeProbabilities probability distribution across all failure modes
 */
public record GraderVerdict(
        double contradicted,
        double sufficient,
        FailureMode failureMode,
        double failureModeConfidence,
        Map<String, Double> failureModeProbabilities
) {
    /** P(contradicted) at or above this bar means the conclusion is disputed. */
    public static final double CONTRADICTED_BAR = 0.50;

    /** P(sufficient) below this bar means the evidence is too thin to verify. */
    public static final double SUFFICIENT_BAR = 0.50;

    /** Below this supported probability, the conclusion is clearly disputed. */
    public static final double CLEARLY_UNSUPPORTED = 0.30;

    public GraderVerdict {
        failureModeProbabilities = failureModeProbabilities == null
                ? Map.of()
                : Map.copyOf(failureModeProbabilities);
    }

    /** Convenience factory for tests and cases where only top failure mode probability is needed. */
    public static GraderVerdict of(double contradicted, double sufficient, FailureMode failureMode, double modeProb) {
        return new GraderVerdict(contradicted, sufficient, failureMode, modeProb,
                failureMode != null ? Map.of(failureMode.optionName(), modeProb) : Map.of());
    }

    public boolean isContradicted() {
        return contradicted >= CONTRADICTED_BAR;
    }

    public boolean isSufficient() {
        return sufficient >= SUFFICIENT_BAR;
    }

    /** Probability of the selected failure mode, falling back to confidence if absent from the map. */
    public double selectedFailureModeProbability() {
        if (failureMode == null) {
            return 0.0;
        }
        return failureModeProbabilities.getOrDefault(failureMode.optionName(), failureModeConfidence);
    }

    /**
     * Maps the contradiction and sufficiency probabilities onto the single
     * supported-probability scale the pause gate and activity feed consume:
     * contradicted stays below 0.30, thin evidence lands in [0.30, 0.50), and
     * verified conclusions reach 0.50 and above.
     */
    public double supportedProbability() {
        if (contradicted >= CONTRADICTED_BAR) {
            return CLEARLY_UNSUPPORTED * (1.0 - contradicted);
        }
        if (sufficient < SUFFICIENT_BAR) {
            return CLEARLY_UNSUPPORTED + 0.20 * sufficient;
        }
        return 0.50 + 0.50 * sufficient * (1.0 - contradicted);
    }
}
