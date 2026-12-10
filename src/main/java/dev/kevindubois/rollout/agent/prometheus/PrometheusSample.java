package dev.kevindubois.rollout.agent.prometheus;

import java.util.Map;

/**
 * Single instant-vector sample returned by Prometheus {@code /api/v1/query}.
 *
 * @param labels metric label key/value pairs (e.g. {@code role=canary})
 * @param value  parsed numeric value
 */
public record PrometheusSample(Map<String, String> labels, double value) {

    public PrometheusSample {
        labels = labels == null ? Map.of() : Map.copyOf(labels);
    }

    public String label(String name) {
        return labels.getOrDefault(name, "");
    }
}
