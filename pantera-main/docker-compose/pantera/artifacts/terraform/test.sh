#!/usr/bin/env bash
# =================================================================
# Terraform and OpenTofu CLIs against `terraform-proxy` repositories.
#
# Covers:
#   --terraform  `terraform init` through `terraform_proxy` (remote
#                registry.terraform.io): a small provider (hashicorp/random)
#                at a version older than the cooldown window and a small
#                registry module (cloudposse/label/null, served from a
#                GitHub source that Pantera re-packs from codeload). The lock
#                file holds the provider with its hashes and the zh: hash of
#                this platform equals the line of the SHA256SUMS Pantera
#                serves; Pantera stored the zip, SHA256SUMS, signature and
#                module archive; the download answers point at Pantera, not
#                upstream; the module archive has the module at its root; a
#                second init in a fresh directory with an empty plugin cache
#                is served by Pantera again (200).
#   --tofu       the same with `tofu init` through `opentofu_proxy` (remote
#                registry.opentofu.org).
#   --releases   /releases/ of terraform_proxy: a small HashiCorp release
#                file listed in its SHA256SUMS downloads with the listed
#                sha256 (SHA256SUMS and signature fetched through Pantera,
#                equal to upstream), a name the SHA256SUMS does not list and
#                the cache's <file>.sha256 answer 404, the listing shows the
#                cached file, and opentofu_proxy serves the same release (it
#                checks releases against the same scope). /releases/ needs a
#                trusted key in scope terraform:registry.terraform.io/hashicorp,
#                pinned by a hashicorp/* provider download on terraform_proxy:
#                this section makes that download first.
#   --keyring    the admin API lists a trusted key, pinned on first use, in
#                terraform:registry.terraform.io/hashicorp and
#                terraform:registry.opentofu.org/hashicorp; it is the key the
#                registry advertises and the one Pantera's download answer
#                names.
#   --cooldown   for both repositories: a provider version released inside
#                the window RIGHT NOW (and at least FRESH_MIN_AGE ago) is
#                found upstream among providers that release often, judged
#                by the date Pantera uses (the v1
#                versions list's `discovered` when the registry gives it, as
#                registry.opentofu.org does, else the v2 API's
#                `published-at`, as for registry.terraform.io; the download
#                answer also takes the SHA256SUMS Last-Modified when newer).
#                The fresh version is missing from the versions list, its
#                download answer and package answer 403 blocked, the CLI
#                cannot init it, and an old version of the same provider is
#                listed, answered and installed by the CLI. The same for a
#                registry module that releases often (`get` installs it):
#                hidden from the module versions list, download answer and
#                archive 403 blocked, an old version served. A HashiCorp
#                release inside the window (date: Last-Modified of its
#                SHA256SUMS) is refused under /releases/.
#
# Not covered here: a pending (changed) key, an unsigned namespace and a
# tampered package need a hostile upstream; TerraformCliIT in
# terraform-adapter covers them.
#
# Prerequisites: the local stack is up; terraform and/or tofu, curl, jq,
# python3. The sample repositories terraform_proxy and opentofu_proxy are
# created when missing. The CLIs run with a temporary HOME, CLI
# configuration (TF_CLI_CONFIG_FILE), data directory and empty plugin
# cache: ~/.terraformrc, ~/.tofurc and the user's plugin cache are not
# read or touched. The first provider downloads pin publisher keys on
# first use in the local keyring (HashiCorp's, OpenTofu's, and the one of
# the provider the cooldown section installs).
#
# Environment (besides lib/common.sh): CLI_MAX_MB (default 64), the
# largest provider zip the cooldown section lets the CLI install;
# FRESH_MIN_AGE (default 900 s), the youngest a fresh version may be;
# COOL_CANDIDATES / COOL_MODULES / COOL_PRODUCTS replace the lists of
# providers / modules / HashiCorp products searched for a fresh version.
#
# Usage:
#   ./test.sh                 # everything
#   ./test.sh --terraform     # terraform init through terraform_proxy
#   ./test.sh --tofu          # tofu init through opentofu_proxy
#   ./test.sh --releases      # /releases/ files
#   ./test.sh --keyring       # PGP keys pinned on first use
#   ./test.sh --cooldown      # fresh versions refused, old ones served
# Flags can be combined.
# =================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=../lib/common.sh
. "$SCRIPT_DIR/../lib/common.sh"

NAME="terraform"
TF_REPO="terraform_proxy"
TF_HOST="registry.terraform.io"
TOFU_REPO="opentofu_proxy"
TOFU_HOST="registry.opentofu.org"

# Small provider and module of the init sections; the version is chosen
# at run time: the newest one older than the window.
PROVIDER="hashicorp/random"
MODULE="cloudposse/label/null"

# Providers that release often, small ones first: the first one with a
# version inside the window is used. A big one is only asked for answers
# and refused by the CLI; it is installed only when its zip is small.
COOL_CANDIDATES="${COOL_CANDIDATES:-newrelic/newrelic pagerduty/pagerduty datadog/datadog grafana/grafana cloudflare/cloudflare integrations/github hashicorp/kubernetes hashicorp/google hashicorp/azurerm hashicorp/aws}"
# Registry modules that release often (the IBM ones almost daily).
COOL_MODULES="${COOL_MODULES:-terraform-ibm-modules/cos/ibm terraform-ibm-modules/secrets-manager/ibm terraform-ibm-modules/landing-zone-vpc/ibm terraform-ibm-modules/kms-all-inclusive/ibm terraform-ibm-modules/base-ocp-vpc/ibm terraform-google-modules/kubernetes-engine/google terraform-aws-modules/lambda/aws terraform-aws-modules/iam/aws terraform-aws-modules/vpc/aws}"
# HashiCorp products that release often, for the /releases/ cooldown.
COOL_PRODUCTS="${COOL_PRODUCTS:-vault consul terraform nomad packer boundary terraform-provider-aws terraform-provider-azurerm terraform-provider-google}"
# The CLI installs a provider of the cooldown section only up to this size.
CLI_MAX_MB="${CLI_MAX_MB:-64}"
# A fresh version must be at least this old (seconds): Pantera keeps a
# provider's v2 release dates 10 minutes, so a version published after they
# were read has no date in Pantera until they are read again.
FRESH_MIN_AGE="${FRESH_MIN_AGE:-900}"
# Small HashiCorp products for /releases/.
RELEASE_PRODUCTS="hc-install terraform-provider-null"

usage() { sed -n '3,/^# =====/p' "$0" | sed '$d' | sed 's/^# \{0,1\}//'; }

DO_TF=0 DO_TOFU=0 DO_REL=0 DO_KEYS=0 DO_COOL=0
if [ "$#" -eq 0 ]; then DO_TF=1 DO_TOFU=1 DO_REL=1 DO_KEYS=1 DO_COOL=1; fi
for arg in "$@"; do
  case "$arg" in
    --terraform) DO_TF=1 ;;
    --tofu) DO_TOFU=1 ;;
    --releases) DO_REL=1 ;;
    --keyring) DO_KEYS=1 ;;
    --cooldown) DO_COOL=1 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown option: $arg (see --help)" >&2; exit 2 ;;
  esac
done

need_cmd curl jq python3 perl shasum || summary "$NAME"
api_login || { fail "cannot sign in to the management API"; summary "$NAME"; }
ensure_repo "$TF_REPO" "$TOFU_REPO" || summary "$NAME"

