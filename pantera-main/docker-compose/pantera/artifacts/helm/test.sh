#!/usr/bin/env bash
# =================================================================
# Helm client against a hosted `helm` repository.
#
# Covers: upload of a chart built with a unique version per run, `helm repo
# add` with credentials, `helm search repo`, `helm pull` (sha256 equals the
# uploaded archive), `helm show chart`, `helm template`, index.yaml lists
# the versions, a just-uploaded chart is available at once (a hosted
# repository has no cooldown), re-push refused, delete of the test's own
# version, requests without credentials answer 401. The fixture archives
# next to this script (cert-manager, ingress-nginx) are uploaded too.
#
# Prerequisites: the local stack is up; helm, curl, jq. The sample
# repository `helm` is created when missing. Helm's config, cache and data
# directories are temporary: the user's Helm setup is not touched.
#
# Usage: ./test.sh
# =================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=../lib/common.sh
. "$SCRIPT_DIR/../lib/common.sh"

need_cmd helm curl jq || summary "helm"
api_login || { fail "cannot sign in to the management API"; summary "helm"; }
ensure_repo helm || summary "helm"

REPO_URL="$PANTERA_URL/helm"
CHART="ct-chart"
VER="0.1.$(date +%s)"
export HELM_CONFIG_HOME="$SCRATCH/helm/config" HELM_CACHE_HOME="$SCRATCH/helm/cache" HELM_DATA_HOME="$SCRATCH/helm/data"
mkdir -p "$HELM_CONFIG_HOME" "$HELM_CACHE_HOME" "$HELM_DATA_HOME"
ADDED=""

cleanup() {
  if [ -n "$ADDED" ]; then
    curl -s -o /dev/null --max-time 30 -u "$PANTERA_CREDS" -X DELETE "$REPO_URL/charts/$CHART/$VER" || true
  fi
  cleanup_scratch
}
trap cleanup EXIT

sha() { shasum -a 256 "$1" | awk '{print $1}'; }

section "build and upload"
mkdir -p "$SCRATCH/src/$CHART/templates"
cat > "$SCRATCH/src/$CHART/Chart.yaml" <<YAML
apiVersion: v2
name: $CHART
description: Chart built by the Pantera client test
type: application
version: 0.1.0
appVersion: "1.0"
YAML
cat > "$SCRATCH/src/$CHART/values.yaml" <<'YAML'
message: hello from the client test
YAML
cat > "$SCRATCH/src/$CHART/templates/configmap.yaml" <<'YAML'
apiVersion: v1
kind: ConfigMap
metadata:
  name: {{ .Release.Name }}-config
data:
  message: {{ .Values.message | quote }}
YAML
if helm package "$SCRATCH/src/$CHART" --version "$VER" -d "$SCRATCH/pkg" >/dev/null 2>&1; then
  pass "helm package built $CHART-$VER.tgz"
else fail "helm package"; summary "helm"; fi
TGZ="$SCRATCH/pkg/$CHART-$VER.tgz"
WANT=$(sha "$TGZ")

code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 60 -u "$PANTERA_CREDS" --upload-file "$TGZ" "$REPO_URL/$CHART-$VER.tgz" || echo 000)
if [ "$code" = 201 ] || [ "$code" = 200 ]; then pass "chart upload ($code)"; ADDED=1; else fail "chart upload: $code"; summary "helm"; fi

# Fixture archives: accepted when new, refused when the version is stored already.
for f in cert-manager-v1.15.4 cert-manager-v1.17.4 ingress-nginx-4.13.3; do
  if [ -f "$SCRIPT_DIR/$f.tgz" ]; then
    code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 120 -u "$PANTERA_CREDS" --upload-file "$SCRIPT_DIR/$f.tgz" "$REPO_URL/$f.tgz" || echo 000)
    case "$code" in
      200|201|409) pass "fixture $f.tgz is stored ($code)" ;;
      *) fail "fixture $f.tgz upload: $code" ;;
    esac
  fi
done

section "helm client"
if printf '%s' "$PANTERA_PASS" | helm repo add ctlocal "$REPO_URL" --username "$PANTERA_USER" --password-stdin >/dev/null 2>&1; then
  pass "helm repo add with credentials"
else fail "helm repo add"; fi
if helm repo update >/dev/null 2>&1; then pass "helm repo update"; else fail "helm repo update"; fi

found=$(helm search repo "ctlocal/$CHART" --versions -o json 2>/dev/null | jq -r --arg v "$VER" '[.[]|select(.version==$v)]|length' 2>/dev/null || echo 0)
if [ "$found" = 1 ]; then pass "helm search lists $CHART $VER right after the upload"; else fail "helm search does not list $CHART $VER"; fi
all=$(helm search repo ctlocal/ -o json 2>/dev/null | jq -r '.[].name' 2>/dev/null || true)
expect_present "search lists the fixture charts too" "$all" "ctlocal/ingress-nginx"

