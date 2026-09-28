#!/bin/sh
set -eu

repo_root=$(CDPATH= cd -- "$(dirname -- "$0")/../../.." && pwd)
output_dir=${RTCORE_AUDIT_OUTPUT_DIR:-"$repo_root/.build/rtcore-semantic-audit-scaffold"}
test_name='strict-subset resume closes omitted lane before retained traversal'
instance_test_name='two transformed instances reload the world ray between BLAS traversals'
reuse_test_name='all four-lane masks and completion orders preserve atomic aggregation and release'
publication_test_name='a boundary wide entry transfers to the queue before its three sector ACKs'
test_dir="$repo_root/test_run_dir/strictsubset_resume_closes_omitted_lane_before_retained_traversal"
mkdir -p "$output_dir"

cd "$repo_root"
env -u VENTUS_RTCORE_SEMANTIC_AUDIT \
  ./mill -i 'ventus[6.4.0].tests.testOnly' '*RtProductionCoreTest' \
  -- -z "$test_name" >"$output_dir/off.log" 2>&1
cp "$test_dir/RtProductionCore.sv" "$output_dir/RtProductionCore.off.sv"
if grep -Eq 'RT_SEMANTIC_AUDIT|RT_FOUNDATION_CLOSURE|RtSemanticAuditScaffold|auditChecks|auditEvent' \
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
test "$(grep -c 'RT_FOUNDATION_CLOSURE ' "$output_dir/boundary.log")" -eq 1
grep -q 'assert(' "$output_dir/RtProductionCore.boundary.sv"

off_result=$(sed -n 's/^.*RT_MASK_SHRINK_PROBE /RT_MASK_SHRINK_PROBE /p' \
  "$output_dir/off.log" | tail -1)
boundary_result=$(sed -n 's/^.*RT_MASK_SHRINK_PROBE /RT_MASK_SHRINK_PROBE /p' \
  "$output_dir/boundary.log" | tail -1)
test -n "$off_result"
test "$off_result" = "$boundary_result"

VENTUS_RTCORE_SEMANTIC_AUDIT=boundary \
  ./mill -i 'ventus[6.4.0].tests.testOnly' '*RtProductionCoreTest' \
  -- -z "$instance_test_name" >"$output_dir/multi-instance.log" 2>&1
test "$(grep -c 'RT_SEMANTIC_AUDIT_EVENT ' "$output_dir/multi-instance.log")" -eq 8
test "$(grep -c 'RT_SEMANTIC_AUDIT_CERTIFICATE ' "$output_dir/multi-instance.log")" -eq 1
test "$(grep -c 'RT_FOUNDATION_CLOSURE ' "$output_dir/multi-instance.log")" -eq 1
grep -q 'RT_FOUNDATION_RESTORE .*"multi_instance_reenter":1' \
  "$output_dir/multi-instance.log"

VENTUS_RTCORE_SEMANTIC_AUDIT=boundary \
  ./mill -i 'ventus[6.4.0].tests.testOnly' '*RtFoundationPropertyTest' \
  -- -z "$reuse_test_name" >"$output_dir/quiescent-reuse.log" 2>&1
test "$(grep -c 'RT_FOUNDATION_CLOSURE ' "$output_dir/quiescent-reuse.log")" -eq 1
grep -q 'RT_FOUNDATION_PROPERTY .*"completion_orders":64' \
  "$output_dir/quiescent-reuse.log"

VENTUS_RTCORE_SEMANTIC_AUDIT=boundary \
  ./mill -i 'ventus[6.4.0].tests.testOnly' '*RtPublicationEngineTest' \
  -- -z "$publication_test_name" >"$output_dir/publication-backpressure.log" 2>&1
grep -q 'RT_FOUNDATION_BACKPRESSURE .*"held_cycles":4' \
  "$output_dir/publication-backpressure.log"

cat "$output_dir/boundary.log" "$output_dir/multi-instance.log" \
  "$output_dir/quiescent-reuse.log" >"$output_dir/foundation.log"
test "$(grep -c 'RT_FOUNDATION_CLOSURE ' "$output_dir/foundation.log")" -eq 3

grep -E 'RT_SEMANTIC_AUDIT_|RT_FOUNDATION_CLOSURE ' "$output_dir/boundary.log"
grep -E 'RT_FOUNDATION_(CLOSURE|RESTORE) ' "$output_dir/multi-instance.log"
grep 'RT_FOUNDATION_CLOSURE ' "$output_dir/quiescent-reuse.log"
grep 'RT_FOUNDATION_BACKPRESSURE ' "$output_dir/publication-backpressure.log"
printf '%s\n' "$off_result"
