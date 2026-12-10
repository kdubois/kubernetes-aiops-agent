# Kubernetes Agent Development Guide

Repository: `cloud-native-dark-factory/kubernetes-aiops-agent` (container image `ghcr.io/cloud-native-dark-factory/kubernetes-agent`).

Quarkus-based autonomous AI agent that analyzes Kubernetes rollouts and CI preview deployments, coordinates LLM analysis with a `/v1/systemone` decision model, and delegates remediation to `sandbox-coding-agent` over A2A. This is an experimental project: prioritize simplicity over backwards compatibility.

Do not create summary or migration documents. If a change is made, update the relevant code and documentation in place.

## Overview

**Stack:** Quarkus 4.x, LangChain4j declarative agents, Fabric8 Kubernetes client, A2A protocol

**Principles:**
1. Use declarative annotations (`@Agent`, `@LoopAgent`, `@SequenceAgent`, `@ParallelAgent`)
2. Single responsibility per agent
3. Records for type-safe data contracts between agents
4. Keep it simple

## Project Layout

```
src/main/java/dev/kevindubois/rollout/agent/
  a2a/
    A2AAgentExecutor.java           # A2A protocol executor
    KubernetesAgentCard.java        # A2A agent card (JSON-RPC discovery)
  analysis/
    AnalysisOrchestratorAgent.java  # Top-level orchestrator (@SequenceAgent)
    AnalysisService.java            # Shared analysis entry point (REST + A2A)
    AnalysisDataAgent.java          # Diagnostics ∥ RolloutStatus ∥ Metrics ∥ Prometheus (@ParallelAgent)
    DiagnosticsDataAgent.java       # Non-AI: pod logs, resource state
    RolloutStatusDataAgent.java     # Non-AI: rollout phase, step, traffic weights
    MetricsDataAgent.java           # Non-AI: /q/metrics scraping
    PrometheusDataAgent.java        # Non-AI: deterministic PromQL business conversion metrics (Thanos Querier)
    DataCombinerAgent.java          # Non-AI: merges diagnostics, rollout status, metrics, and Prometheus reports
    AnalysisAgent.java              # AI: decide promote/rollback, write analysis + rootCause
    AnalysisGrader.java             # System One grader: parallel atomic questions over compact JSON state
    FactoryDecisionPolicy.java      # Deterministic Java routing (promote, gather_more_evidence, repair, stop)
    GraderVerdict.java              # Record: atomic System One probabilities + supported-probability mapping
    FailureMode.java                # Enum: healthy, code_defect, business_regression, operational_failure
    FactoryAction.java              # Enum: promote, gather_more_evidence, repair, stop
    RoutingContext.java             # Record: retry attempt, repair budget, finalMeasurement guard
    FactoryDecision.java            # Record: routed FactoryAction, reason, and GraderVerdict
    AnalysisEscalation.java         # Second-opinion tier: re-analyzes a disputed conclusion before routing
  api/
    KubernetesAgentResource.java    # REST endpoint: POST /analyze
    KubernetesAgentRequest.java     # REST request DTO (userId, prompt, context)
    KubernetesAgentResponse.java    # REST response DTO (promote, confidence, analysis, ...)
    RolloutSummaryResource.java     # REST endpoint: GET /rollout/summary
    RolloutControlResource.java     # REST endpoints: POST /rollout/promote, /rollout/abort
  k8s/
    K8sTools.java                   # getCanaryDiagnostics, getCanaryMetrics, getRolloutStatus (structured concurrency)
    RolloutStatusData.java          # Record: rollout phase, step, weights, pod counts
  prometheus/
    PrometheusClient.java           # HTTP/TLS client for OpenShift Thanos Querier (/api/v1/query)
    PrometheusSample.java           # Record: instant-vector label/value sample
    ConversionStats.java            # Wilson 95% CI, two-proportion z-score, and SLO breach checks
  observability/
    ActivityEventListener.java      # Publishes agent activity events for the demo UI
    ActivityEventsResource.java     # REST endpoint: activity event stream
  remediation/
    RemediationAgent.java           # Triggers remediation after the decision event (gate + compose)
    RemediationDelegator.java       # Background A2A call to the remediation-agent, publishes outcome events
    a2a/
      RemediationA2AAgent.java         # Typed client interface for the remote A2A agent
      RemediationA2AAgentProducer.java # Lazy LangChain4j A2A client builder (agent card over HTTP)
      RemediationRequest.java          # A2A request contract (repoUrl, rootCause, analysis, ...)
      RemediationResponse.java         # A2A response contract (status, prLink/issueLink, evidence)
  utils/
    TextUtils.java                  # Shared text utilities (truncate, isValidGitHubArtifactUrl)
deployment/
  deployment.yaml                   # K8s Deployment (512Mi–2Gi memory), probes: /q/health
  rbac.yaml                         # ClusterRole: read pods/logs/events/rollouts; exec pods
  service.yaml                      # ClusterIP :8080
  secret.yaml.template              # API key template — copy and fill before deploying
```

