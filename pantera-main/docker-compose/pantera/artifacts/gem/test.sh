#!/usr/bin/env bash
# =================================================================
# RubyGems / Bundler against a hosted `gem` repository and `gem_group`.
#
# Covers: `gem build` of a generated gem (unique version per run),
# `gem push --host <main port>/gem` (the /<repo>/api/v1/gems path),
# the same push through the test_prefix path, a re-push of the same version,
# `gem install` and `gem list --remote` / `gem search` through the group,
# `bundle install` of a Gemfile that sources the group, download of the
# stored gem, delete of the test's own gem, and 401 without credentials.
# A hosted repository has no cooldown: a gem pushed seconds ago installs at once.
#
# Prerequisites: the local stack is up; ruby, gem, bundle, curl, jq. The sample
# repositories gem and gem_group are created when missing. GEM_HOME, HOME and
# the Bundler settings are temporary: ~/.gem/credentials is not touched.
#
# Usage: ./test.sh
# =================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=../lib/common.sh
. "$SCRIPT_DIR/../lib/common.sh"

need_cmd ruby gem bundle curl jq python3 || summary "gem"
api_login || { fail "cannot sign in to the management API"; summary "gem"; }
ensure_repo gem gem_group || summary "gem"

NAME="ct-gem-$$"
VER="0.1.$(date +%s)"
HOST_GEM="$PANTERA_URL/gem"
ENC_USER=$(python3 -I -c 'import sys,urllib.parse as u;print(u.quote(sys.argv[1],safe=""))' "$PANTERA_USER")
ENC_PASS=$(python3 -I -c 'import sys,urllib.parse as u;print(u.quote(sys.argv[1],safe=""))' "$PANTERA_PASS")
SCHEME="${PANTERA_URL%%://*}"; HOSTPORT="${PANTERA_URL#*://}"
AUTH_GROUP="$SCHEME://$ENC_USER:$ENC_PASS@$HOSTPORT/gem_group/"
AUTH_GEM="$SCHEME://$ENC_USER:$ENC_PASS@$HOSTPORT/gem/"
BASIC="Basic $(printf '%s' "$PANTERA_CREDS" | base64 | tr -d '\n')"

export HOME="$SCRATCH/home" GEM_HOME="$SCRATCH/gemhome" GEM_PATH="$SCRATCH/gemhome" \
  GEM_SPEC_CACHE="$SCRATCH/specs" BUNDLE_APP_CONFIG="$SCRATCH/bundle-config" BUNDLE_PATH="$SCRATCH/bundle"
mkdir -p "$HOME/.gem" "$GEM_HOME" "$GEM_SPEC_CACHE" "$BUNDLE_APP_CONFIG" "$BUNDLE_PATH"
unset GEMRC BUNDLE_GEMFILE
printf -- '---\n:backtrace: false\ninstall: --no-document\nupdate: --no-document\n' > "$HOME/.gemrc"
# gem push sends the stored key verbatim as the Authorization header.
printf -- '---\n%s: %s\n' "$HOST_GEM" "$BASIC" > "$HOME/.gem/credentials"
chmod 0600 "$HOME/.gem/credentials"

PUSHED=""
cleanup() {
  if [ -n "$PUSHED" ]; then
    curl -s -o /dev/null --max-time 30 -u "$PANTERA_CREDS" -X DELETE "$HOST_GEM/gems/$NAME-$VER.gem" || true
  fi
  cleanup_scratch
}
trap cleanup EXIT

section "build"
mkdir -p "$SCRATCH/gemsrc/lib"
cat > "$SCRATCH/gemsrc/$NAME.gemspec" <<RUBY
Gem::Specification.new do |s|
  s.name = "$NAME"
  s.version = "$VER"
  s.summary = "Pantera client test gem"
  s.description = "Built by the Pantera client test."
  s.authors = ["client test"]
  s.email = "test@example.org"
  s.files = ["lib/ct_gem.rb"]
  s.homepage = "https://example.org"
  s.license = "MIT"
end
RUBY
printf 'module CtGem; VERSION = "%s"; end\n' "$VER" > "$SCRATCH/gemsrc/lib/ct_gem.rb"
if ( cd "$SCRATCH/gemsrc" && gem build "$NAME.gemspec" >/dev/null 2>&1 ); then pass "gem build $NAME-$VER.gem"
else fail "gem build"; summary "gem"; fi
GEMFILE="$SCRATCH/gemsrc/$NAME-$VER.gem"

section "push"
if ( cd "$SCRATCH/gemsrc" && gem push "$GEMFILE" --host "$HOST_GEM" >"$SCRATCH/push.out" 2>&1 ); then
  pass "gem push --host $HOST_GEM (main-port /gem/api/v1/gems)"; PUSHED=1
else fail "gem push: $(tail -2 "$SCRATCH/push.out" | mask | tr '\n' ' ')"; fi

if ( gem push "$GEMFILE" --host "$HOST_GEM" >"$SCRATCH/push2.out" 2>&1 ); then
  imm=$(api GET /api/v1/repositories/gem | jq -r '.repo.immutable // "default"')
  if [ "$imm" = "false" ]; then pass "re-push replaces the gem: immutable is off"; else fail "re-push of the same version was accepted (immutable $imm)"; fi
else
  if grep -qi -E 'already|409|repush|conflict' "$SCRATCH/push2.out"; then pass "re-push of the same version is refused (409, immutable)"
  else fail "re-push failed for another reason: $(tail -1 "$SCRATCH/push2.out" | mask)"; fi