mkdir -p "$SCRATCH/pulled"
if helm pull "ctlocal/$CHART" --version "$VER" -d "$SCRATCH/pulled" >/dev/null 2>&1 \
    && [ "$(sha "$SCRATCH/pulled/$CHART-$VER.tgz")" = "$WANT" ]; then
  pass "helm pull returns the archive that was uploaded (sha256)"
else fail "helm pull failed or the archive differs"; fi

shown=$(helm show chart "ctlocal/$CHART" --version "$VER" 2>/dev/null || true)
expect_present "helm show chart names the chart" "$shown" "name: $CHART"
expect_present "helm show chart shows the version" "$shown" "version: $VER"

rendered=$(helm template ct "$SCRATCH/pulled/$CHART-$VER.tgz" --set message=rendered-by-test 2>/dev/null || true)
expect_present "helm template renders the pulled chart" "$rendered" "message: \"rendered-by-test\""

idx=$(curl -s --max-time 30 -u "$PANTERA_CREDS" "$REPO_URL/index.yaml" || true)
expect_present "index.yaml lists the new version" "$idx" "version: $VER"
expect_present "index.yaml lists the fixture chart" "$idx" "ingress-nginx"
printf '%s' "$idx" > "$SCRATCH/index.yaml"
dig=$(yaml_to_json "$SCRATCH/index.yaml" 2>/dev/null | jq -r --arg c "$CHART" --arg v "$VER" '.entries[$c][]? | select(.version==$v) | .digest' 2>/dev/null || true)
if [ "$dig" = "$WANT" ]; then pass "index.yaml digest equals the sha256 of the archive"; else fail "index.yaml digest '$dig' differs from $WANT"; fi
# Where the index says the archive is; checked again after the delete.
ARCHIVE_URL=$(yaml_to_json "$SCRATCH/index.yaml" 2>/dev/null | jq -r --arg c "$CHART" --arg v "$VER" '.entries[$c][]? | select(.version==$v) | .urls[0] // empty' 2>/dev/null || true)
case "$ARCHIVE_URL" in
  http://*|https://*) ;;
  "") ;;
  *) ARCHIVE_URL="$REPO_URL/${ARCHIVE_URL#/}" ;;
esac
if [ -n "$ARCHIVE_URL" ]; then
  expect_status "archive at the URL index.yaml names" 200 GET "$ARCHIVE_URL"
else fail "index.yaml names no URL for $CHART $VER"; fi

code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 60 -u "$PANTERA_CREDS" --upload-file "$TGZ" "$REPO_URL/$CHART-$VER.tgz" || echo 000)
imm=$(api GET /api/v1/repositories/helm | jq -r '.repo.immutable // "default"')
if [ "$imm" = "false" ]; then
  if [ "$code" = 201 ] || [ "$code" = 200 ]; then pass "re-push accepted: immutable is off ($code)"; else fail "re-push with immutable off: $code"; fi
elif [ "$code" = 409 ]; then pass "re-push of the same version refused (409, immutable $imm)"
else fail "re-push: expected 409, got $code"; fi

section "delete and authentication"
code=$(http_status DELETE "$REPO_URL/charts/$CHART/$VER")
if [ "$code" = 200 ] || [ "$code" = 204 ]; then pass "DELETE of the test's own version ($code)"; else fail "DELETE of the test's own version: $code"; fi
ADDED=""
idx=$(curl -s --max-time 30 -u "$PANTERA_CREDS" "$REPO_URL/index.yaml" || true)
expect_absent "index.yaml no longer lists the deleted version" "$idx" "version: $VER"
if [ -n "$ARCHIVE_URL" ]; then expect_status "archive is gone after the delete" 404 GET "$ARCHIVE_URL"; fi

c=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 "$REPO_URL/index.yaml" || echo 000)
if [ "$c" = 401 ]; then pass "index.yaml without credentials is refused (401)"; else fail "index.yaml without credentials: $c"; fi
c=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 --upload-file "$SCRIPT_DIR/ingress-nginx-4.13.3.tgz" "$REPO_URL/anon-$VER.tgz" || echo 000)
if [ "$c" = 401 ]; then pass "upload without credentials is refused (401)"; else fail "upload without credentials: $c"; fi
if helm repo add ctanon "$REPO_URL" >/dev/null 2>&1; then fail "helm repo add without credentials succeeded"; else pass "helm repo add without credentials fails"; fi

summary "helm"
