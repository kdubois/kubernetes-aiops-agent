package dev.kevindubois.rollout.agent.analysis;

import dev.kevindubois.rollout.agent.k8s.K8sTools;
import dev.kevindubois.rollout.agent.observability.ActivityEvents;
import dev.kevindubois.rollout.agent.remediation.RemediationAgent;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.exception.NonRetriableException;
import dev.langchain4j.exception.RetriableException;
import io.quarkus.logging.Log;
import io.smallrye.faulttolerance.api.ExponentialBackoff;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.faulttolerance.Retry;

import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * Single entry point for rollout analysis used by both the REST endpoint and A2A executor.
 * Runs the workflow, grades the conclusion with the System One decision model,
 * escalates disputed conclusions, routes through {@link FactoryDecisionPolicy},
 * applies promotion guards, publishes activity events, and delegates remediation
 * only when the routed action calls for it.
 */
@ApplicationScoped
public class AnalysisService {

    /**
     * Below this supported probability, the grader clearly disputes the analysis
     * conclusion (triggers second-opinion escalation and lowers effective confidence).
     */
    static final double CLEARLY_UNSUPPORTED = GraderVerdict.CLEARLY_UNSUPPORTED;

    @Inject
    AnalysisOrchestratorAgent analysisOrchestratorAgent;

    @Inject
    ActivityEvents activityEvents;

    @Inject
    K8sTools k8sTools;

    @Inject
    AnalysisGrader analysisGrader;

    @Inject
    AnalysisEscalation analysisEscalation;

    @Inject
    FactoryDecisionPolicy decisionPolicy;

    @Inject
    RemediationAgent remediationAgent;

    /**
     * Execute the full analysis pipeline using the default {@link RoutingContext}.
     */
    public AnalysisOutcome analyze(String prompt, String namespace, String stableSelector, String canarySelector,
                                   String rolloutName, String repoUrl, String baseBranch, PauseGate pauseGate)
            throws Exception {
        return analyze(prompt, namespace, stableSelector, canarySelector, rolloutName, repoUrl, baseBranch,
                pauseGate, new RoutingContext(0, decisionPolicy.defaultRepairBudget(), false));
    }