## Prerequisites

Java 25+, Maven 3.8+, kubectl/oc, an API key for any OpenAI-compatible endpoint, Kubernetes cluster with Argo Rollouts + `rollouts-plugin-metric-ai`. For the `/v1/systemone` decision-model grader, point `quarkus.langchain4j.typesafe.decisionmodel.base-url` and `model-name` at a self-hosted Ollaya container with `TYPESAFE_API_KEY=local` (or supply a hosted `TYPESAFE_API_KEY`; when the key is unset or `"missing"`, `AnalysisGrader` disables itself and `PauseGate` uses self-reported confidence).

## Development

### Local Setup

In local dev, credentials are read from environment variables via `application.properties` fallback:

```bash
export ANALYSIS_API_KEY="..."   # Any OpenAI-compatible API key

./mvnw quarkus:dev
./mvnw quarkus:dev -Drun.mode=console   # Interactive console mode
```

In production, credentials come from the `kubernetes-agent` Kubernetes Secret. Vault is an optional path: add `vault` to `QUARKUS_PROFILE` and set `VAULT_ADDR` and the Kubernetes auth role. The reference OpenShift deployment uses Vault, bootstrapped by the `dark-factory-gitops` repository.

**Profiles:** `dev`, `prod`

### Agent Pattern

```java
@Agent(outputKey = "result", description = "...")
public interface MyAgent {
    @SystemMessage("You are a specialized agent for [task]. Guidelines: ...")
    String execute(String input);
}
```

Use `@LoopAgent` for retry loops, `@SequenceAgent` for ordered steps, `@ParallelAgent` for concurrent non-AI work.

### Structured output

The framework owns the output contract: LangChain4j generates the JSON format from the
agent method's return type — nested records and enums included — and appends it to the
user message. Consequences:

- Field semantics live in `@Description` annotations on the result record
  (`dev.langchain4j.model.output.structured.Description`); the descriptions ride along
  with the injected format. The system prompt carries decision logic and rules, never
  a schema sketch or field documentation.
- The one output rule that stays in the prompt: JSON escaping — never put unescaped
  double quotes inside a string value; quote log excerpts with single quotes.
- Do not unit-test the framework's schema injection or the `@Description` plumbing.
  The labelled eval (`AnalysisEvalTest`, run before and after) is the guard for
  output-contract changes.

## Building and Deploying

### Fast path (no version bump)

```bash
quarkus build --no-tests && quarkus image push --also-build
kubectl rollout restart deployment/kubernetes-agent -n argo-rollouts
kubectl rollout status deployment/kubernetes-agent -n argo-rollouts
```

The namespace is `argo-rollouts` for the standalone manifests in `deployment/`. The reference OpenShift deployment runs the agent in `openshift-gitops` next to Argo CD.

### Version bump

Update the image tag in `deployment/kustomization.yaml`, commit, and push. Argo CD will sync.

### Full multi-platform build

```bash
docker buildx build --platform linux/amd64,linux/arm64 \
  -t ghcr.io/cloud-native-dark-factory/kubernetes-agent:v<version> --push .
```

## Testing

```bash
./mvnw test
./mvnw test -Dtest=K8sToolsTest

# Labelled analysis evaluation (calls the live model, opt-in):
ANALYSIS_API_KEY=... ANALYSIS_BASE_URL=... ANALYSIS_MODEL=... \
  ./mvnw test -Dtest=AnalysisEvalTest -Danalysis.eval=true
```

Test logic, not the language or the framework: no tests that construct records and
assert their accessors, and no test that re-proves a mock-chain glue path another test
already covers. Keep the tests that pin behaviour the analysis depends on — the
pipeline scenarios, metric aggregation and window semantics, grader banding, the pause
gate, and REST error mapping.

The evaluation cases live in `src/test/resources/analysis-eval.json`; the report is written to `target/analysis-eval-report.md`. Run it before and after changing the `AnalysisAgent` prompt or model, and add a case whenever a new failure mode matters.

## Workflow

The analysis request from the plugin triggers this sequence:

