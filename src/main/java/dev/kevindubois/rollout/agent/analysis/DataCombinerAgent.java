package dev.kevindubois.rollout.agent.analysis;

import dev.langchain4j.agentic.Agent;
import io.quarkus.logging.Log;

/**
 * Non-AI agent that combines the parallel diagnostic, rollout status, and metrics reports
 * into a single diagnosticData string for the AnalysisAgent to consume.
 */
public class DataCombinerAgent {

    @Agent(description = "Combines diagnostic, rollout status, metrics, and Prometheus business metric reports", outputKey = "diagnosticData")
    public static String combineReports(String diagnosticReport, String rolloutReport, String metricsReport,
                                        String prometheusReport) {
        StringBuilder sb = new StringBuilder();
        sb.append(diagnosticReport).append("\n\n").append(rolloutReport).append("\n\n").append(metricsReport);
        if (prometheusReport != null && !prometheusReport.isBlank()) {
            sb.append("\n\n").append(prometheusReport);
        }
        String combined = sb.toString();

        Log.info("DataCombinerAgent: combined report (" + combined.length() + " chars)");
        return combined;
    }
}
