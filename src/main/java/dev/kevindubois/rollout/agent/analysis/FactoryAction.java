package dev.kevindubois.rollout.agent.analysis;

/**
 * Deterministic routing action produced by {@link FactoryDecisionPolicy} from
 * the System One probabilities and retry-budget state.
 */
public enum FactoryAction {
    PROMOTE("promote"),
    GATHER_MORE_EVIDENCE("gather_more_evidence"),
    REPAIR("repair"),
    STOP("stop");

    private final String wireName;

    FactoryAction(String wireName) {
        this.wireName = wireName;
    }

    /** Lowercase snake_case action name used in REST responses, events, and eval labels. */
    public String wireName() {
        return wireName;
    }
}