1. `AnalysisDataAgent` — `DiagnosticsDataAgent`, `RolloutStatusDataAgent`, and `MetricsDataAgent` run concurrently using only Kubernetes tools (no LLM).
2. `DataCombinerAgent` — merges the three reports into a single `diagnosticData` string.
3. `AnalysisAgent` — decides promote/rollback in a single pass and writes the analysis, root cause, and confidence.
4. `AnalysisGrader` — after the workflow, the System One decision model grades the evidence in a single parallel `/v1/systemone` call using three atomic questions (`conclusion_contradicted`, `evidence_sufficient`, and `failure_mode`) over a compact (<700 token) structured JSON state containing deterministic Java threshold checks (`checks`), rollout status, metrics, and signal-filtered logs. When `TYPESAFE_BASE_URL` points at a self-hosted runtime such as Ollaya, the grader stays enabled without an external TypeSafe cloud key.
5. `AnalysisEscalation` — the second-opinion tier (Confidence Cascade shape): a clearly disputed conclusion (`supportedProbability < 0.30`) is re-analyzed once by a different model over the same diagnostic data and re-graded before routing. The second-opinion model is configured via `ANALYSIS_SECOND_OPINION_*` env vars.
6. `FactoryDecisionPolicy` — combines the calibrated probabilities with deterministic retry-budget state (`RoutingContext`) in Java to return `promote`, `gather_more_evidence`, `repair`, or `stop`. `gather_more_evidence` never triggers `RemediationAgent`, and on a `finalMeasurement` it blocks unverified 100% promotion. `stop` halts automated code repair when the repair budget is exhausted or an operational failure is detected.
7. `RemediationAgent` — triggered by `AnalysisService` after the decision event is published, strictly gated by `FactoryAction`. On `repair` with budget remaining (or an operational failure under `stop`, which opens a GitHub issue), it delegates to `sandbox-coding-agent` over A2A on a background thread.
8. Response returned synchronously to the plugin (`promote`, `confidence`, `analysis`, `rootCause`, `pausedRollout`, `action`) — the decision is not delayed by the sandbox run. Evaluate the System One model deterministically with `TYPESAFE_BASE_URL=http://localhost:11435 TYPESAFE_MODEL=dark-factory-grader TYPESAFE_API_KEY=local ./mvnw test -Dtest=SystemOneBenchmarkTest -Dsystemone.eval=true`, or end-to-end with `-Dtest=GraderEvalTest -Dgrader.eval=true`.
8. If `pauseOnUncertainty` is enabled and the result promotes with confidence below `uncertaintyThreshold`, the rollout is paused for human review (`spec.paused` patch, namespaced Role required). The human decision is served by `POST /rollout/promote` (unpause) and `POST /rollout/abort` (status subresource `abort` signal) in `RolloutControlResource`.
9. When the sandbox run finishes, the delegator publishes the outcome through the activity events:
   - Operational signals (OOM, memory leak, heap warnings) → GitHub issue
   - Code bugs (NPE, wrong value, logic error) → GitHub PR

Note: the A2A call is not a framework-level `@A2AClientAgent` subagent — in the current langchain4j-agentic version that annotation fetches the agent card eagerly at graph build time, `optional = true` is ignored on non-AI agents, and `async = true` subagents block the root call. See `upstream-issues.txt`.

## Debugging

```bash
kubectl logs -f deployment/kubernetes-agent -n argo-rollouts
kubectl logs deployment/kubernetes-agent -n argo-rollouts | grep -i "error\|tool"

# Health check
kubectl port-forward -n argo-rollouts svc/kubernetes-agent 8080:8080
curl http://localhost:8080/q/health
```

**Common issues:**

| Symptom | Fix |
|---|---|
| Pod not starting | Check the `kubernetes-agent` Secret exists, or that Vault is reachable if the `vault` profile is active |
| API key errors | Verify the secret keys match the expected env vars (ANALYSIS_API_KEY) |
| Tool calls failing | Check RBAC — agent needs read access to pods, logs, events |
| Remediation not delegated | The A2A agent card is fetched lazily from `remediation.agent.url`; check the remediation-agent service is up and the URL resolves |

## Code Standards

- Clean, idiomatic Quarkus code. No overengineering — the simplest solution that works.
- No repetition, no boilerplate. Prefer records over object mappers or manual DTO mapping; use Java 25 idioms (records, pattern matching, sealed types, text blocks) where they fit.
- Records for DTOs — no mutable state in data contracts.
- `@SystemMessage` should define role, output format, and constraints; `@UserMessage` passes runtime data.
- Log at `debug` for per-operation detail, `info` for decisions, `error` for failures.
- Use `Log.infof` (parametrized) instead of `MessageFormat.format` for logging.
- Format: `./mvnw fmt:format`

## Feature Checklist

- [ ] Simple, clean, concise code
- [ ] Follows declarative agent pattern
- [ ] System and user messages are specific and well-structured
- [ ] Error handling and logging are appropriate
- [ ] Tests added and passing
- [ ] `README.md` updated if behaviour changed
- [ ] No compiler warnings

## Resources

- [Quarkus](https://quarkus.io/guides/) | [Quarkus LangChain4j](https://docs.quarkiverse.io/quarkus-langchain4j/dev/) | [LangChain4j](https://docs.langchain4j.dev/)
- [Argo Rollouts](https://argo-rollouts.readthedocs.io/) | [Kubernetes Client](https://quarkus.io/guides/kubernetes-client) | [Fabric8 Kubernetes Client](https://github.com/fabric8io/kubernetes-client)
