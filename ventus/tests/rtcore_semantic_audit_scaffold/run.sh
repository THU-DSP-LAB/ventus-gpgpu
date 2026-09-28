#!/bin/sh
set -eu

repo_root=$(CDPATH= cd -- "$(dirname -- "$0")/../../.." && pwd)
output_dir=${RTCORE_AUDIT_OUTPUT_DIR:-"$repo_root/.build/rtcore-semantic-audit-scaffold"}
test_name='strict-subset resume closes omitted lane before retained traversal'
test_dir="$repo_root/test_run_dir/strictsubset_resume_closes_omitted_lane_before_retained_traversal"
mkdir -p "$output_dir"

cd "$repo_root"
env -u VENTUS_RTCORE_SEMANTIC_AUDIT \
  ./mill -i 'ventus[6.4.0].tests.testOnly' '*RtProductionCoreTest' \
  -- -z "$test_name" >"$output_dir/off.log" 2>&1
cp "$test_dir/RtProductionCore.sv" "$output_dir/RtProductionCore.off.sv"
if grep -Eq 'RT_SEMANTIC_AUDIT|RtSemanticAuditScaffold|auditChecks|auditEvent' \
    "$output_dir/off.log" "$output_dir/RtProductionCore.off.sv"; then
  echo "off elaboration retained semantic-audit scaffold" >&2
  exit 1
fi
if grep -q 'assert(' "$output_dir/RtProductionCore.off.sv"; then
  echo "off elaboration retained RTCore assertions" >&2
  exit 1
fi

VENTUS_RTCORE_SEMANTIC_AUDIT=boundary \
  ./mill -i 'ventus[6.4.0].tests.testOnly' '*RtProductionCoreTest' \
  -- -z "$test_name" >"$output_dir/boundary.log" 2>&1
cp "$test_dir/RtProductionCore.sv" "$output_dir/RtProductionCore.boundary.sv"
test "$(grep -c 'RT_SEMANTIC_AUDIT_EVENT ' "$output_dir/boundary.log")" -eq 6
test "$(grep -c 'RT_SEMANTIC_AUDIT_CERTIFICATE ' "$output_dir/boundary.log")" -eq 1
grep -q 'assert(' "$output_dir/RtProductionCore.boundary.sv"

off_result=$(sed -n 's/^.*RT_MASK_SHRINK_PROBE /RT_MASK_SHRINK_PROBE /p' \
  "$output_dir/off.log" | tail -1)
boundary_result=$(sed -n 's/^.*RT_MASK_SHRINK_PROBE /RT_MASK_SHRINK_PROBE /p' \
  "$output_dir/boundary.log" | tail -1)
test -n "$off_result"
test "$off_result" = "$boundary_result"

grep 'RT_SEMANTIC_AUDIT_' "$output_dir/boundary.log"
printf '%s\n' "$off_result"