fi

# The same API under the global prefix: another version of the same gem.
VER2="$VER.1"
sed "s/\"$VER\"/\"$VER2\"/" "$SCRATCH/gemsrc/$NAME.gemspec" > "$SCRATCH/gemsrc/v2.gemspec"
( cd "$SCRATCH/gemsrc" && gem build v2.gemspec >/dev/null 2>&1 ) || true
code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 60 -u "$PANTERA_CREDS" \
  --data-binary @"$SCRATCH/gemsrc/$NAME-$VER2.gem" "$PANTERA_URL/$PANTERA_PREFIX/gem/api/v1/gems" || echo 000)
if [ "$code" = 200 ] || [ "$code" = 201 ]; then pass "push through /$PANTERA_PREFIX/gem/api/v1/gems ($code)"; PUSHED2=1
else fail "push through the test_prefix path: $code"; PUSHED2=""; fi

section "read at once"
code=$(fetch "$HOST_GEM/gems/$NAME-$VER.gem" "$SCRATCH/dl.gem")
if [ "$code" = 200 ] && cmp -s "$SCRATCH/dl.gem" "$GEMFILE"; then pass "stored gem downloads identical to the pushed file"
else fail "gem download: status $code or content differs"; fi

if gem install "$NAME" -v "$VER" --clear-sources --source "$AUTH_GROUP" >"$SCRATCH/install.out" 2>&1; then
  pass "gem install $NAME -v $VER through gem_group (just pushed)"
else fail "gem install through gem_group: $(tail -2 "$SCRATCH/install.out" | mask | tr '\n' ' ')"; fi
if GEM_HOME="$GEM_HOME" gem list "^$NAME\$" --local 2>/dev/null | grep -q "$VER"; then pass "installed gem is in the local gem list"
else fail "installed gem is not listed locally"; fi
if gem install "$NAME" -v "$VER" --clear-sources --source "$AUTH_GEM" --install-dir "$SCRATCH/gemhome2" >/dev/null 2>&1; then
  pass "gem install straight from the hosted gem repository"
else fail "gem install from gem"; fi

remote=$(gem list "^$NAME\$" --remote --clear-sources --source "$AUTH_GROUP" 2>&1 || true)
expect_present "gem list --remote through the group shows the version" "$remote" "$VER"
found=$(gem search "^$NAME\$" --remote --clear-sources --source "$AUTH_GROUP" 2>&1 || true)
expect_present "gem search through the group finds the gem" "$found" "$NAME"

section "bundler"
mkdir -p "$SCRATCH/app"
cat > "$SCRATCH/app/Gemfile" <<RUBY
source "$AUTH_GROUP" do
  gem "$NAME", "$VER"
end
RUBY
if ( cd "$SCRATCH/app" && BUNDLE_GEMFILE="$SCRATCH/app/Gemfile" bundle install >"$SCRATCH/bundle.out" 2>&1 ); then
  pass "bundle install of a Gemfile sourcing gem_group"
  if grep -q "$NAME ($VER)" "$SCRATCH/app/Gemfile.lock" 2>/dev/null; then pass "Gemfile.lock pins $NAME $VER"; else fail "Gemfile.lock lacks $NAME $VER"; fi
else fail "bundle install: $(tail -3 "$SCRATCH/bundle.out" | mask | tr '\n' ' ')"; fi

section "delete and authentication"
if [ -n "${PUSHED2:-}" ]; then
  code=$(http_status DELETE "$HOST_GEM/gems/$NAME-$VER2.gem")
  if [ "$code" = 204 ] || [ "$code" = 200 ]; then pass "DELETE of the second pushed gem ($code)"; else fail "DELETE of $NAME-$VER2.gem: $code"; fi
fi
code=$(http_status DELETE "$HOST_GEM/gems/$NAME-$VER.gem")
if [ "$code" = 204 ] || [ "$code" = 200 ]; then pass "DELETE of the test's own gem ($code)"; PUSHED=""; else fail "DELETE of $NAME-$VER.gem: $code"; fi
expect_status "deleted gem answers 404" 404 GET "$HOST_GEM/gems/$NAME-$VER.gem"
c=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 "$HOST_GEM/gems/$NAME-$VER.gem" || echo 000)
if [ "$c" = 401 ]; then pass "download without credentials is refused (401)"; else fail "download without credentials: $c"; fi
c=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 --data-binary @"$GEMFILE" "$HOST_GEM/api/v1/gems" || echo 000)
if [ "$c" = 401 ]; then pass "push without credentials is refused (401)"; else fail "push without credentials: $c"; fi
# An empty key for the host: gem sends the push without credentials. With no
# key at all it would ask for an e-mail and password instead of pushing.
printf -- '---\n%s: ""\n' "$HOST_GEM" > "$HOME/.gem/credentials"
chmod 0600 "$HOME/.gem/credentials"
if gem push "$GEMFILE" --host "$HOST_GEM" >"$SCRATCH/anon.out" 2>&1; then fail "gem push without credentials succeeded"
elif grep -q "Enter your" "$SCRATCH/anon.out" || ! grep -q "Pushing gem to" "$SCRATCH/anon.out"; then
  fail "gem push without credentials did not reach Pantera: $(tail -3 "$SCRATCH/anon.out" | mask | tr '\n' ' ')"
else pass "gem push without credentials is refused"; fi

summary "gem"