    /**
     * Execute the full analysis pipeline: workflow + System One grader +
     * escalation + deterministic factory routing + promotion guard + events +
     * remediation trigger.
     *
     * <p>The response confidence stays the self-reported value from the
     * analysis model; the grader-combined effective confidence drives the pause
     * gate and activity events. {@link FactoryAction#GATHER_MORE_EVIDENCE} is
     * separated from {@link FactoryAction#REPAIR} so thin early canary samples
     * never trigger {@link RemediationAgent}, while a final measurement still
     * lacking sufficient evidence blocks unverified 100% promotion.
     */
    @Retry(maxRetries = 3, delay = 1, delayUnit = ChronoUnit.SECONDS,
           retryOn = RetriableException.class, abortOn = NonRetriableException.class)
    @ExponentialBackoff(factor = 2, maxDelay = 60, maxDelayUnit = ChronoUnit.SECONDS)
    public AnalysisOutcome analyze(String prompt, String namespace, String stableSelector, String canarySelector,
                                   String rolloutName, String repoUrl, String baseBranch, PauseGate pauseGate,
                                   RoutingContext routingContext)
            throws Exception {
        RoutingContext ctx = routingContext != null
                ? routingContext
                : new RoutingContext(0, decisionPolicy.defaultRepairBudget(), false);

        // null scope arguments fail the sub-agents' argument resolution
        // (optional agents are not supported in this version), so pass "" instead
        ResultWithAgenticScope<AnalysisResult> workflow = analysisOrchestratorAgent.execute(
                prompt != null ? prompt : "",
                namespace,
                stableSelector != null && !stableSelector.isBlank() ? stableSelector : "role=stable",
                canarySelector != null && !canarySelector.isBlank() ? canarySelector : "role=canary");

        AnalysisResult result = workflow.result();
        String diagnosticData = workflow.agenticScope().readState("diagnosticData", "");
        String diagnosticReport = workflow.agenticScope().readState("diagnosticReport", "");
        String rolloutReport = workflow.agenticScope().readState("rolloutReport", "");
        String metricsReport = workflow.agenticScope().readState("metricsReport", "");
        String prometheusReport = workflow.agenticScope().readState("prometheusReport", "");
        String combinedMetricsReport = (prometheusReport != null && !prometheusReport.isBlank())
                ? metricsReport + "\n" + prometheusReport
                : metricsReport;

        // narrative order: analysis conclusion with its self-reported
        // confidence → quality check on it → escalation if disputed →
        // escalated conclusion with confidence → quality check on that →
        // deterministic routing + decision → remediation.
        Optional<GraderVerdict> verdict = analysisGrader.grade(
                result, diagnosticReport, rolloutReport, combinedMetricsReport);
        activityEvents.analysisSummary(result, activityEvents.analysisModelLabel());
        activityEvents.analysisConfidence(result.confidence());
        publishQualityCheck(verdict, result.confidence());

        if (analysisEscalation.enabled() && clearlyDisputed(verdict)) {
            AnalysisResult escalated = analysisEscalation.escalate(diagnosticData, prompt);
            if (escalated != null) {
                double disputedProb = verdict.get().supportedProbability();
                Log.infof("Grader disputed the analysis (probability %.2f); escalating for a second opinion",
                        disputedProb);
                activityEvents.analysisEscalated(disputedProb, result, escalated);
                result = escalated;
                verdict = analysisGrader.grade(result, diagnosticReport, rolloutReport, combinedMetricsReport);
                activityEvents.analysisSummary(result, activityEvents.secondOpinionModelLabel());
                activityEvents.analysisConfidence(result.confidence());
                publishQualityCheck(verdict, result.confidence());
            }
        }

        FactoryDecision decision = decisionPolicy.decide(result, verdict, ctx);
        Log.infof("Factory routing decision: action=%s (%s)", decision.action().wireName(), decision.reason());

        Optional<Double> gradeProb = verdict.map(GraderVerdict::supportedProbability);
        int effectiveConfidence = effectiveConfidence(result, gradeProb);

        PauseGate effectiveGate = pauseGate != null ? pauseGate : PauseGate.DISABLED;
        String pausedRollout = null;
        AnalysisResult finalResult = result;

        if (decision.action() == FactoryAction.GATHER_MORE_EVIDENCE) {
            if (ctx.finalMeasurement()) {
                // Final measurement still lacks sufficient evidence: block unverified 100% promotion.
                Log.infof("Final measurement lacks sufficient evidence; blocking unverified 100%% promotion");
                pausedRollout = k8sTools.pauseRollout(namespace, rolloutName);
                if (pausedRollout != null) {
                    activityEvents.pauseGateTriggered(result.confidence(), gradeProb.orElse(-1.0),
                            effectiveConfidence, effectiveGate.threshold());
                } else {
                    finalResult = withPromote(result, false,
                            "Blocked unverified final promotion: " + decision.reason());
                }
            } else if (!result.promote()) {
                // Early measurement with thin evidence should keep collecting traffic instead of aborting.
                finalResult = withPromote(result, true,
                        "Gathering more evidence on early canary sample: " + decision.reason());
            }
        } else {
            pausedRollout = pauseIfNeeded(effectiveGate, result, gradeProb, effectiveConfidence, namespace, rolloutName);
            // When the pause gate did not hold a disputed promote, honor REPAIR/STOP by blocking promotion.
            if (pausedRollout == null && result.promote()
                    && (decision.action() == FactoryAction.REPAIR || decision.action() == FactoryAction.STOP)) {
                finalResult = withPromote(result, false,
                        "Blocked promotion per factory policy (" + decision.action().wireName() + "): "
                                + decision.reason());
            }
        }

        activityEvents.analysisDecided(finalResult, effectiveConfidence, gradeProb.orElse(null),
                pausedRollout != null, decision);

        // Remediation fires after the decision event, strictly gated by FactoryAction:
        // - GATHER_MORE_EVIDENCE and PROMOTE never trigger remediation.
        // - REPAIR triggers code-fix PR remediation.
        // - STOP triggers operational issue creation only for operational failures
        //   (budget exhaustion halts the loop without re-invoking the coding agent).
        if (shouldDelegateRemediation(decision, finalResult, verdict, ctx)) {
            remediationAgent.remediate(finalResult, repoUrl, baseBranch, prompt != null ? prompt : "");
        } else {
            Log.debugf("Skipping remediation for action=%s", decision.action().wireName());
        }

        Log.info("Analysis pipeline completed successfully");
        return new AnalysisOutcome(finalResult, pausedRollout, decision.action());
    }

