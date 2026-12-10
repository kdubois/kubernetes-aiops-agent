package dev.kevindubois.rollout.agent.analysis;

/**
 * Result of the analysis pipeline including orchestration effects that happen
 * after the workflow itself, such as the routed {@link FactoryAction} and any
 * rollout pause requested by the uncertainty or final-measurement gate.
 *
 * @param result        the final analysis result (after any escalation or final-measurement guard)
 * @param pausedRollout the rollout name that was paused for review, or null
 * @param action        deterministic factory action ({@code promote}, {@code gather_more_evidence},
 *                      {@code repair}, or {@code stop})
 */
public record AnalysisOutcome(AnalysisResult result, String pausedRollout, FactoryAction action) {

    public AnalysisOutcome(AnalysisResult result, String pausedRollout) {
        this(result, pausedRollout, result != null && result.promote() ? FactoryAction.PROMOTE : FactoryAction.REPAIR);
    }

    public static AnalysisOutcome of(AnalysisResult result) {
        return new AnalysisOutcome(result, null);
    }
}
