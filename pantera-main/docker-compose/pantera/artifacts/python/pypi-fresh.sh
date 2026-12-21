# shellcheck shell=bash
# =================================================================
# Finds a PyPI version that is inside the cooldown window RIGHT NOW, and an
# old one of the same project. Sourced by python/test.sh and
# python-uv/test.sh after lib/common.sh.
#
# Date source: Pantera judges a PyPI version by the EARLIEST upload time of
# its files (PypiMetadataParser.extractReleaseDates reads the PEP 700
# `upload-time` of the simple index; PypiJsonHandler.extractReleaseDates the
# `upload_time_iso_8601` of the JSON API). This script asks the upstream JSON
# API (https://pypi.org/pypi/<project>/json) and takes the same earliest
# `upload_time_iso_8601` of each version.
#
#   pypi_find_fresh <window secs>
#     true: sets FRESH_PKG FRESH_VER FRESH_ISO FRESH_FILES (lines
#           "<filename>|<path below files.pythonhosted.org>") and
#           OLD_VER OLD_ISO OLD_FILE (name of the newest wheel of the newest
#           version older than the window).
#     false (one SKIP): no candidate has a fresh version.
# =================================================================

# Projects that publish nearly every day. All checked in order.
PYPI_COOLDOWN_CANDIDATES="${PYPI_COOLDOWN_CANDIDATES:-boto3 botocore awscli mypy-boto3-s3 types-awscrt}"
# A fresh version must be at least this old, so the proxy's cached project
# page (kept 10 minutes) already knows it and its absence is the cooldown
# filter's doing, not a stale page.
PYPI_FRESH_MIN_AGE_SECS="${PYPI_FRESH_MIN_AGE_SECS:-1200}"

pypi_find_fresh() {
  local window=$1 pkg json out newest="" notes=""
  FRESH_PKG="" FRESH_VER="" FRESH_ISO="" FRESH_FILES="" OLD_VER="" OLD_ISO="" OLD_FILE=""
  for pkg in $PYPI_COOLDOWN_CANDIDATES; do
    json="$SCRATCH/upstream-$pkg.json"
    upstream "https://pypi.org/pypi/$pkg/json" --compressed > "$json"
    if [ ! -s "$json" ]; then notes="$notes $pkg(no answer)"; continue; fi
    out=$(python3 -I - "$json" "$(now_epoch)" "$window" "$COOLDOWN_MARGIN_SECS" "$PYPI_FRESH_MIN_AGE_SECS" <<'PY'
import datetime, json, sys
path, now, window, margin, minage = sys.argv[1], *map(int, sys.argv[2:6])
d = json.load(open(path))
def ts(s):
    return int(datetime.datetime.fromisoformat(s.replace("Z", "+00:00")).timestamp())
vers = []
for v, files in d["releases"].items():
    files = [f for f in files if not f.get("yanked")]
    if not files:
        continue
    first = min(files, key=lambda f: f["upload_time_iso_8601"])
    vers.append((ts(first["upload_time_iso_8601"]), v, first["upload_time_iso_8601"], files))
vers.sort(reverse=True)
fresh = [x for x in vers if minage <= now - x[0] < window - margin]
old = [x for x in vers if now - x[0] > window + margin]
newest = vers[0] if vers else None
if newest:
    print("NEWEST\t%s\t%s\t%d" % (newest[1], newest[2], now - newest[0]))
if fresh and old:
    t, v, iso, files = fresh[0]
    print("FRESH\t%s\t%s" % (v, iso))
    for f in files:
        print("FILE\t%s\t%s" % (f["filename"], f["url"].split("/packages/", 1)[1]))
    t, v, iso, files = old[0]
    wheels = [f["filename"] for f in files if f["filename"].endswith(".whl")]
    print("OLD\t%s\t%s\t%s" % (v, iso, (wheels or [files[0]["filename"]])[0]))
PY
    ) || out=""
    if printf '%s\n' "$out" | grep -q '^FRESH'; then
      FRESH_PKG=$pkg
      FRESH_VER=$(printf '%s\n' "$out" | awk -F'\t' '$1=="FRESH"{print $2}')
      FRESH_ISO=$(printf '%s\n' "$out" | awk -F'\t' '$1=="FRESH"{print $3}')
      FRESH_FILES=$(printf '%s\n' "$out" | awk -F'\t' '$1=="FILE"{print $2 "|" $3}')
      OLD_VER=$(printf '%s\n' "$out" | awk -F'\t' '$1=="OLD"{print $2}')
      OLD_ISO=$(printf '%s\n' "$out" | awk -F'\t' '$1=="OLD"{print $3}')
      OLD_FILE=$(printf '%s\n' "$out" | awk -F'\t' '$1=="OLD"{print $4}')
      info "fresh candidate: $pkg $FRESH_VER, uploaded $FRESH_ISO ($(age_of "$FRESH_ISO") ago); old: $OLD_VER ($(age_of "$OLD_ISO") ago)"
      return 0
    fi
    newest=$(printf '%s\n' "$out" | awk -F'\t' '$1=="NEWEST"{print $2 " " $4 "s"}')
    notes="$notes $pkg(newest ${newest:-unknown})"
  done
  skip "no fresh version inside the cooldown window among:$notes"
  return 1
}