    private static boolean shouldDelegateRemediation(FactoryDecision decision, AnalysisResult finalResult,
                                                     Optional<GraderVerdict> verdict, RoutingContext ctx) {
        if (finalResult.promote()) {
            return false;
        }
        return switch (decision.action()) {
            case REPAIR -> ctx.budgetRemaining();
            case STOP -> isOperationalFailure(finalResult, verdict);
            case PROMOTE, GATHER_MORE_EVIDENCE -> false;
        };
    }

    private static boolean isOperationalFailure(AnalysisResult result, Optional<GraderVerdict> verdict) {
        if (result.issueCategory() == IssueCategory.OPERATIONAL) {
            return true;
        }
        return verdict.isPresent() && verdict.get().failureMode() == FailureMode.OPERATIONAL_FAILURE;
    }

    private static AnalysisResult withPromote(AnalysisResult original, boolean promote, String note) {
        String updatedAnalysis = original.analysis() == null || original.analysis().isBlank()
                ? note
                : original.analysis() + "\n" + note;
        return new AnalysisResult(promote, original.confidence(), updatedAnalysis,
                original.rootCause(), original.remediation(), original.summary(),
                original.issueCategory(), original.suspectClasses(), original.metricComparisons());
    }

    private static boolean clearlyDisputed(Optional<GraderVerdict> verdict) {
        return verdict.isPresent() && verdict.get().supportedProbability() < CLEARLY_UNSUPPORTED;
    }

    private void publishQualityCheck(Optional<GraderVerdict> verdict, int selfReported) {
        if (verdict.isEmpty()) {
            return;
        }
        GraderVerdict v = verdict.get();
        double p = v.supportedProbability();
        activityEvents.qualityChecked(p,
                p >= 0.50 ? "passed" : p >= CLEARLY_UNSUPPORTED ? "neutral" : "failed",
                selfReported);
    }

    private int effectiveConfidence(AnalysisResult result, Optional<Double> probability) {
        if (probability.isEmpty()) {
            return result.confidence();
        }
        if (probability.get() >= CLEARLY_UNSUPPORTED) {
            return result.confidence();
        }
        return (int) Math.round(probability.get() * 100);
    }

    /**
     * Pauses the rollout when the gate requests it. The measurement itself stays
     * successful: the pause, not an abort, is what holds the rollout for review.
     */
    private String pauseIfNeeded(PauseGate pauseGate, AnalysisResult result, Optional<Double> grade,
                                 int effectiveConfidence, String namespace, String rolloutName) {
        if (pauseGate == null) {
            pauseGate = PauseGate.DISABLED;
        }
        if (!pauseGate.shouldPause(result, effectiveConfidence)) {
            return null;
        }
        Log.infof("Uncertainty gate: effective confidence %d below threshold %d, pausing rollout for review",
                effectiveConfidence, pauseGate.threshold());
        String rollout = k8sTools.pauseRollout(namespace, rolloutName);
        if (rollout == null) {
            Log.warnf("Uncertainty gate requested a pause but no rollout was paused in namespace %s", namespace);
            activityEvents.pauseFailed("namespace=" + namespace + ", confidence=" + effectiveConfidence);
            return null;
        }
        // a negative grader probability marks that no second opinion was available
        activityEvents.pauseGateTriggered(result.confidence(), grade.orElse(-1.0), effectiveConfidence,
                pauseGate.threshold());
        return rollout;
    }
}
