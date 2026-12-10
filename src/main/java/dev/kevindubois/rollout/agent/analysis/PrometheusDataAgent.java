package dev.kevindubois.rollout.agent.analysis;

import dev.kevindubois.rollout.agent.prometheus.ConversionStats;
import dev.kevindubois.rollout.agent.prometheus.PrometheusClient;
import dev.kevindubois.rollout.agent.prometheus.PrometheusSample;
import dev.langchain4j.agentic.Agent;
import io.quarkus.arc.Arc;
import io.quarkus.logging.Log;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Non-AI agent that executes deterministic PromQL queries against Prometheus /
 * OpenShift Thanos Querier in parallel with pod diagnostics, rollout status,
 * and per-pod {@code /q/metrics}. Computes cohort conversion rates, Wilson 95%
 * confidence intervals, and two-proportion z-scores in Java.
 *
 * <p>Degrades gracefully to an empty report when no Prometheus URL is configured.
 */
public class PrometheusDataAgent {

    @Agent(description = "Queries Prometheus for business conversion metrics and cohort telemetry",
            outputKey = "prometheusReport")
    public static String gatherBusinessMetrics(String message, String namespace,
                                               String stableSelector, String canarySelector) {
        PrometheusClient client = Arc.container().instance(PrometheusClient.class).get();
        return gatherBusinessMetrics(client, namespace, stableSelector, canarySelector);
    }

    static String gatherBusinessMetrics(PrometheusClient client, String namespace,
                                        String stableSelector, String canarySelector) {
        if (client == null || !client.enabled()) {
            Log.debug("PrometheusDataAgent: disabled (observability.prometheus.url not set)");
            return "";
        }

        Log.infof("PrometheusDataAgent: querying Prometheus business metrics for namespace %s", namespace);

        LabelSelector stable = LabelSelector.parse(stableSelector, "role", "stable");
        LabelSelector canary = LabelSelector.parse(canarySelector, "role", "canary");
        String groupLabel = stable.key().equals(canary.key()) ? stable.key() : "role";
        String ns = sanitizeLabelValue(namespace);
        String window = client.queryWindow();

        String attemptsQuery = String.format(
                "sum by (%s) (increase(%s{namespace=\"%s\"}[%s]))",
                groupLabel, client.attemptsMetric(), ns, window);
        String completedQuery = String.format(
                "sum by (%s) (increase(%s{namespace=\"%s\"}[%s]))",
                groupLabel, client.completedMetric(), ns, window);
        String httpTotalQuery = String.format(
                "sum by (%s) (increase(http_server_requests_seconds_count{namespace=\"%s\"}[%s]))",
                groupLabel, ns, window);
        String http5xxQuery = String.format(
                "sum by (%s) (increase(http_server_requests_seconds_count{namespace=\"%s\",status=~\"5..\"}[%s]))",
                groupLabel, ns, window);

        Optional<List<PrometheusSample>> attemptsOpt = client.query(attemptsQuery);
        Optional<List<PrometheusSample>> completedOpt = client.query(completedQuery);
        Optional<List<PrometheusSample>> httpTotalOpt = client.query(httpTotalQuery);
        Optional<List<PrometheusSample>> http5xxOpt = client.query(http5xxQuery);

        if (attemptsOpt.isEmpty() && completedOpt.isEmpty() && httpTotalOpt.isEmpty()) {
            Log.warn("PrometheusDataAgent: all Prometheus queries failed; degrading gracefully");
            return "";
        }

        Map<String, Double> attemptsByCohort = indexByLabel(attemptsOpt.orElse(List.of()), groupLabel);
        Map<String, Double> completedByCohort = indexByLabel(completedOpt.orElse(List.of()), groupLabel);
        Map<String, Double> httpTotalByCohort = indexByLabel(httpTotalOpt.orElse(List.of()), groupLabel);
        Map<String, Double> http5xxByCohort = indexByLabel(http5xxOpt.orElse(List.of()), groupLabel);

        StringBuilder sb = new StringBuilder();
        sb.append("=== PROMETHEUS BUSINESS METRICS (window ").append(window).append(") ===\n");

        boolean hasBusiness = attemptsByCohort.containsKey(stable.value())
                || attemptsByCohort.containsKey(canary.value());
        if (hasBusiness) {
            ConversionStats.CohortStats stableStats = ConversionStats.CohortStats.of(
                    stable.value(),
                    Math.round(attemptsByCohort.getOrDefault(stable.value(), 0.0)),
                    Math.round(completedByCohort.getOrDefault(stable.value(), 0.0)));
            ConversionStats.CohortStats canaryStats = ConversionStats.CohortStats.of(
                    canary.value(),
                    Math.round(attemptsByCohort.getOrDefault(canary.value(), 0.0)),
                    Math.round(completedByCohort.getOrDefault(canary.value(), 0.0)));

            ConversionStats.Comparison cmp = ConversionStats.compare(
                    stableStats, canaryStats, client.sloConversionRate(), client.minBusinessSample());
            sb.append(cmp.formatBusinessLine("signupConversionRate")).append('\n');
            if (cmp.sloBreached() || cmp.significantDrop()) {
                sb.append("BUSINESS ALERT: canary signup conversion regression detected (sloBreached=")
                        .append(cmp.sloBreached())
                        .append(", statisticallySignificantDrop=")
                        .append(cmp.significantDrop())
                        .append(")\n");
            }
        } else {
            sb.append("BUSINESS METRICS: no ")
                    .append(client.attemptsMetric())
                    .append(" series reported in namespace ")
                    .append(ns)
                    .append(" yet\n");
        }

        boolean hasHttp = !httpTotalByCohort.isEmpty();
        if (hasHttp) {
            long sReqs = Math.round(httpTotalByCohort.getOrDefault(stable.value(), 0.0));
            long sErrs = Math.round(http5xxByCohort.getOrDefault(stable.value(), 0.0));
            long cReqs = Math.round(httpTotalByCohort.getOrDefault(canary.value(), 0.0));
            long cErrs = Math.round(http5xxByCohort.getOrDefault(canary.value(), 0.0));
            double sErrPct = sReqs > 0 ? (100.0 * sErrs) / sReqs : 0.0;
            double cErrPct = cReqs > 0 ? (100.0 * cErrs) / cReqs : 0.0;
            sb.append(String.format(Locale.ROOT,
                    "PROMETHEUS HTTP (%s): %s requests=%d (5xx=%.2f%%), %s requests=%d (5xx=%.2f%%)%n",
                    window, stable.value(), sReqs, sErrPct, canary.value(), cReqs, cErrPct));
        }

        sb.append("=== END ===");
        String report = sb.toString();
        Log.infof("PrometheusDataAgent: report generated (%d chars)", report.length());
        return report;
    }

