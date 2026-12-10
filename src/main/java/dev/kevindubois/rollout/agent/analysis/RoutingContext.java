package dev.kevindubois.rollout.agent.analysis;

import java.util.Map;

/**
 * Deterministic workflow state supplied alongside an analysis request so
 * {@link FactoryDecisionPolicy} can enforce loop budgets and final-measurement
 * promotion guards in plain Java.
 *
 * @param attempt          0-based count of automated repair attempts already spent
 * @param repairBudget     maximum automated repair attempts allowed before stopping
 * @param finalMeasurement true when this measurement precedes 100% promotion
 */
public record RoutingContext(int attempt, int repairBudget, boolean finalMeasurement) {

    public static final int DEFAULT_REPAIR_BUDGET = 3;
    public static final RoutingContext DEFAULT = new RoutingContext(0, DEFAULT_REPAIR_BUDGET, false);

    public RoutingContext {
        attempt = Math.max(0, attempt);
        repairBudget = Math.max(0, repairBudget);
    }

    public boolean budgetRemaining() {
        return attempt < repairBudget;
    }

    /**
     * Reads optional {@code attempt}, {@code repairBudget}, {@code finalMeasurement}
     * (or {@code measurement} / {@code totalMeasurements}) keys from a request context
     * or A2A metadata map.
     */
    public static RoutingContext fromMap(Map<String, Object> map, int defaultRepairBudget) {
        int budget = defaultRepairBudget >= 0 ? defaultRepairBudget : DEFAULT_REPAIR_BUDGET;
        if (map == null) {
            return new RoutingContext(0, budget, false);
        }
        int attempt = parseInt(map.get("attempt"), 0);
        int resolvedBudget = parseInt(map.get("repairBudget"), budget);
        boolean finalStep = parseBoolean(map.get("finalMeasurement"));
        if (!finalStep && map.get("measurement") != null && map.get("totalMeasurements") != null) {
            int measurement = parseInt(map.get("measurement"), 0);
            int total = parseInt(map.get("totalMeasurements"), 0);
            finalStep = total > 0 && measurement >= total;
        }
        return new RoutingContext(attempt, resolvedBudget, finalStep);
    }

    private static int parseInt(Object value, int fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.toString().trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean parseBoolean(Object value) {
        return value != null && Boolean.parseBoolean(value.toString().trim());
    }
}