# ---------------------------------------------------------------
# CLI environment: nothing of the user's own Terraform/OpenTofu setup.
# ---------------------------------------------------------------
unset TF_CLI_ARGS TF_CLI_ARGS_init TF_DATA_DIR TF_PLUGIN_CACHE_DIR TF_LOG TF_LOG_PATH \
  TF_LOG_CORE TF_LOG_PROVIDER TF_WORKSPACE TF_PLUGIN_CACHE_MAY_BREAK_DEPENDENCY_LOCK_FILE \
  TF_CLI_CONFIG_FILE TOFU_CLI_CONFIG_FILE TF_REGISTRY_DISCOVERY_RETRY TF_REGISTRY_CLIENT_TIMEOUT
for v in $(env | sed -n 's/^\(TF_TOKEN_[A-Za-z0-9_]*\)=.*/\1/p'); do unset "$v"; done
export CHECKPOINT_DISABLE=1 TF_IN_AUTOMATION=1 TF_INPUT=0

BIN="$SCRATCH/bin"   # scripts this test writes
DL="$SCRATCH/dl"     # what it downloads
mkdir -p "$BIN" "$DL" "$SCRATCH/home"

OS_ARCH="$(uname -s | tr 'A-Z' 'a-z')/$(uname -m | sed 's/x86_64/amd64/; s/aarch64/arm64/')"

# ---------------------------------------------------------------
# Upstream release dates, read the way Pantera reads them
# (terraform-adapter RegistryClient): a version's `discovered` in the v1
# versions list when present, else `published-at` of the v2 API, asked only
# when a version lacks `discovered`. No date at all: "undated".
# Output, newest first: version, date, age (s), class (fresh/old/edge/
# undated), stable (1/0), platform (os/arch; the preferred one if listed).
# ---------------------------------------------------------------
cat > "$BIN/regdates.py" <<'PY'
import datetime, json, re, sys, time

def load(path):
    try:
        with open(path) as f:
            return json.load(f)
    except Exception:
        return {}

def epoch(s):
    if not isinstance(s, str) or not s.strip():
        return None
    s = s.strip().replace("Z", "+00:00")
    if "." in s:
        head, rest = s.split(".", 1)
        frac = ""
        while rest and rest[0].isdigit():
            frac, rest = frac + rest[0], rest[1:]
        s = head + "." + (frac + "000000")[:6] + rest
    try:
        t = datetime.datetime.fromisoformat(s)
    except ValueError:
        return None
    if t.tzinfo is None:
        return None
    return int(t.timestamp())

v1, v2 = load(sys.argv[1]), load(sys.argv[2])
kind, window, margin, pref = sys.argv[3], int(sys.argv[4]), int(sys.argv[5]), sys.argv[6]
youngest = int(sys.argv[7])
if kind == "provider":
    entries = [e for e in v1.get("versions", []) or [] if isinstance(e, dict)]
else:
    entries = [e for m in v1.get("modules", []) or [] if isinstance(m, dict)
               for e in m.get("versions", []) or [] if isinstance(e, dict)]
later = {}
for inc in v2.get("included", []) or []:
    if isinstance(inc, dict) and inc.get("type") == kind + "-versions":
        a = inc.get("attributes") or {}
        if isinstance(a.get("version"), str) and epoch(a.get("published-at")) is not None:
            later[a["version"]] = a["published-at"]
now = int(time.time())
rows = []
for e in entries:
    ver = e.get("version")
    if not isinstance(ver, str):
        continue
    iso = e.get("discovered") if epoch(e.get("discovered")) is not None else later.get(ver)
    ep = epoch(iso)
    plats = ["%s/%s" % (p.get("os"), p.get("arch")) for p in e.get("platforms", []) or []
             if isinstance(p, dict)]
    plat = pref if pref in plats else (plats[0] if plats else "-")
    if ep is None:
        cls, age = "undated", "-"
    else:
        age = now - ep
        if youngest <= age < window - margin:
            cls = "fresh"
        elif age > window + margin:
            cls = "old"
        else:
            cls = "edge"
    stable = 1 if re.fullmatch(r"\d+\.\d+\.\d+", ver) else 0
    rows.append((ep if ep is not None else -1, ver, iso or "-", age, cls, stable, plat))
rows.sort(key=lambda r: r[0], reverse=True)
for r in rows:
    print("%s\t%s\t%s\t%s\t%s\t%s" % r[1:])
PY

