#!/usr/bin/env bash
# Build a portable, self-contained RTL/DC package from the production RT block.
# Usage: bash synth/rtcore/prepare.sh <new-output-directory> [production|sim-1x1]
# No PDK is copied and no synthesis or remote transfer happens here.
set -euo pipefail
rt_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
if [[ $# -lt 1 || $# -gt 2 ]]; then
  printf 'usage: %s <new-output-directory> [production|sim-1x1]\n' "$0" >&2
  exit 2
fi
rt_out="$(realpath -m -- "$1")"
rt_profile="${2:-production}"
case "${rt_profile}" in production|sim-1x1) ;; *) printf 'invalid RT profile\n' >&2; exit 2 ;; esac
if [[ -e "${rt_out}" ]]; then
  printf 'refusing existing output path: %s\n' "${rt_out}" >&2
  exit 2
fi
if [[ -z "${CHISEL_FIRTOOL_PATH:-}" ]]; then
  rt_firtool="$(command -v firtool || true)"
  if [[ -z "${rt_firtool}" ]]; then
    printf 'set CHISEL_FIRTOOL_PATH to the installed firtool 1.62.0 bin directory\n' >&2
    exit 2
  fi
  CHISEL_FIRTOOL_PATH="$(dirname "${rt_firtool}")"
  export CHISEL_FIRTOOL_PATH
fi
test -x "${CHISEL_FIRTOOL_PATH}/firtool"
mkdir -p "${rt_out}"
(
  cd "${rt_root}"
  export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:--Xmx8g -XX:ActiveProcessorCount=4}"
  ./mill -i 'ventus[6.4.0].runMain' pipeline.RtSubsystemGen "${rt_out}" "${rt_profile}" \
    > "${rt_out}/elaboration.log" 2>&1
  rg --files ventus/src | LC_ALL=C sort | xargs sha256sum > "${rt_out}/source.sha256"
  sha256sum build.sc common.sc >> "${rt_out}/source.sha256"
  printf '%s\n' 'top=RtSubsystem' "profile=${rt_profile}" \
    "base_revision=$(git rev-parse HEAD)" \
    "generated_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
    'boundary=RtShaderCoreAdapter + RtProductionCore + RtMemoryUnit' \
    'backend=external Shared/L1D adapters, ordinary LSU and caches' \
    'new_boundary_registers=0' 'dc_target=12nm TT / 1.2GHz' \
    'source_manifest=source.sha256 (paths relative to gpgpu source checkout)' \
    > "${rt_out}/manifest.txt"
)
test -s "${rt_out}/RtSubsystem.sv"
cp "${rt_root}/synth/rtcore/run_dc.tcl" "${rt_root}/synth/rtcore/README.md" "${rt_out}/"
(
  cd "${rt_out}"
  sha256sum RtSubsystem.sv run_dc.tcl README.md manifest.txt source.sha256 elaboration.log > SHA256SUMS
)
printf 'Prepared %s (no DC run yet)\n' "${rt_out}"