    private static Map<String, Double> indexByLabel(List<PrometheusSample> samples, String labelKey) {
        Map<String, Double> indexed = new LinkedHashMap<>();
        for (PrometheusSample sample : samples) {
            String key = sample.label(labelKey);
            if (!key.isBlank()) {
                indexed.merge(key, sample.value(), Double::sum);
            }
        }
        return indexed;
    }

    private static String sanitizeLabelValue(String value) {
        if (value == null || value.isBlank()) {
            return "default";
        }
        return value.replaceAll("[^a-zA-Z0-9_.-]", "");
    }

    record LabelSelector(String key, String value) {
        static LabelSelector parse(String selector, String defaultKey, String defaultValue) {
            if (selector == null || selector.isBlank()) {
                return new LabelSelector(defaultKey, defaultValue);
            }
            // Selectors may contain multiple labels (e.g. "app=quarkus-demo,role=canary");
            // prefer role or variant when present, otherwise use the last key=value pair.
            LabelSelector fallback = new LabelSelector(defaultKey, defaultValue);
            for (String part : selector.split(",")) {
                String[] kv = part.trim().split("=", 2);
                if (kv.length == 2 && !kv[0].isBlank() && !kv[1].isBlank()) {
                    String k = kv[0].trim().replaceAll("[^a-zA-Z0-9_]", "");
                    String v = kv[1].trim().replaceAll("[^a-zA-Z0-9_.-]", "");
                    if ("role".equals(k) || "variant".equals(k)) {
                        return new LabelSelector(k, v);
                    }
                    fallback = new LabelSelector(k, v);
                }
            }
            return fallback;
        }
    }
}