# reg_table <registry host> <provider|module> <coords> <window secs> [os/arch]
reg_table() {
  local host=$1 kind=$2 coords=$3 win=$4 pref=${5:--} v1 v2
  v1=$(mktemp "$DL/v1.XXXXXX"); v2=$(mktemp "$DL/v2.XXXXXX")
  upstream "https://$host/v1/${kind}s/$coords/versions" > "$v1"
  [ -s "$v1" ] || return 1
  if jq -e --arg k "$kind" \
      '(if $k == "provider" then [.versions[]?] else [.modules[]?.versions[]?] end)
       | any((.discovered // "") == "")' "$v1" >/dev/null 2>&1; then
    upstream "https://$host/v2/${kind}s/$coords?include=${kind}-versions" > "$v2"
  fi
  python3 -I "$BIN/regdates.py" "$v1" "$v2" "$kind" "$win" "$COOLDOWN_MARGIN_SECS" "$pref" "$FRESH_MIN_AGE"
}

# date_source <registry host> <provider|module> <coords>: which upstream date
# Pantera reads for the package.
date_source() {
  if upstream "https://$1/v1/${2}s/$3/versions" | jq -e --arg k "$2" \
      '(if $k == "provider" then [.versions[]?] else [.modules[]?.versions[]?] end)
       | length > 0 and all((.discovered // "") != "")' >/dev/null 2>&1; then
    echo "v1 versions list, discovered"
  else
    echo "v2 API, published-at"
  fi
}

# last_modified <url>: Last-Modified of the last answer, redirects followed.
last_modified() {
  curl -sIL --max-time 30 "$1" 2>/dev/null \
    | awk 'tolower($1)=="last-modified:"{sub(/^[^:]*: */,""); gsub(/\r/,""); v=$0} END{print v}'
}

# content_length <url>: size in bytes, redirects followed; empty when unknown.
content_length() {
  curl -sIL --max-time 30 "$1" 2>/dev/null \
    | awk 'tolower($1)=="content-length:"{gsub(/\r/,"",$2); v=$2} END{print v}'
}

# upstream_answer <host> <ns/type> <version> <os/arch>: the registry's own
# download answer.
upstream_answer() { upstream "https://$1/v1/providers/$2/$3/download/$4"; }

# pick_old <host> <ns/type> <window> <os/arch> [table]: the newest stable
# version older than the window by the registry date AND by the
# Last-Modified of its SHA256SUMS (the download answer takes the newer of
# the two). Sets PICK_VER PICK_DATE PICK_PLAT PICK_SUMS_DATE.
pick_old() {
  local host=$1 coords=$2 win=$3 pref=$4 table=${5:-} ver iso age cls stable plat lm n=0
  PICK_VER="" PICK_DATE="" PICK_PLAT="" PICK_SUMS_DATE=""
  if [ -z "$table" ]; then table=$(reg_table "$host" provider "$coords" "$win" "$pref") || return 1; fi
  while IFS=$'\t' read -r ver iso age cls stable plat; do
    [ "$cls" = old ] && [ "$stable" = 1 ] || continue
    n=$((n + 1)); [ "$n" -le 5 ] || break
    lm=$(upstream_answer "$host" "$coords" "$ver" "$plat" | jq -r '.shasums_url // empty' 2>/dev/null || true)
    if [ -n "$lm" ]; then lm=$(last_modified "$lm"); fi
    if [ -n "$lm" ] && ! old_enough "$lm" "$win"; then
      info "$coords $ver: SHA256SUMS Last-Modified $lm is inside the window, next one"
      continue
    fi
    PICK_VER=$ver PICK_DATE=$iso PICK_PLAT=$plat PICK_SUMS_DATE=$lm
    return 0
  done <<EOF
$table
EOF
  return 1
}

# pick_old_module <host> <ns/name/provider> <window>: PICK_VER PICK_DATE.
pick_old_module() {
  local table ver iso age cls stable plat
  PICK_VER="" PICK_DATE=""
  table=$(reg_table "$1" module "$2" "$3") || return 1
  while IFS=$'\t' read -r ver iso age cls stable plat; do
    if [ "$cls" = old ] && [ "$stable" = 1 ]; then PICK_VER=$ver PICK_DATE=$iso; return 0; fi
  done <<EOF
$table
EOF
  return 1
}

# version_listed <versions JSON> <version>: exact match in .versions[].version.
version_listed() {
  printf '%s' "$1" | jq -e --arg v "$2" '[.versions[]?.version] | index($v) != null' >/dev/null 2>&1
}

# get_anon <url> <file> [curl args]: GET without credentials (as the CLIs
# do); prints the status.
get_anon() {
  local url=$1 out=$2
  shift 2
  curl -s -o "$out" -w '%{http_code}' --max-time 120 "$@" "$url" 2>/dev/null || echo "000"
}

sha_of() { shasum -a 256 "$1" | awk '{print $1}'; }

# run_limited <secs> <cmd...>: runs the command, killed after <secs>.
run_limited() {
  local secs=$1
  shift
  perl -e 'alarm shift; exec @ARGV or die "exec: $!"' "$secs" "$@"
}

# write_cli_config <file> <registry host> <repository URL>
write_cli_config() {
  mkdir -p "$(dirname "$1")"
  cat > "$1" <<HCL
# Only the registry, through Pantera; no implicit local plugin mirrors.
provider_installation {
  direct {}
}

host "$2" {
  services = {
    "providers.v1" = "$3/v1/providers/",
    "modules.v1"   = "$3/v1/modules/"
  }
}
HCL
}

# cli_init <cli> <config> <work dir> <plugin cache dir> <log>: `init` in the
# work dir with an empty plugin cache and a temporary HOME.
cli_init() {
  local cli=$1 cfg=$2 work=$3 cache=$4 log=$5
  mkdir -p "$cache"
  ( cd "$work" && HOME="$SCRATCH/home" TF_CLI_CONFIG_FILE="$cfg" TF_PLUGIN_CACHE_DIR="$cache" \
      TF_DATA_DIR="$work/.terraform" TF_LOG=debug TF_LOG_PATH="$work/cli-debug.log" \
      run_limited 600 "$cli" init -input=false -no-color ) > "$log" 2>&1
}

# show_log <log>: the last lines of a CLI log.
show_log() {
  tail -n "${2:-12}" "$1" 2>/dev/null | sed '/^[[:space:]]*$/d' | while IFS= read -r l; do info "| $l"; done
}

# lock_block <lock file> <provider address>: the provider's block.
lock_block() {
  awk -v a="provider \"$2\" {" 'index($0, a)==1{on=1} on{print} on && /^}/{exit}' "$1" 2>/dev/null
}

# tree_names <repo> <path>: names the storage holds under the path.
tree_names() {
  api GET "/api/v1/repositories/$1/tree?path=$(printf '%s' "$2" | sed 's/+/%2B/g')" \
    | jq -r '.items[]?.name' 2>/dev/null || true
}

# await_stored <repo> <dir> <name>: true once the storage lists the file.
await_stored() {
  local i
  for i in 1 2 3 4 5 6 7 8 9 10; do
    if tree_names "$1" "$2" | grep -qxF -- "$3"; then return 0; fi
    sleep 1
  done
  return 1
}

# trusted_keys <scope>: key ids trusted in the scope, one per line.
trusted_keys() {
  api GET "/api/v1/admin/pgp-keys?scope=$1" \
    | jq -r '.keys[]? | select(.state == "trusted") | .key_id_hex' 2>/dev/null || true
}

# Provider version of the init sections, per registry host (chosen once).
TF_PV="" TOFU_PV=""
# provider_version <repo> <host>: prints the version; empty when none.
provider_version() {
  local repo=$1 host=$2 win
  if [ "$host" = "$TF_HOST" ] && [ -n "$TF_PV" ]; then echo "$TF_PV"; return 0; fi
  if [ "$host" = "$TOFU_HOST" ] && [ -n "$TOFU_PV" ]; then echo "$TOFU_PV"; return 0; fi
  win=$(cooldown_window_secs "$repo"); win=${win:-0}
  pick_old "$host" "$PROVIDER" "$win" "$OS_ARCH" >/dev/null || return 0
  echo "$PICK_VER"
}

# ensure_pin <repo> <host>: a hashicorp/* download answer on the repository,
# which pins the key the registry advertises when the scope has none yet.
ensure_pin() {
  local repo=$1 host=$2 scope="terraform:$2/hashicorp" pv code
  if [ -n "$(trusted_keys "$scope")" ]; then return 0; fi
  pv=$(provider_version "$repo" "$host")
  [ -n "$pv" ] || { info "no $PROVIDER version older than the window on $host"; return 1; }
  code=$(get_anon "$PANTERA_URL/$repo/v1/providers/$PROVIDER/$pv/download/$OS_ARCH" "$DL/pin.json")
  info "scope $scope had no trusted key: $PROVIDER $pv download answer on $repo: $code (pins on first use)"
  [ -n "$(trusted_keys "$scope")" ]
}

# ---------------------------------------------------------------
# --terraform / --tofu
# ---------------------------------------------------------------
# cli_suite <cli> <repo> <registry host>
cli_suite() {
  local cli=$1 repo=$2 host=$3 base plat os arch win pv pdate mv mdate cfg work work2 log
  local lock blk sums_file zip zipsum ans code url ver_json hdr tget tgz mod_json h1a h1b
  section "$cli init through $repo ($host)"
  need_cmd "$cli" || return 0
  base="$PANTERA_URL/$repo"
  plat=$(HOME="$SCRATCH/home" "$cli" version -json 2>/dev/null | jq -r '.platform // empty' 2>/dev/null || true)
  [ -n "$plat" ] || plat=$(printf '%s' "$OS_ARCH" | tr '/' '_')
  os=${plat%_*} arch=${plat#*_}
  win=$(cooldown_window_secs "$repo"); win=${win:-0}

  if ! pick_old "$host" "$PROVIDER" "$win" "$os/$arch"; then
    fail "no stable $PROVIDER version older than the window found on $host"; return 0
  fi
  pv=$PICK_VER pdate=$PICK_DATE
  if [ "$host" = "$TF_HOST" ]; then TF_PV=$pv; else TOFU_PV=$pv; fi
  if ! pick_old_module "$host" "$MODULE" "$win"; then
    fail "no stable $MODULE version older than the window found on $host"; return 0
  fi
  mv=$PICK_VER mdate=$PICK_DATE
  info "$PROVIDER $pv (released $pdate, $(age_of "$pdate") ago), $MODULE $mv (released $mdate); platform $plat"
  info "release dates read from the $(date_source "$host" provider "$PROVIDER")"

  cfg="$SCRATCH/$cli/cli.tfrc"
  write_cli_config "$cfg" "$host" "$base"
  work="$SCRATCH/$cli/init1"; mkdir -p "$work"
  cat > "$work/main.tf" <<HCL
terraform {
  required_providers {
    random = {
      source  = "$PROVIDER"
      version = "= $pv"
    }
  }
}

module "label" {
  source  = "$MODULE"
  version = "$mv"
  name    = "client-test"
}
HCL
  log="$work/init.log"
  lock="$work/.terraform.lock.hcl"
  local inited=0
  if cli_init "$cli" "$cfg" "$work" "$SCRATCH/$cli/cache1" "$log"; then inited=1; fi
  # The SHA256SUMS Pantera serves, asked for after the init.
  sums_file="$DL/$cli-sums"
  zip="terraform-provider-random_${pv}_${os}_${arch}.zip"
  code=$(get_anon "$base/providers/$PROVIDER/$pv/terraform-provider-random_${pv}_SHA256SUMS" "$sums_file")
  zipsum=$(awk -v f="$zip" '$2==f || $2=="*"f {print $1}' "$sums_file" 2>/dev/null | head -1)
  if [ "$inited" = 1 ]; then
    pass "$cli init: $PROVIDER $pv and $MODULE $mv through $repo"
    cli_init_checks
  else
    fail "$cli init through $repo failed (the checks of its lock file and module are left out)"
    show_log "$log"
  fi
  cli_storage_checks
}

# The checks of a successful init (variables of cli_suite).
cli_init_checks() {
  local signed nh1 nzh blk
  # The CLI checked the SHA256SUMS signature with the key Pantera's answer names.
  signed=$(grep -E "Installed $PROVIDER v$pv \(signed" "$log" | head -1 | sed 's/^[- ]*//')
  if [ -n "$signed" ]; then pass "$cli verified the signature: $signed"
  else fail "$cli did not report a signed $PROVIDER $pv"; show_log "$log"; fi

  # Lock file: the provider with its hashes; this platform's zh: hash is the
  # line of the SHA256SUMS Pantera serves.
  blk=$(lock_block "$lock" "$host/$PROVIDER")
  if printf '%s' "$blk" | grep -q "version *= *\"$pv\""; then
    pass "lock file has $host/$PROVIDER $pv"
  else fail "lock file has no $host/$PROVIDER $pv block"; fi
  nh1=$(printf '%s\n' "$blk" | grep -c '"h1:' || true)
  nzh=$(printf '%s\n' "$blk" | grep -c '"zh:' || true)
  if [ "$nh1" -gt 0 ] && [ "$nzh" -gt 0 ]; then
    pass "lock file has hashes ($nh1 h1:, $nzh zh:)"
  else fail "lock file block has no h1:/zh: hashes"; fi
  if [ -n "$zipsum" ] && printf '%s' "$blk" | grep -q "\"zh:$zipsum\""; then
    pass "lock file zh: hash of $zip equals the SHA256SUMS Pantera serves"
  else fail "zh: hash of $zip: sum '${zipsum:-none}' of the SHA256SUMS through Pantera is not in the lock file"; fi

  # Module unpacked from Pantera's archive.
  mod_json="$work/.terraform/modules/modules.json"
  if jq -e --arg v "$mv" '.Modules[]? | select(.Key == "label" and .Version == $v)' "$mod_json" >/dev/null 2>&1 \
     && ls "$work/.terraform/modules/label/"*.tf >/dev/null 2>&1; then
    pass "module $MODULE $mv unpacked with its .tf files"
  else fail "module $MODULE $mv not unpacked (modules.json or .tf files missing)"; fi
}

# What Pantera stored and answers, the second init (variables of cli_suite).
cli_storage_checks() {
  local names bad
  if [ -n "$zipsum" ]; then pass "SHA256SUMS through Pantera lists $zip"
  else fail "SHA256SUMS through Pantera: $code, no line for $zip"; fi
  if await_stored "$repo" "providers/$PROVIDER/$pv" "$zip"; then pass "storage holds $zip"; else fail "storage of $repo has no providers/$PROVIDER/$pv/$zip"; fi
  names=$(tree_names "$repo" "providers/$PROVIDER/$pv")
  if printf '%s\n' "$names" | grep -qxF "terraform-provider-random_${pv}_SHA256SUMS" \
     && printf '%s\n' "$names" | grep -qxF "terraform-provider-random_${pv}_SHA256SUMS.sig"; then
    pass "storage holds the SHA256SUMS and its signature"
  else fail "storage of $repo lacks the SHA256SUMS or .sig of $PROVIDER $pv"; fi
  if await_stored "$repo" "modules/$MODULE" "$mv.tar.gz"; then pass "storage holds modules/$MODULE/$mv.tar.gz"; else fail "storage of $repo has no modules/$MODULE/$mv.tar.gz"; fi
  expect_status "HEAD of the stored zip" 200 HEAD "$base/providers/$PROVIDER/$pv/$zip" -I
  expect_status "HEAD of the stored signature" 200 HEAD "$base/providers/$PROVIDER/$pv/terraform-provider-random_${pv}_SHA256SUMS.sig" -I

  # Download answer: every URL points at Pantera.
  ans="$DL/$cli-answer.json"
  code=$(get_anon "$base/v1/providers/$PROVIDER/$pv/download/$os/$arch" "$ans")
  if [ "$code" = 200 ]; then
    bad=$(jq -r --arg b "$base/providers/$PROVIDER/$pv/" \
      '[.download_url, .shasums_url, .shasums_signature_url][] | select(. == null or (startswith($b) | not))' "$ans" 2>/dev/null || echo "unreadable")
    if [ -z "$bad" ]; then pass "download answer points at $base/providers/... (zip, SHA256SUMS, signature)"
    else fail "download answer has URLs outside Pantera: $bad"; fi
    if [ "$(jq -r '.shasum' "$ans")" = "$zipsum" ]; then pass "download answer shasum equals the SHA256SUMS line"
    else fail "download answer shasum $(jq -r '.shasum' "$ans") differs from $zipsum"; fi
    url=$(jq -r '.download_url' "$ans")
    code=$(get_anon "$url" "$DL/$cli-$zip")
    if [ "$code" = 200 ] && [ "$(sha_of "$DL/$cli-$zip")" = "$zipsum" ]; then pass "zip at download_url: 200, sha256 matches"
    else fail "zip at download_url: $code, sha256 $(sha_of "$DL/$cli-$zip" 2>/dev/null)"; fi
  else fail "download answer of $PROVIDER $pv: $code"; fi

  # Module download answer: Terraform's registry answers 204 + X-Terraform-Get,
  # OpenTofu's 200 + {"location"}; Pantera answers the same way, pointing at
  # its own archive.
  hdr="$DL/$cli-module.h"
  code=$(curl -s -D "$hdr" -o "$DL/$cli-module.json" -w '%{http_code}' --max-time 60 \
    "$base/v1/modules/$MODULE/$mv/download" 2>/dev/null || echo 000)
  tget=$(awk 'tolower($1)=="x-terraform-get:"{gsub(/\r/,"",$2); print $2}' "$hdr" 2>/dev/null)
  [ -n "$tget" ] || tget=$(jq -r '.location // empty' "$DL/$cli-module.json" 2>/dev/null || true)
  case "$code:$tget" in
    204:"$base/modules/$MODULE/$mv.tar.gz"*|200:"$base/modules/$MODULE/$mv.tar.gz"*)
      pass "module download answer ($code) points at Pantera's archive" ;;
    *) fail "module download answer: $code, location '${tget:-none}'" ;;
  esac
  tgz="$DL/$cli-module.tar.gz"
  code=$(get_anon "$base/modules/$MODULE/$mv.tar.gz" "$tgz")
  if [ "$code" = 200 ] && tar -tzf "$tgz" 2>/dev/null | grep -qE '^(\./)?[^/]+\.tf$'; then
    pass "module archive (200) has the module's .tf files at its root"
  else fail "module archive: $code, no .tf file at the root"; fi

  # Versions list, anonymous like the CLI.
  ver_json=$(curl -s --max-time 60 "$base/v1/providers/$PROVIDER/versions" 2>/dev/null || true)
  if version_listed "$ver_json" "$pv"; then pass "versions list without credentials lists $pv"; else fail "versions list does not list $pv"; fi
  code=$(get_anon "$base/v1/providers/hashicorp/no-such-provider-ct/versions" /dev/null)
  if [ "$code" = 404 ]; then pass "versions list of an unknown provider: 404"; else fail "versions list of an unknown provider: expected 404, got $code"; fi
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 -u "$PANTERA_CREDS" -X PUT --data-binary 'x' \
    "$base/providers/$PROVIDER/$pv/ct-upload.txt" 2>/dev/null || echo 000)
  case "$code" in 2*) fail "PUT into the read-only repository answered $code" ;; *) pass "PUT into the read-only repository refused ($code)" ;; esac

  # Second init in a fresh directory with an empty plugin cache: Pantera
  # serves the zip again.
  work2="$SCRATCH/$cli/init2"; mkdir -p "$work2"
  cp "$work/main.tf" "$work2/main.tf"
  if cli_init "$cli" "$cfg" "$work2" "$SCRATCH/$cli/cache2" "$work2/init.log"; then
    pass "second $cli init in a fresh directory"
    # The CLI logs its registry requests (not the zip download itself): the
    # download answer came from Pantera, and it names Pantera's zip (above).
    if grep -F "GET $base/v1/providers/$PROVIDER/$pv/download/$os/$arch" "$work2/cli-debug.log" >/dev/null 2>&1 \
       && grep -F "GET $base/providers/$PROVIDER/$pv/terraform-provider-random_${pv}_SHA256SUMS" "$work2/cli-debug.log" >/dev/null 2>&1; then
      pass "second init asked Pantera for the download answer and the SHA256SUMS"
    else fail "second init: no request to $base for the download answer or SHA256SUMS in the CLI debug log"; fi
    if ls "$SCRATCH/$cli/cache2/$host/$PROVIDER/$pv/$plat/"terraform-provider-random* >/dev/null 2>&1; then
      pass "second init installed the provider into the empty plugin cache"
    else fail "second init: provider not in the fresh plugin cache"; fi
    h1a=$(lock_block "$lock" "$host/$PROVIDER" | grep -o '"h1:[^"]*"' | sort | tr '\n' ' ' || true)
    h1b=$(lock_block "$work2/.terraform.lock.hcl" "$host/$PROVIDER" | grep -o '"h1:[^"]*"' | sort | tr '\n' ' ' || true)
    if [ -n "$h1a" ] && [ "$h1a" = "$h1b" ]; then pass "second init: same h1: hash as the first"
    elif [ -z "$h1a" ]; then info "first init wrote no lock file: h1: hashes not compared"
    else fail "second init: h1: hash differs ('$h1a' vs '$h1b')"; fi
  else
    fail "second $cli init failed"; show_log "$work2/init.log"
  fi
  code=$(get_anon "$base/providers/$PROVIDER/$pv/$zip" /dev/null)
  if [ "$code" = 200 ]; then pass "zip served again from the cache (200)"; else fail "zip served again: $code"; fi
}

