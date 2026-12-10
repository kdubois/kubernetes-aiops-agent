#!/bin/bash
# Live OpenShift 4.22 end-to-end verification for kubernetes-agent, Ollaya
# System One grader, OpenShift User Workload Monitoring (Thanos Querier), and
# Gateway API HTTPS ingress.
#
# Usage:
#   ./e2e-scenarios.sh
#   AGENT_NAMESPACE=openshift-gitops APP_NAMESPACE=quarkus-demo ./e2e-scenarios.sh

set -euo pipefail

AGENT_NAMESPACE="${AGENT_NAMESPACE:-openshift-gitops}"
APP_NAMESPACE="${APP_NAMESPACE:-quarkus-demo}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

pass() { echo "  PASS: $*"; }
fail() { echo "  FAIL: $*"; FAILED=1; }
FAILED=0

echo "=== Dark Factory live cluster E2E check ==="
echo "  agent namespace: $AGENT_NAMESPACE"
echo "  app namespace:   $APP_NAMESPACE"
echo ""

echo "1. Ollaya System One service (/v1/models)"
MODELS=$(oc exec -n "$AGENT_NAMESPACE" deployment/kubernetes-agent -- \
  curl -sf http://ollaya."$AGENT_NAMESPACE".svc.cluster.local:11435/v1/models || true)
if echo "$MODELS" | grep -q "dark-factory-grader"; then
  pass "Ollaya serving dark-factory-grader"
else
  fail "dark-factory-grader missing from Ollaya /v1/models: $MODELS"
fi
echo ""

echo "2. OpenShift User Workload Monitoring & Thanos Querier"
TOKEN=$(oc exec -n "$AGENT_NAMESPACE" deployment/kubernetes-agent -- \
  cat /var/run/secrets/kubernetes.io/serviceaccount/token)
PROM=$(oc exec -n "$AGENT_NAMESPACE" deployment/kubernetes-agent -- \
  curl -sf --cacert /var/run/secrets/kubernetes.io/serviceaccount/service-ca.crt \
  -H "Authorization: Bearer $TOKEN" \
  --data-urlencode "query=sum by (role) (increase(http_server_requests_seconds_count{namespace=\"$APP_NAMESPACE\"}[5m]))" \
  https://thanos-querier.openshift-monitoring.svc:9091/api/v1/query || true)
if echo "$PROM" | grep -q '"status":"success"' && echo "$PROM" | grep -q '"role"'; then
  pass "Thanos Querier returned role-labelled series for $APP_NAMESPACE"
else
  fail "Thanos Querier returned no role-labelled series: $PROM"
fi
echo ""

echo "3. Gateway API HTTPS ingress"
DOMAIN=$(oc get ingresses.config/cluster -o jsonpath='{.spec.domain}')
URL="https://quarkus-demo.${DOMAIN}/"
HTTP_CODE=$(curl -s -o /dev/null -w "%{http_code}" -m 10 "$URL" || true)
if [[ "$HTTP_CODE" == "200" ]]; then
  pass "HTTPS endpoint $URL returned 200"
else
  fail "HTTPS endpoint $URL returned $HTTP_CODE"
fi
echo ""

echo "4. kubernetes-agent smoke test (real LLM + K8s + Thanos + Ollaya)"
if AGENT_NAMESPACE="$AGENT_NAMESPACE" NAMESPACE="$APP_NAMESPACE" "$SCRIPT_DIR/smoke-test.sh"; then
  pass "smoke-test.sh passed"
else
  fail "smoke-test.sh failed"
fi
echo ""

if [[ "$FAILED" -eq 0 ]]; then
  echo "All live cluster E2E checks passed."
else
  echo "One or more E2E checks failed."
  exit 1
fi
