package dev.kevindubois.rollout.agent.analysis;

import java.util.Locale;
import java.util.Optional;

/**
 * Canary behavior classified by the System One decision model's
 * {@code failure_mode} choice question.
 */
public enum FailureMode {
    HEALTHY("healthy"),
    CODE_DEFECT("code_defect"),
    BUSINESS_REGRESSION("business_regression"),
    OPERATIONAL_FAILURE("operational_failure");

    private final String optionName;

    FailureMode(String optionName) {
        this.optionName = optionName;
    }

    /** Exact choice key sent to and returned by the /v1/systemone API. */
    public String optionName() {
        return optionName;
    }

    /** Parses a choice string returned by the decision model. */
    public static Optional<FailureMode> fromChoice(String choice) {
        if (choice == null || choice.isBlank()) {
            return Optional.empty();
        }
        String normalized = choice.trim().toLowerCase(Locale.ROOT);
        for (FailureMode mode : values()) {
            if (mode.optionName.equals(normalized) || mode.name().equalsIgnoreCase(normalized)) {
                return Optional.of(mode);
            }
        }
        return Optional.empty();
    }
}