# ---------------------------------------------------------------
# --releases
# ---------------------------------------------------------------
releases_suite() {
  local base="$PANTERA_URL/$TF_REPO" win p v lm list sums up_sums sig up_sig code file sum got listing tofu
  section "/releases/ through $TF_REPO"
  win=$(cooldown_window_secs "$TF_REPO"); win=${win:-0}
  if ! ensure_pin "$TF_REPO" "$TF_HOST"; then
    fail "no trusted key in terraform:$TF_HOST/hashicorp: /releases/ will answer 403 untrusted_key"
  fi
  # A small release older than the window (cooldown judges a release by the
  # Last-Modified of its SHA256SUMS).
  p="" v=""
  for prod in $RELEASE_PRODUCTS; do
    list=$(upstream "https://api.releases.hashicorp.com/v1/releases/$prod?limit=10" \
      | jq -r '.[]? | select(.is_prerelease == false) | .version' 2>/dev/null || true)
    for ver in $list; do
      lm=$(last_modified "https://releases.hashicorp.com/$prod/$ver/${prod}_${ver}_SHA256SUMS")
      if [ -n "$lm" ] && old_enough "$lm" "$win"; then p=$prod v=$ver; break 2; fi
    done
  done
  if [ -z "$p" ]; then fail "no release of $RELEASE_PRODUCTS older than the window found upstream"; return 0; fi
  info "release $p $v (SHA256SUMS Last-Modified $lm)"

  sums="$DL/rel-sums"; up_sums="$DL/rel-sums.up"
  code=$(get_anon "$base/releases/$p/$v/${p}_${v}_SHA256SUMS" "$sums")
  if [ "$code" = 403 ]; then
    fail "SHA256SUMS of $p $v refused (403): $(head -c 300 "$sums")"
    info "403 untrusted_key means scope terraform:$TF_HOST/hashicorp holds no trusted key:"
    info "a hashicorp/* provider download on $TF_REPO pins it (run --terraform), or an admin pre-seeds it"
    return 0
  fi
  upstream "https://releases.hashicorp.com/$p/$v/${p}_${v}_SHA256SUMS" > "$up_sums"
  if [ "$code" = 200 ] && [ -s "$up_sums" ] && cmp -s "$sums" "$up_sums"; then
    pass "SHA256SUMS through Pantera (200) equals upstream"
  else fail "SHA256SUMS through Pantera: $code, equal to upstream: $(cmp -s "$sums" "$up_sums" && echo yes || echo no)"; fi
  sig="$DL/rel-sig"; up_sig="$DL/rel-sig.up"
  code=$(get_anon "$base/releases/$p/$v/${p}_${v}_SHA256SUMS.sig" "$sig")
  upstream "https://releases.hashicorp.com/$p/$v/${p}_${v}_SHA256SUMS.sig" > "$up_sig"
  if [ "$code" = 200 ] && [ -s "$up_sig" ] && cmp -s "$sig" "$up_sig"; then
    pass "SHA256SUMS.sig through Pantera (200) equals upstream"
  else fail "SHA256SUMS.sig through Pantera: $code"; fi

  file=$(awk -v s="_$(printf '%s' "$OS_ARCH" | tr '/' '_').zip" 'substr($2, length($2)-length(s)+1)==s {print $2; exit}' "$sums")
  [ -n "$file" ] || file=$(awk 'NR==1{print $2}' "$sums")
  sum=$(awk -v f="$file" '$2==f {print $1}' "$sums")
  code=$(get_anon "$base/releases/$p/$v/$file" "$DL/$file")
  got=$(sha_of "$DL/$file" 2>/dev/null || true)
  if [ "$code" = 200 ] && [ -n "$sum" ] && [ "$got" = "$sum" ]; then
    pass "$file (200) has the sha256 its SHA256SUMS lists"
  else fail "$file: $code, sha256 ${got:-none}, listed ${sum:-none}"; fi
  code=$(get_anon "$base/releases/$p/$v/$file" "$DL/$file.2")
  if [ "$code" = 200 ] && [ "$(sha_of "$DL/$file.2")" = "$sum" ]; then pass "$file again (200, from the cache)"
  else fail "$file again: $code"; fi
  code=$(curl -s -o /dev/null -w '%{http_code}' -I --max-time 60 "$base/releases/$p/$v/$file" 2>/dev/null || echo 000)
  if [ "$code" = 200 ]; then pass "HEAD of $file (200)"; else fail "HEAD of $file: $code"; fi
  code=$(get_anon "$base/releases/$p/$v/${p}_${v}_plan9_amd64.zip" /dev/null)
  if [ "$code" = 404 ]; then pass "a file the SHA256SUMS does not list: 404"; else fail "a file the SHA256SUMS does not list: expected 404, got $code"; fi
  code=$(get_anon "$base/releases/$p/$v/$file.sha256" /dev/null)
  if [ "$code" = 404 ]; then pass "the cache's $file.sha256 is not served (404)"; else fail "$file.sha256: expected 404, got $code"; fi
  listing=$(curl -s --max-time 60 "$base/releases/$p/$v/" 2>/dev/null || true)
  if printf '%s' "$listing" | grep -qF "$file" && ! printf '%s' "$listing" | grep -qF "$file.sha256"; then
    pass "listing of releases/$p/$v/ shows $file and no .sha256"
  else fail "listing of releases/$p/$v/ does not show $file, or shows its .sha256"; fi
  if await_stored "$TF_REPO" "releases/$p/$v" "$file"; then pass "storage holds releases/$p/$v/$file"; else fail "storage has no releases/$p/$v/$file"; fi

  # An OpenTofu repository checks releases against the same scope.
  tofu="$PANTERA_URL/$TOFU_REPO"
  code=$(get_anon "$tofu/releases/$p/$v/$file" "$DL/$file.tofu")
  if [ "$code" = 200 ] && [ "$(sha_of "$DL/$file.tofu")" = "$sum" ]; then
    pass "$TOFU_REPO serves $file too (200, checked against terraform:$TF_HOST/hashicorp)"
  else fail "$TOFU_REPO/releases/$p/$v/$file: $code"; fi
}

