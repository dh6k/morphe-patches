#!/usr/bin/env bash
set -euo pipefail

# Patches a Brave APK with the built .mpp bundle using the pinned Morphe CLI
# and fails if patching errors, skips, or omits "Brave Origin".
#
# Usage: verify_apk_smoke.sh <cli_jar> <mpp_file> <input_apk> <work_dir> [patch_name]

cli_jar=${1:?Usage: verify_apk_smoke.sh <cli_jar> <mpp_file> <input_apk> <work_dir> [patch_name]}
mpp_file=${2:?Missing mpp_file}
input_apk=${3:?Missing input_apk}
work_dir=${4:?Missing work_dir}
required_patch=${5:-Brave Origin}

mkdir -p "$work_dir"
out_apk="${work_dir}/patched.apk"
result_json="${work_dir}/result.json"
scratch_dir="${work_dir}/scratch"
log_file="${work_dir}/patch.log"

rm -rf "$out_apk" "$result_json" "$scratch_dir" "$log_file"

set +e
java --enable-native-access=ALL-UNNAMED -jar "$cli_jar" patch \
  -p "$mpp_file" \
  -e "$required_patch" \
  --exclusive \
  --unsigned \
  -o "$out_apk" \
  -r "$result_json" \
  -t "$scratch_dir" \
  "$input_apk" 2>&1 | tee "$log_file"
cli_rc=${PIPESTATUS[0]}
set -e

if [ "$cli_rc" -ne 0 ]; then
  echo "::error::Morphe CLI patch command failed with exit code ${cli_rc}" >&2
  exit 1
fi

if [ ! -s "$out_apk" ]; then
  echo "::error::Patched APK is missing or empty: ${out_apk}" >&2
  exit 1
fi

if [ ! -s "$result_json" ]; then
  echo "::error::Morphe CLI result report is missing or empty: ${result_json}" >&2
  exit 1
fi

success=$(jq -r '.success // false' "$result_json")
failed_count=$(jq -r '(.failedPatches // []) | length' "$result_json")
applied_match=$(jq -r --arg patch "$required_patch" '(.appliedPatches // []) | index($patch) != null' "$result_json")

if [ "$success" != "true" ]; then
  reason=$(jq -r '.failureReason // "unknown"' "$result_json")
  detail=$(jq -r '.failureDetail // ""' "$result_json")
  echo "::error::Patching reported success=${success} (reason=${reason}): ${detail}" >&2
  cat "$result_json" >&2
  exit 1
fi

if [ "$failed_count" -ne 0 ]; then
  echo "::error::Patching reported ${failed_count} failed patch(es)" >&2
  cat "$result_json" >&2
  exit 1
fi

if [ "$applied_match" != "true" ]; then
  echo "::error::Required patch '${required_patch}' was not applied cleanly (appliedPatches=$(jq -c '.appliedPatches // []' "$result_json"))" >&2
  cat "$result_json" >&2
  exit 1
fi

pkg_name=$(jq -r '.packageName // "unknown"' "$result_json")
pkg_ver=$(jq -r '.packageVersion // "unknown"' "$result_json")
echo "[+] Smoke check passed: '${required_patch}' applied cleanly to ${pkg_name} ${pkg_ver}"
