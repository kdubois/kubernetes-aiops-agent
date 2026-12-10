package dev.kevindubois.rollout.agent.analysis;

/**
 * Combined routing output from {@link FactoryDecisionPolicy}.
 *
 * @param action  deterministic next action ({@code promote}, {@code gather_more_evidence}, {@code repair}, {@code stop})
 * @param reason  short human-readable explanation of why this action was chosen
 * @param verdict raw System One verdict used to derive the action, or {@code null} when the grader was unavailable
 */
public record FactoryDecision(FactoryAction action, String reason, GraderVerdict verdict) {
}