# ---------------------------------------------------------------
# --keyring
# ---------------------------------------------------------------
keyring_suite() {
  local repo host scope keys trusted pv up_ids by pend own
  section "PGP keyring"
  for pair in "$TF_REPO $TF_HOST" "$TOFU_REPO $TOFU_HOST"; do
    repo=${pair% *} host=${pair#* }
    scope="terraform:$host/hashicorp"
    ensure_pin "$repo" "$host" || true
    keys=$(api GET "/api/v1/admin/pgp-keys?scope=$scope")
    trusted=$(printf '%s' "$keys" | jq -r '.keys[]? | select(.state == "trusted") | .key_id_hex' 2>/dev/null || true)
    if [ -z "$trusted" ]; then fail "$scope: no trusted key"; continue; fi
    pass "$scope: trusted key $(printf '%s' "$trusted" | tr '\n' ' ')"
    by=$(printf '%s' "$keys" | jq -r '[.keys[]? | select(.state == "trusted") | .uploaded_by] | unique | join(",")')
    if printf '%s' "$by" | grep -qw 'first-use'; then
      pass "$scope: pinned on first use (uploaded_by first-use)"
    else
      info "$scope: key added by $by (pre-seeded by an admin), not pinned on first use"
      pass "$scope: trusted key present (pre-seeded)"
    fi
    printf '%s' "$keys" | jq -r '.keys[]? | select(.state == "trusted") | "requested_for: \(.requested_for // "-")"' | while IFS= read -r l; do info "$l"; done
    pend=$(printf '%s' "$keys" | jq -r '[.keys[]? | select(.state == "pending") | .key_id_hex] | join(" ")')
    [ -z "$pend" ] || info "$scope: pending keys waiting for approval: $pend"
    pv=$(provider_version "$repo" "$host")
    if [ -z "$pv" ]; then fail "no $PROVIDER version to compare keys with"; continue; fi
    up_ids=$(upstream_answer "$host" "$PROVIDER" "$pv" "$OS_ARCH" \
      | jq -r '.signing_keys.gpg_public_keys[]?.key_id' 2>/dev/null | tr 'a-f' 'A-F')
    if [ -n "$up_ids" ] && printf '%s\n' "$trusted" | grep -qxF -f <(printf '%s\n' "$up_ids"); then
      pass "$scope: the trusted key is the one $host advertises ($(printf '%s' "$up_ids" | tr '\n' ' '))"
    else fail "$scope: trusted '$(printf '%s' "$trusted" | tr '\n' ' ')' is not what $host advertises ('$(printf '%s' "$up_ids" | tr '\n' ' ')')"; fi
    own=$(curl -s --max-time 60 "$PANTERA_URL/$repo/v1/providers/$PROVIDER/$pv/download/$OS_ARCH" \
      | jq -r '.signing_keys.gpg_public_keys[]?.key_id' 2>/dev/null | tr 'a-f' 'A-F')
    if [ -n "$own" ] && printf '%s\n' "$own" | grep -qxF -f <(printf '%s\n' "$trusted"); then
      pass "$repo download answer names the trusted key ($(printf '%s' "$own" | tr '\n' ' '))"
    else fail "$repo download answer names '$(printf '%s' "$own" | tr '\n' ' ')', trusted is '$(printf '%s' "$trusted" | tr '\n' ' ')'"; fi
  done
}

# ---------------------------------------------------------------
# --cooldown
# ---------------------------------------------------------------
# cooldown_repo <repo> <registry host> <cli>
cooldown_repo() {
  local repo=$1 host=$2 cli=$3 base="$PANTERA_URL/$1" win pkg table first fresh fdate fplat seen="" undated
  local old odate oplat list code blocked cfg work size up_zip ntype
  section "cooldown: $repo ($host)"
  cooldown_start "$repo" || return 0
  win=$COOLDOWN_WINDOW
  info "release dates read the way Pantera reads them (terraform-adapter RegistryClient):"
  info "v1 versions list 'discovered' when every version has it, else the v2 API 'published-at'"

  pkg="" fresh=""
  for cand in $COOL_CANDIDATES; do
    table=$(reg_table "$host" provider "$cand" "$win" "$OS_ARCH" || true)
    [ -n "$table" ] || { seen="$seen $cand (no answer)"; continue; }
    first=$(printf '%s\n' "$table" | awk -F'\t' '$2!="-"{print $1" "$2; exit}')
    seen="$seen $cand (newest ${first%% *}, $(age_of "${first#* }") old);"
    fresh=$(printf '%s\n' "$table" | awk -F'\t' '$4=="fresh"{print $1"\t"$2"\t"$6; exit}')
    [ -n "$fresh" ] || continue
    if pick_old "$host" "$cand" "$win" "$OS_ARCH" "$table"; then pkg=$cand; break; fi
    seen="$seen $cand has no old stable version;"
  done
  if [ -z "$pkg" ]; then
    skip "no provider version inside the window on $host right now:$seen"
    return 0
  fi
  fdate=$(printf '%s' "$fresh" | cut -f2) fplat=$(printf '%s' "$fresh" | cut -f3)
  fresh=$(printf '%s' "$fresh" | cut -f1)
  old=$PICK_VER odate=$PICK_DATE oplat=$PICK_PLAT
  info "fresh: $pkg $fresh, released $fdate ($(age_of "$fdate") ago; date from the $(date_source "$host" provider "$pkg"))"
  info "old:   $pkg $old, released $odate ($(age_of "$odate") ago; SHA256SUMS Last-Modified ${PICK_SUMS_DATE:-none})"
  if fresh_in_window "$fdate" "$win"; then pass "$pkg $fresh is inside the window ($(human_age "$win"))"
  else fail "$pkg $fresh ($fdate) is not inside the window"; return 0; fi
  # A version the registry gives no date is allowed and listed (documented).
  undated=$(printf '%s\n' "$table" | awk -F'\t' '$4=="undated"{print $1; exit}')

  # (a) the versions list does not offer it; the old version stays.
  list=$(curl -s --max-time 60 "$base/v1/providers/$pkg/versions" 2>/dev/null || true)
  if [ -z "$(printf '%s' "$list" | jq -r '.versions[0].version // empty' 2>/dev/null)" ]; then
    fail "versions list of $pkg through $repo is empty or unreadable"
  else
    if version_listed "$list" "$fresh"; then fail "versions list of $pkg offers the fresh $fresh"
    else pass "versions list of $pkg does not offer $fresh"; fi
    if version_listed "$list" "$old"; then pass "versions list of $pkg offers the old $old"
    else fail "versions list of $pkg does not offer the old $old"; fi
    if [ -z "$undated" ]; then
      info "$host gives every version of $pkg a date: no undated version to check"
    elif version_listed "$list" "$undated"; then pass "versions list offers $undated, which has no release date (allowed)"
    else fail "versions list hides $undated, which has no release date (documented: allowed)"; fi
  fi
  # (b) asked for directly: refused before anything is downloaded.
  expect_cooldown_block "download answer of $pkg $fresh ($fplat)" \
    "$base/v1/providers/$pkg/$fresh/download/$fplat"
  ntype=${pkg#*/}
  expect_cooldown_block "package file of $pkg $fresh" \
    "$base/providers/$pkg/$fresh/terraform-provider-${ntype}_${fresh}_$(printf '%s' "$fplat" | tr '/' '_').zip" \
    --max-filesize 1048576
  blocked=$(api GET "/api/v1/cooldown/blocked?repo=$repo&search=$(printf '%s' "$pkg" | sed 's|/|%2F|g')&size=100")
  if printf '%s' "$blocked" | jq -e --arg p "$pkg" --arg v "$fresh" \
      '[.items[]? | select((.package_name | ascii_downcase) == ($p | ascii_downcase) and .version == $v)] | length > 0' >/dev/null 2>&1; then
    pass "cooldown block of $pkg $fresh is listed by the admin API"
  else fail "admin API /cooldown/blocked does not list $pkg $fresh on $repo"; fi
  # (c) the old version is answered.
  code=$(get_anon "$base/v1/providers/$pkg/$old/download/$oplat" "$DL/cool-old.json")
  if [ "$code" = 200 ]; then pass "download answer of $pkg $old (200)"
  else fail "download answer of $pkg $old: $code $(head -c 200 "$DL/cool-old.json")"; fi

  # (d) the CLI.
  if ! command -v "$cli" >/dev/null 2>&1; then skip "$cli not installed: CLI part of the cooldown check"; return 0; fi
  cfg="$SCRATCH/cool-$cli/cli.tfrc"
  write_cli_config "$cfg" "$host" "$base"
  work="$SCRATCH/cool-$cli/fresh"; mkdir -p "$work"
  cat > "$work/main.tf" <<HCL
terraform {
  required_providers {
    $ntype = {
      source  = "$pkg"
      version = "= $fresh"
    }
  }
}
HCL
  if cli_init "$cli" "$cfg" "$work" "$SCRATCH/cool-$cli/cache-fresh" "$work/init.log"; then
    fail "$cli init installed the fresh $pkg $fresh"
  elif grep -q 'no available releases match' "$work/init.log"; then
    pass "$cli init of $pkg = $fresh fails: no available releases match (the list hides it)"
  elif grep -qiE '403|authentication credentials|cooldown' "$work/init.log"; then
    pass "$cli init of $pkg = $fresh fails: the download is refused"
  else
    fail "$cli init of $pkg = $fresh failed for another reason"; show_log "$work/init.log"
  fi
  if [ -e "$SCRATCH/cool-$cli/cache-fresh/$host/$pkg/$fresh" ]; then
    fail "the fresh $pkg $fresh is in the plugin cache"
  fi

  up_zip=$(upstream_answer "$host" "$pkg" "$old" "$oplat" | jq -r '.download_url // empty' 2>/dev/null || true)
  size=""
  [ -z "$up_zip" ] || size=$(content_length "$up_zip")
  if [ -n "$size" ] && [ "$size" -gt $((CLI_MAX_MB * 1024 * 1024)) ]; then
    skip "$cli init of the old $pkg $old: zip is $((size / 1024 / 1024)) MB (over CLI_MAX_MB=$CLI_MAX_MB); its download answer was checked above"
    return 0
  fi
  work="$SCRATCH/cool-$cli/old"; mkdir -p "$work"
  sed "s/= $fresh\"/= $old\"/" "$SCRATCH/cool-$cli/fresh/main.tf" > "$work/main.tf"
  if cli_init "$cli" "$cfg" "$work" "$SCRATCH/cool-$cli/cache-old" "$work/init.log" \
     && lock_block "$work/.terraform.lock.hcl" "$host/$pkg" | grep -q "version *= *\"$old\""; then
    pass "$cli init of the old $pkg $old (${size:+$((size / 1024 / 1024)) MB zip, }lock file has it)"
  else
    fail "$cli init of the old $pkg $old"; show_log "$work/init.log"
  fi
}

# module_listed <module versions JSON> <version>: exact match.
module_listed() {
  printf '%s' "$1" | jq -e --arg v "$2" '[.modules[]?.versions[]?.version] | index($v) != null' >/dev/null 2>&1
}

# cooldown_modules <repo> <registry host> <cli>: the same for a module
# (ModuleCooldown: the registry date of the versions list, no other date).
cooldown_modules() {
  local repo=$1 host=$2 cli=$3 base="$PANTERA_URL/$1" win mod table first fresh fdate old odate seen=""
  local list hdr code loc cfg work
  section "cooldown: modules on $repo ($host)"
  cooldown_start "$repo" || return 0
  win=$COOLDOWN_WINDOW
  mod="" fresh="" old=""
  for cand in $COOL_MODULES; do
    table=$(reg_table "$host" module "$cand" "$win" || true)
    [ -n "$table" ] || { seen="$seen $cand (no answer);"; continue; }
    first=$(printf '%s\n' "$table" | awk -F'\t' '$2!="-"{print $1" "$2; exit}')
    seen="$seen $cand (newest ${first%% *}, $(age_of "${first#* }") old);"
    fresh=$(printf '%s\n' "$table" | awk -F'\t' '$4=="fresh"{print $1"\t"$2; exit}')
    old=$(printf '%s\n' "$table" | awk -F'\t' '$4=="old" && $5==1 {print $1"\t"$2; exit}')
    if [ -n "$fresh" ] && [ -n "$old" ]; then mod=$cand; break; fi
  done
  if [ -z "$mod" ]; then
    skip "no module version inside the window on $host right now:$seen"
    return 0
  fi
  fdate=$(printf '%s' "$fresh" | cut -f2) fresh=$(printf '%s' "$fresh" | cut -f1)
  odate=$(printf '%s' "$old" | cut -f2) old=$(printf '%s' "$old" | cut -f1)
  info "fresh: $mod $fresh, released $fdate ($(age_of "$fdate") ago; date from the $(date_source "$host" module "$mod"))"
  info "old:   $mod $old, released $odate ($(age_of "$odate") ago)"

  # (a) the versions list.
  list=$(curl -s --max-time 60 "$base/v1/modules/$mod/versions" 2>/dev/null || true)
  if module_listed "$list" "$fresh"; then fail "module versions list of $mod offers the fresh $fresh"
  else pass "module versions list of $mod does not offer $fresh"; fi
  if module_listed "$list" "$old"; then pass "module versions list of $mod offers the old $old"
  else fail "module versions list of $mod does not offer the old $old"; fi
  # (b) asked for directly.
  expect_cooldown_block "module download answer of $mod $fresh" "$base/v1/modules/$mod/$fresh/download"
  expect_cooldown_block "module archive of $mod $fresh" "$base/modules/$mod/$fresh.tar.gz" --max-filesize 1048576
  if api GET "/api/v1/cooldown/blocked?repo=$repo&search=$(printf '%s' "$mod" | sed 's|/|%2F|g')&size=100" \
      | jq -e --arg p "$mod" --arg v "$fresh" \
        '[.items[]? | select((.package_name | ascii_downcase) == ($p | ascii_downcase) and .version == $v)] | length > 0' >/dev/null 2>&1; then
    pass "cooldown block of $mod $fresh is listed by the admin API"
  else fail "admin API /cooldown/blocked does not list $mod $fresh on $repo"; fi
  # (c) the old version is answered and its archive served.
  hdr="$DL/cool-mod.h"
  code=$(curl -s -D "$hdr" -o "$DL/cool-mod.json" -w '%{http_code}' --max-time 60 "$base/v1/modules/$mod/$old/download" 2>/dev/null || echo 000)
  loc=$(awk 'tolower($1)=="x-terraform-get:"{gsub(/\r/,"",$2); print $2}' "$hdr" 2>/dev/null)
  [ -n "$loc" ] || loc=$(jq -r '.location // empty' "$DL/cool-mod.json" 2>/dev/null || true)
  case "$code:$loc" in
    204:"$base/modules/"*|200:"$base/modules/"*) pass "module download answer of $mod $old ($code) points at Pantera" ;;
    *) fail "module download answer of $mod $old: $code, location '${loc:-none}'" ;;
  esac
  code=$(get_anon "$base/modules/$(printf '%s' "$mod" | tr 'A-Z' 'a-z')/$old.tar.gz" "$DL/cool-mod.tgz")
  if [ "$code" = 200 ] && tar -tzf "$DL/cool-mod.tgz" 2>/dev/null | grep -qE '^(\./)?[^/]+\.tf$'; then
    pass "module archive of $mod $old (200) has .tf files at its root"
  else fail "module archive of $mod $old: $code"; fi

  # (d) the CLI: `get` installs modules only.
  if ! command -v "$cli" >/dev/null 2>&1; then skip "$cli not installed: CLI part of the module cooldown check"; return 0; fi
  cfg="$SCRATCH/coolmod-$cli/cli.tfrc"
  write_cli_config "$cfg" "$host" "$base"
  for kind in fresh old; do
    work="$SCRATCH/coolmod-$cli/$kind"; mkdir -p "$work"
    if [ "$kind" = fresh ]; then v=$fresh; else v=$old; fi
    printf 'module "m" {\n  source  = "%s"\n  version = "= %s"\n}\n' "$mod" "$v" > "$work/main.tf"
    ( cd "$work" && HOME="$SCRATCH/home" TF_CLI_CONFIG_FILE="$cfg" TF_DATA_DIR="$work/.terraform" \
        run_limited 600 "$cli" get -no-color ) > "$work/get.log" 2>&1 && code=0 || code=$?
    if [ "$kind" = fresh ]; then
      if [ "$code" != 0 ] && grep -qiE 'no available (version|releases)' "$work/get.log"; then
        pass "$cli get of $mod = $fresh fails: no available version (the list hides it)"
      elif [ "$code" != 0 ]; then
        fail "$cli get of $mod = $fresh failed for another reason"; show_log "$work/get.log"
      else
        fail "$cli get installed the fresh $mod $fresh"
      fi
    elif grep -qE '^- m in .*\.terraform/modules/m$' "$work/get.log" && ls "$work/.terraform/modules/m/"*.tf >/dev/null 2>&1; then
      pass "$cli get of the old $mod $old downloaded it through $repo"
      # Nested modules or a module's required_version may still fail: the
      # module's own matter, shown for information.
      [ "$code" = 0 ] || info "$cli get then failed: $(grep -m1 '^Error:' "$work/get.log" || echo "exit $code")"
    else
      fail "$cli get of the old $mod $old"; show_log "$work/get.log"
    fi
  done
}

# cooldown_releases: a HashiCorp release inside the window is refused.
cooldown_releases() {
  local base="$PANTERA_URL/$TF_REPO" win p v lm seen="" file rows
  section "cooldown: /releases/ of $TF_REPO"
  cooldown_start "$TF_REPO" || return 0
  win=$COOLDOWN_WINDOW
  info "release date: Last-Modified of the release's SHA256SUMS on releases.hashicorp.com (ReleaseCooldown)"
  if ! ensure_pin "$TF_REPO" "$TF_HOST"; then
    fail "no trusted key in terraform:$TF_HOST/hashicorp: a release is refused as untrusted_key before cooldown"
    return 0
  fi
  p="" v="" file=""
  for prod in $COOL_PRODUCTS; do
    rows=$(upstream "https://api.releases.hashicorp.com/v1/releases/$prod?limit=5" \
      | jq -r '.[]? | "\(.version)\t\([.builds[]? | .url | split("/") | last] | join(" "))"' 2>/dev/null || true)
    [ -n "$rows" ] || { seen="$seen $prod (no answer);"; continue; }
    local first=""
    while IFS=$'\t' read -r ver files; do
      lm=$(last_modified "https://releases.hashicorp.com/$prod/$ver/${prod}_${ver}_SHA256SUMS")
      [ -n "$first" ] || first="$ver, $(age_of "$lm") old"
      if [ -n "$lm" ] && fresh_in_window "$lm" "$win"; then
        p=$prod v=$ver
        file=$(printf '%s\n' $files | grep -E "_$(printf '%s' "$OS_ARCH" | tr '/' '_')\.zip$" | head -1 || true)
        [ -n "$file" ] || file=$(printf '%s\n' $files | grep -E '\.zip$' | head -1 || true)
        break 2
      fi
    done <<EOF
$rows
EOF
    seen="$seen $prod (newest $first);"
  done
  if [ -z "$p" ] || [ -z "$file" ]; then
    skip "no HashiCorp release inside the window right now:$seen"
    return 0
  fi
  info "fresh release: $p $v (SHA256SUMS Last-Modified $lm, $(age_of "$lm") ago)"
  expect_cooldown_block "release file $p/$v/$file" "$base/releases/$p/$v/$file" --max-filesize 1048576
  if api GET "/api/v1/cooldown/blocked?repo=$TF_REPO&search=$p&size=100" | jq -e --arg p "$p" --arg v "$v" \
      '[.items[]? | select(.package_name == $p and .version == $v)] | length > 0' >/dev/null 2>&1; then
    pass "cooldown block of release $p $v is listed by the admin API"
  else fail "admin API /cooldown/blocked does not list release $p $v"; fi
  info "an old release passing cooldown is the --releases download"
}

# ---------------------------------------------------------------
if [ "$DO_TF" = 1 ]; then cli_suite terraform "$TF_REPO" "$TF_HOST"; fi
if [ "$DO_TOFU" = 1 ]; then cli_suite tofu "$TOFU_REPO" "$TOFU_HOST"; fi
if [ "$DO_REL" = 1 ]; then releases_suite; fi
if [ "$DO_KEYS" = 1 ]; then keyring_suite; fi
if [ "$DO_COOL" = 1 ]; then
  cooldown_repo "$TF_REPO" "$TF_HOST" terraform
  cooldown_modules "$TF_REPO" "$TF_HOST" terraform
  cooldown_repo "$TOFU_REPO" "$TOFU_HOST" tofu
  cooldown_modules "$TOFU_REPO" "$TOFU_HOST" tofu
  cooldown_releases
fi

summary "$NAME"
